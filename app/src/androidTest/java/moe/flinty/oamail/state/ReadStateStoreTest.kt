package moe.flinty.oamail.state

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.KeyStore
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.cache.CacheBodyState
import moe.flinty.oamail.cache.DatabaseFactory
import moe.flinty.oamail.cache.MailEntity
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.core.AttachmentPresence
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReadStateStoreTest {
    private lateinit var baseContext: Context
    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var vault: CredentialVault
    private lateinit var factory: DatabaseFactory
    private lateinit var keyAlias: String

    private val baseline = Instant.parse("2026-12-08T00:00:00Z")
    private val identity = IdentityKey("https://archive.example/api/v1/", "u1")
    private val otherUser = IdentityKey("https://archive.example/api/v1/", "u2")
    private val otherSubpath = IdentityKey("https://archive.example/other/api/v1/", "u1")
    private val unreadFacts = ReadFacts(
        sentAt = baseline.plusSeconds(10),
        archivedAt = baseline.plusSeconds(20),
    )

    @Before
    fun setUp() {
        baseContext = ApplicationProvider.getApplicationContext()
        val id = "readstate-${UUID.randomUUID()}"
        root = File(baseContext.noBackupFilesDir, id)
        context = object : ContextWrapper(baseContext) {
            override fun getNoBackupFilesDir(): File = root
            override fun getPackageName(): String = "${baseContext.packageName}.$id"
        }
        keyAlias = "${context.packageName}.credentials.v1"
        vault = CredentialVault(context)
        factory = DatabaseFactory(context, vault)
    }

    @After
    fun tearDown() {
        runCatching {
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (store.containsAlias(keyAlias)) store.deleteEntry(keyAlias)
        }
        root.deleteRecursively()
    }

    @Test
    fun swipeThenMarkOpenedInvalidatesOldUndoAndKeepsRead() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val key = MailKey(identity, "m-1")

                assertEquals(ReadStatus.UNREAD, store.observe(key, unreadFacts).first())

                val token = store.markSwipe(key, unreadFacts)
                assertNotNull(token)
                assertEquals(1L, token!!.appliedVersion)
                assertNull(token.previous)
                assertEquals(ReadStatus.READ, store.observe(key, unreadFacts).first())

                // Opening after swipe must advance the monotonic version so old undo cannot revert it.
                store.markOpened(key)
                assertEquals(2L, db.readRecordDao().findByMailId(key.id)?.version)
                assertEquals(2L, db.operationCounterDao().getCurrent())

                assertFalse(store.undo(token))
                assertEquals(ReadStatus.READ, store.observe(key, unreadFacts).first())
                assertEquals(2L, db.readRecordDao().findByMailId(key.id)?.version)
                assertEquals(2L, db.operationCounterDao().getCurrent())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun undoSucceedsOnlyOnceAndDoesNotDecrementOperationCounter() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val key = MailKey(identity, "m-2")

                val firstToken = store.markSwipe(key, unreadFacts)!!
                assertEquals(1L, firstToken.appliedVersion)
                assertEquals(ReadStatus.READ, store.observe(key, unreadFacts).first())

                // First undo succeeds; second undo is a no-op and counter does not go backward.
                assertTrue(store.undo(firstToken))
                assertEquals(ReadStatus.UNREAD, store.observe(key, unreadFacts).first())
                assertNull(db.readRecordDao().findByMailId(key.id))
                assertEquals(1L, db.operationCounterDao().getCurrent())

                assertFalse(store.undo(firstToken))
                assertEquals(1L, db.operationCounterDao().getCurrent())

                // Re-swiping gets version 2, so stale firstToken(v1) cannot undo it.
                val secondToken = store.markSwipe(key, unreadFacts)!!
                assertEquals(2L, secondToken.appliedVersion)
                assertFalse(store.undo(firstToken))
                assertEquals(ReadStatus.READ, store.observe(key, unreadFacts).first())
                assertTrue(store.undo(secondToken))
                assertEquals(ReadStatus.UNREAD, store.observe(key, unreadFacts).first())
                assertEquals(2L, db.operationCounterDao().getCurrent())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun markSwipeIgnoresHistoricalAndUnknownMailsWithoutPersistingRows() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val nonUnreadCases = listOf(
                    "hist-sent" to ReadFacts(baseline.minusSeconds(1), baseline.plusSeconds(10)),
                    "hist-archived" to ReadFacts(baseline.plusSeconds(10), baseline.minusSeconds(1)),
                    "hist-equal" to ReadFacts(baseline, baseline.plusSeconds(10)),
                    "unknown-missing-archived" to ReadFacts(baseline.plusSeconds(10), null),
                    "unknown-missing-sent" to ReadFacts(null, baseline.plusSeconds(10)),
                    "unknown-both-null" to ReadFacts(null, null),
                )

                nonUnreadCases.forEach { (id, facts) ->
                    val key = MailKey(identity, id)
                    assertNull("Should not swipe $id", store.markSwipe(key, facts))
                    assertNull("Should not create row for $id", db.readRecordDao().findByMailId(id))
                }
                assertEquals(0L, db.operationCounterDao().getCurrent())

                // Opening an unknown-timestamp mail DOES create a read override.
                val unknownKey = MailKey(identity, "unknown-both-null")
                assertEquals(ReadStatus.UNKNOWN, store.observe(unknownKey, ReadFacts(null, null)).first())
                store.markOpened(unknownKey)
                assertEquals(ReadStatus.READ, store.observe(unknownKey, ReadFacts(null, null)).first())
                assertEquals(1L, db.operationCounterDao().getCurrent())

                // Re-swiping an already-read mail returns null and does not bump counter.
                val swipedKey = MailKey(identity, "already-swiped")
                assertNotNull(store.markSwipe(swipedKey, unreadFacts))
                assertNull(store.markSwipe(swipedKey, unreadFacts))
                assertEquals(2L, db.operationCounterDao().getCurrent())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun undoRestoresPreviousReadRecordWhenVersionMatches() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val key = MailKey(identity, "m-prev")
                store.markOpened(key) // version 1
                val previous = db.readRecordDao().findByMailId(key.id)!!
                assertEquals(1L, previous.version)

                store.markOpened(key) // version 2
                val token = UndoReadToken(key = key, appliedVersion = 2L, previous = previous)
                assertTrue(store.undo(token))
                assertEquals(1L, db.readRecordDao().findByMailId(key.id)?.version)
                assertFalse(store.undo(token))
                assertEquals(2L, db.operationCounterDao().getCurrent())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun imagePermissionStoreEnforcesExactNormalizedAddressesAndUpdatesFlow() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val permissions = DefaultImagePermissionStore(identity, db)
                assertEquals(emptySet<String>(), permissions.allowed.first())

                permissions.allow("Alice@Example.TEST")
                permissions.allow("alice@EXAMPLE.TEST")
                permissions.allow("Alice+news@example.test")
                permissions.allow("sender@M\u00dcNCHEN.EXAMPLE")

                assertEquals(
                    setOf(
                        "Alice@example.test",
                        "alice@example.test",
                        "Alice+news@example.test",
                        "sender@xn--mnchen-3ya.example",
                    ),
                    permissions.allowed.first(),
                )

                // Revoking one normalized address updates the Flow immediately without touching others.
                permissions.revoke("Alice@EXAMPLE.TEST")
                assertEquals(
                    setOf(
                        "alice@example.test",
                        "Alice+news@example.test",
                        "sender@xn--mnchen-3ya.example",
                    ),
                    permissions.allowed.first(),
                )

                // Display names and multiple addresses are rejected without mutating state.
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { permissions.allow("Bob <bob@example.test>") }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { permissions.revoke("a@example.test, b@example.test") }
                }
                assertEquals(3, permissions.allowed.first().size)
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun clearingMailCachePreservesReadStateAndImagePermissions() {
        runBlocking {
            val userDb = factory.openUserState(identity)
            try {
                val readStore = DefaultReadStateStore(identity, baseline, userDb)
                val permissionStore = DefaultImagePermissionStore(identity, userDb)
                readStore.markSwipe(MailKey(identity, "m-persist"), unreadFacts)
                permissionStore.allow("trusted@Example.TEST")
            } finally {
                userDb.close()
            }

            val cacheDb = factory.openMailCacheUnchecked(identity)
            try {
                cacheDb.mailDao().upsert(
                    MailEntity(
                        id = "m-persist",
                        sourceId = "s1",
                        sentAtMillis = unreadFacts.sentAt!!.toEpochMilli(),
                        archivedAtMillis = unreadFacts.archivedAt!!.toEpochMilli(),
                        subject = "Disposable cache copy",
                        senderAddress = "trusted@example.test",
                        senderName = "Trusted",
                        recipientsJson = "[]",
                        attachmentPresence = AttachmentPresence.NO,
                        sizeBytes = 512L,
                        storagePath = null,
                        completeness = "LIST",
                        bodyState = CacheBodyState.METADATA_ONLY,
                        searchText = "Disposable cache copy",
                        searchFolded = "disposable cache copy",
                        lastAccessMillis = 1L,
                        openedByUser = false,
                        prefetchedAtMillis = null,
                    ),
                )
            } finally {
                cacheDb.close()
            }

            assertTrue(factory.mailCacheDir(identity).deleteRecursively())
            assertFalse(factory.mailCacheDir(identity).exists())

            val reopenedUserDb = factory.openUserState(identity)
            try {
                val readStore = DefaultReadStateStore(identity, baseline, reopenedUserDb)
                val permissionStore = DefaultImagePermissionStore(identity, reopenedUserDb)
                assertEquals(
                    ReadStatus.READ,
                    readStore.observe(MailKey(identity, "m-persist"), unreadFacts).first(),
                )
                assertEquals(setOf("trusted@example.test"), permissionStore.allowed.first())
            } finally {
                reopenedUserDb.close()
            }
        }
    }

    @Test
    fun identityIsolationPreventsInheritanceAndCrossIdentityAccess() {
        runBlocking {
            val db1 = factory.openUserState(identity)
            val db2 = factory.openUserState(otherUser)
            val db3 = factory.openUserState(otherSubpath)
            try {
                val read1 = DefaultReadStateStore(identity, baseline, db1)
                val read2 = DefaultReadStateStore(otherUser, baseline, db2)
                val read3 = DefaultReadStateStore(otherSubpath, baseline, db3)
                val perm1 = DefaultImagePermissionStore(identity, db1)
                val perm2 = DefaultImagePermissionStore(otherUser, db2)
                val perm3 = DefaultImagePermissionStore(otherSubpath, db3)

                read1.markOpened(MailKey(identity, "shared-id"))
                perm1.allow("sender@example.test")

                assertEquals(ReadStatus.READ, read1.observe(MailKey(identity, "shared-id"), unreadFacts).first())
                assertEquals(ReadStatus.UNREAD, read2.observe(MailKey(otherUser, "shared-id"), unreadFacts).first())
                assertEquals(ReadStatus.UNREAD, read3.observe(MailKey(otherSubpath, "shared-id"), unreadFacts).first())

                assertEquals(setOf("sender@example.test"), perm1.allowed.first())
                assertEquals(emptySet<String>(), perm2.allowed.first())
                assertEquals(emptySet<String>(), perm3.allowed.first())

                // Cross-identity keys must fail fast.
                val foreignKey = MailKey(otherUser, "shared-id")
                assertThrows(IllegalArgumentException::class.java) {
                    read1.observe(foreignKey, unreadFacts)
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { read1.markSwipe(foreignKey, unreadFacts) }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { read1.toggleSwipe(foreignKey, unreadFacts) }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { read1.markOpened(foreignKey) }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { read1.undo(UndoReadToken(foreignKey, 1L, null)) }
                }
            } finally {
                db1.close()
                db2.close()
                db3.close()
            }
        }
    }

    @Test
    fun toggleSwipeFlipsReadAndUnreadWithExactUndo() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val historicalFacts = ReadFacts(baseline.minusSeconds(120), baseline.minusSeconds(60))
                val unknownFacts = ReadFacts(null, null)

                // 1. UNREAD -> READ -> undo -> UNREAD.
                val unreadKey = MailKey(identity, "toggle-unread")
                val toRead = store.toggleSwipe(unreadKey, unreadFacts)!!
                assertEquals(ReadStatus.READ, toRead.targetStatus)
                assertEquals(ReadStatus.READ, store.observe(unreadKey, unreadFacts).first())
                assertTrue(store.undo(toRead))
                assertEquals(ReadStatus.UNREAD, store.observe(unreadKey, unreadFacts).first())
                assertNull(db.readRecordDao().findByMailId(unreadKey.id))

                // 2. Historical READ -> UNREAD -> undo -> READ.
                val readKey = MailKey(identity, "toggle-historical")
                assertEquals(ReadStatus.READ, store.observe(readKey, historicalFacts).first())
                val toUnread = store.toggleSwipe(readKey, historicalFacts)!!
                assertEquals(ReadStatus.UNREAD, toUnread.targetStatus)
                assertEquals(ReadStatus.UNREAD, store.observe(readKey, historicalFacts).first())
                assertFalse(db.readRecordDao().findByMailId(readKey.id)!!.read)
                assertTrue(store.undo(toUnread))
                assertEquals(ReadStatus.READ, store.observe(readKey, historicalFacts).first())
                assertNull(db.readRecordDao().findByMailId(readKey.id))

                // 3. UNKNOWN -> UNREAD -> undo -> UNKNOWN.
                val unknownKey = MailKey(identity, "toggle-unknown")
                assertEquals(ReadStatus.UNKNOWN, store.observe(unknownKey, unknownFacts).first())
                val unknownToUnread = store.toggleSwipe(unknownKey, unknownFacts)!!
                assertEquals(ReadStatus.UNREAD, unknownToUnread.targetStatus)
                assertEquals(ReadStatus.UNREAD, store.observe(unknownKey, unknownFacts).first())
                assertTrue(store.undo(unknownToUnread))
                assertEquals(ReadStatus.UNKNOWN, store.observe(unknownKey, unknownFacts).first())

                // 4. Historical READ -> UNREAD -> READ, then undo restores the explicit UNREAD override.
                val roundTripKey = MailKey(identity, "toggle-round-trip")
                val step1 = store.toggleSwipe(roundTripKey, historicalFacts)!!
                assertEquals(ReadStatus.UNREAD, store.observe(roundTripKey, historicalFacts).first())
                val step2 = store.toggleSwipe(roundTripKey, historicalFacts)!!
                assertEquals(ReadStatus.READ, step2.targetStatus)
                assertEquals(ReadStatus.READ, store.observe(roundTripKey, historicalFacts).first())
                assertFalse("Older token must be rejected", store.undo(step1))
                assertTrue(store.undo(step2))
                assertEquals(ReadStatus.UNREAD, store.observe(roundTripKey, historicalFacts).first())
                assertTrue(store.undo(step1))
                assertEquals(ReadStatus.READ, store.observe(roundTripKey, historicalFacts).first())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun openingSwipeUnreadMailTransitionsToReadAndExpiresUndo() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val historicalFacts = ReadFacts(baseline.minusSeconds(300), baseline.minusSeconds(200))
                val key = MailKey(identity, "reopen-unread")

                val unreadToken = store.toggleSwipe(key, historicalFacts)!!
                assertEquals(ReadStatus.UNREAD, store.observe(key, historicalFacts).first())

                store.markOpened(key)
                assertEquals(ReadStatus.READ, store.observe(key, historicalFacts).first())
                assertTrue(db.readRecordDao().findByMailId(key.id)!!.read)

                assertFalse("Old unread undo token must expire after opening", store.undo(unreadToken))
                assertEquals(ReadStatus.READ, store.observe(key, historicalFacts).first())
            } finally {
                db.close()
            }
        }
    }

    @Test
    fun setReadBatchAndUndoBatchPreserveVersionsHandlePartialUndoAndChunkLargeSets() {
        runBlocking {
            val db = factory.openUserState(identity)
            try {
                val store = DefaultReadStateStore(identity, baseline, db)
                val historicalFacts = ReadFacts(baseline.minusSeconds(300), baseline.minusSeconds(200))
                val unknownFacts = ReadFacts(null, null)

                val kUnread = MailKey(identity, "batch-unread")
                val kHistorical = MailKey(identity, "batch-historical")
                val kUnknown = MailKey(identity, "batch-unknown")
                val kExplicitUnread = MailKey(identity, "batch-explicit-unread")

                // Pre-create an explicit UNREAD override on a historical mail (v1).
                store.toggleSwipe(kExplicitUnread, historicalFacts)!!
                assertEquals(mapOf("batch-explicit-unread" to false), store.observeOverrides().first())
                assertEquals(ReadStatus.UNREAD, store.resolveStatus(historicalFacts, overrideRead = false))
                assertEquals(ReadStatus.READ, store.resolveStatus(historicalFacts, overrideRead = null))

                // Mark all 4 as READ in one batch (with a duplicate key).
                // kHistorical is already READ -> skipped; other 3 updated with one shared appliedVersion (v2).
                val readBatchToken = store.setReadBatch(
                    items = listOf(
                        kUnread to unreadFacts,
                        kHistorical to historicalFacts,
                        kUnknown to unknownFacts,
                        kExplicitUnread to historicalFacts,
                        kUnread to unreadFacts,
                    ),
                    read = true,
                )
                assertNotNull(readBatchToken)
                assertEquals(3, readBatchToken!!.count)
                assertEquals(ReadStatus.READ, readBatchToken.targetStatus)
                assertEquals(2L, db.operationCounterDao().getCurrent())
                assertTrue(readBatchToken.entries.all { it.appliedVersion == 2L })
                assertNull(db.readRecordDao().findByMailId(kHistorical.id))
                assertEquals(
                    mapOf(
                        "batch-unread" to true,
                        "batch-unknown" to true,
                        "batch-explicit-unread" to true,
                    ),
                    store.observeOverrides().first(),
                )

                // Re-running mark-as-read on already-READ items is a no-op and does not bump counter.
                assertNull(
                    store.setReadBatch(
                        items = listOf(kUnread to unreadFacts, kHistorical to historicalFacts, kUnknown to unknownFacts),
                        read = true,
                    ),
                )
                assertEquals(2L, db.operationCounterDao().getCurrent())

                // Opening kUnknown advances its version to 3, so batch undo must skip kUnknown and restore the other 2.
                store.markOpened(kUnknown)
                assertEquals(3L, db.operationCounterDao().getCurrent())

                val restored = store.undoBatch(readBatchToken)
                assertEquals(2, restored)
                assertEquals(ReadStatus.UNREAD, store.observe(kUnread, unreadFacts).first())
                assertNull(db.readRecordDao().findByMailId(kUnread.id))
                assertEquals(ReadStatus.UNREAD, store.observe(kExplicitUnread, historicalFacts).first())
                assertEquals(1L, db.readRecordDao().findByMailId(kExplicitUnread.id)?.version)
                assertEquals(ReadStatus.READ, store.observe(kUnknown, unknownFacts).first())
                assertEquals(3L, db.readRecordDao().findByMailId(kUnknown.id)?.version)

                // Second undo of the same token restores 0 entries.
                assertEquals(0, store.undoBatch(readBatchToken))

                // Batch mark as UNREAD overrides historical & read mails cleanly.
                val unreadToken = store.setReadBatch(
                    items = listOf(kHistorical to historicalFacts, kUnknown to unknownFacts),
                    read = false,
                )!!
                assertEquals(2, unreadToken.count)
                assertEquals(ReadStatus.UNREAD, unreadToken.targetStatus)
                assertEquals(ReadStatus.UNREAD, store.observe(kHistorical, historicalFacts).first())
                assertEquals(ReadStatus.UNREAD, store.observe(kUnknown, unknownFacts).first())
                assertEquals(2, store.undoBatch(unreadToken))
                assertEquals(ReadStatus.READ, store.observe(kHistorical, historicalFacts).first())
                assertEquals(ReadStatus.READ, store.observe(kUnknown, unknownFacts).first())

                // Large batch (> 500 SQLite chunk boundary) + deleteByMailIds cleanup.
                val largeItems = (1..520).map { index ->
                    MailKey(identity, "bulk-$index") to unreadFacts
                }
                val largeToken = store.setReadBatch(largeItems, read = true)
                assertNotNull(largeToken)
                assertEquals(520, largeToken!!.count)
                assertTrue(store.observeOverrides().first().size >= 520)

                store.deleteByMailIds(largeItems.map { it.first.id })
                assertNull(db.readRecordDao().findByMailId("bulk-1"))
                assertNull(db.readRecordDao().findByMailId("bulk-520"))
                // Deleted rows must not be resurrected by stale batch undo.
                assertEquals(0, store.undoBatch(largeToken))

                // Cross-identity validation fails fast.
                val foreignKey = MailKey(otherUser, "foreign-1")
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking { store.setReadBatch(listOf(foreignKey to unreadFacts), read = true) }
                }
                assertThrows(IllegalArgumentException::class.java) {
                    runBlocking {
                        store.undoBatch(
                            BatchUndoReadToken(
                                entries = listOf(UndoReadToken(foreignKey, 1L, null, ReadStatus.READ)),
                                targetStatus = ReadStatus.READ,
                            ),
                        )
                    }
                }
            } finally {
                db.close()
            }
        }
    }
}
