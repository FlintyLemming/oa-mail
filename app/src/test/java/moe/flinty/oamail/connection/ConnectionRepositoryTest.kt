package moe.flinty.oamail.connection

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.time.Instant
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import okhttp3.OkHttpClient
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.util.concurrent.TimeUnit
import okhttp3.tls.HeldCertificate
import org.junit.Assert.*
import org.junit.Test

class ConnectionRepositoryTest {
    @Test fun oldEpochCannotCommitAfterCredentialRotation() = kotlinx.coroutines.test.runTest {
        val identity = moe.flinty.oamail.core.IdentityKey("https://archive.example/api/v1/", "u1")
        val runtime = SessionRuntime()
        val old = runtime.activate(identity)
        runtime.activate(identity)
        assertThrows(StaleSessionException::class.java) { runtime.requireCurrent(old) }
    }

    @Test fun storedExpiredCertificateIsNotWrappingKeyLoss() {
        val now = System.currentTimeMillis()
        val expired = HeldCertificate.Builder().commonName("fictitious-client")
            .validityInterval(now - TimeUnit.DAYS.toMillis(2), now - TimeUnit.DAYS.toMillis(1)).build()
        val bytes = encodedIdentity(expired)
        val failure = assertThrows(Pkcs12ImportException::class.java) { TlsIdentity.decode(bytes) }
        assertEquals(Pkcs12Failure.Expired, failure.failure)
    }

    @Test fun storedFutureCertificateIsNotWrappingKeyLoss() {
        val now = System.currentTimeMillis()
        val future = HeldCertificate.Builder().commonName("fictitious-client")
            .validityInterval(now + TimeUnit.DAYS.toMillis(1), now + TimeUnit.DAYS.toMillis(2)).build()
        val failure = assertThrows(Pkcs12ImportException::class.java) { TlsIdentity.decode(encodedIdentity(future)) }
        assertEquals(Pkcs12Failure.NotYetValid, failure.failure)
    }

    @get:Rule val temporary = TemporaryFolder()

    @Test fun stampedWriteAndRotationShareOneBarrier() = runBlocking<Unit> {
        val runtime = SessionRuntime()
        val stamp = runtime.activate(IDENTITY)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var written = false
        val writer = launch { runtime.barrier(stamp) { entered.complete(Unit); release.await(); written = true } }
        entered.await()
        val rotation = async { runtime.activate(IDENTITY) }
        yield()
        assertFalse(rotation.isCompleted)
        release.complete(Unit)
        writer.join()
        rotation.await()
        assertTrue(written)
        expect<StaleSessionException> { runtime.barrier(stamp) { fail("stale write") } }
    }

    @Test fun rotationPreservesBaselineAndFallbackButChangesEpochAndSecrets() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        val stamp = f.runtime.current.value!!
        f.baseline = Instant.parse("2030-01-01T00:00:00Z")
        f.fallback = false
        val next = f.save("new")
        assertEquals(old.baseline, next.baseline)
        assertEquals(old.deviceClockFallback, next.deviceClockFallback)
        assertTrue(f.runtime.current.value!!.epoch > stamp.epoch)
        assertEquals("new", f.records.open(next.credentialRecord).decodeToString())
        assertFalse(f.records.exists(old.credentialRecord))
        assertTrue(f.userFile.exists())
        assertEquals(0, f.purges)
    }

    @Test fun unconfirmedIdentityChangeAndRemoveHaveNoDestructiveEffects() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        val stamp = f.runtime.current.value
        val ticket = f.ticket("new", user = "u2")
        val files = f.records.rawSnapshot()
        expect<ConfirmationRequiredException> { f.repo.commit(ticket, false) }
        expect<ConfirmationRequiredException> { f.repo.remove(false) }
        assertEquals(files, f.records.rawSnapshot())
        assertEquals(stamp, f.runtime.current.value)
        assertEquals(old, f.repo.restore())
        assertTrue(f.userFile.exists())
        assertEquals(0, f.purges)
    }

    @Test fun confirmedIdentityChangePurgesBeforePublishAndResetsBaseline() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        f.baseline = Instant.parse("2030-01-01T00:00:00Z")
        f.fallback = false
        val saved = f.repo.commit(f.ticket("new", "u2"), true)
        assertEquals("u2", saved.identity.userId)
        assertEquals(f.baseline, saved.baseline)
        assertFalse(saved.deviceClockFallback)
        assertFalse(f.userFile.exists())
        assertEquals(listOf("stop", "purge"), f.events)
    }

    @Test fun staleRevisionDiscardAndForeignTicketCannotCommit() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft(BASE, "first")
        val ticket = f.repo.test(draft.handle.id)
        f.repo.updateDraft(draft.handle.id, BASE, "second")
        expect<StaleVerificationException> { f.repo.commit(ticket, true) }
        val fresh = f.repo.test(draft.handle.id)
        val forged = VerifiedConnection(fresh.draftId, fresh.revision, fresh.identity, fresh.capabilities,
            fresh.baselineCandidate, fresh.deviceClockFallback)
        expect<StaleVerificationException> { f.repo.commit(forged, true) }
        f.repo.discardDraft(draft.handle.id)
        expect<StaleVerificationException> { f.repo.commit(fresh, true) }
        assertNull(f.repo.restore())
    }

    @Test fun removalDiscardsSecretBearingDrafts() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val draft = f.repo.createDraft(BASE, "unsaved-secret")
        f.repo.remove(true)
        expect<StaleVerificationException> { f.repo.draft(draft.handle.id) }
        expect<StaleVerificationException> { f.repo.test(draft.handle.id) }
    }

    @Test fun identityChangeDiscardsDraftsFromTheOldIdentity() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val draft = f.repo.createDraft(BASE, "unsaved-secret")
        f.repo.commit(f.ticket("new", "u2"), true)
        expect<StaleVerificationException> { f.repo.draft(draft.handle.id) }
    }

    @Test fun staleSourceCommitCannotUndoRotationOrRemoval() = runBlocking<Unit> {
        for (remove in listOf(false, true)) {
            val f = fixture()
            f.save("old")
            val stale = f.ticket("stale")
            if (remove) f.repo.remove(true) else f.save("replacement")
            expect<StaleVerificationException> { f.repo.commit(stale, true) }
            assertEquals(if (remove) null else "replacement", f.repo.restore()?.let { f.records.open(it.credentialRecord).decodeToString() })
        }
    }

    @Test fun onlyLatestAttemptCanProduceACommitTicket() = runBlocking<Unit> {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var attempts = 0
        f.verify = { draft ->
            if (++attempts == 1) { entered.complete(Unit); release.await() }
            f.report(draft)
        }
        val draft = f.repo.createDraft(BASE, "token")
        val first = async { runCatching { f.repo.test(draft.handle.id) } }
        entered.await()
        val latest = f.repo.test(draft.handle.id)
        release.complete(Unit)
        assertTrue(first.await().exceptionOrNull() is StaleVerificationException)
        f.repo.commit(latest, false)
    }

    @Test fun networkVerificationRunsOutsideLockAndRechecksRevisionAndSource() = runBlocking<Unit> {
        for (changeSource in listOf(false, true)) {
            val f = fixture()
            f.save("old")
            val draft = f.repo.createDraft(BASE, "draft")
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.verify = { entered.complete(Unit); release.await(); f.report(it) }
            val test = async { runCatching { f.repo.test(draft.handle.id) } }
            entered.await()
            if (changeSource) f.repo.remove(true) else f.repo.updateDraft(draft.handle.id, BASE, "changed")
            release.complete(Unit)
            val failure = test.await().exceptionOrNull()
            if (changeSource) assertTrue("Expected CancellationException, got $failure", failure is CancellationException)
            else assertTrue("Expected StaleVerificationException, got $failure", failure is StaleVerificationException)
        }
    }

    @Test fun cancelledTestLeavesCurrentSessionAndInvalidatesEarlierTicket() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        val draft = f.repo.createDraft(BASE, "new")
        val previous = f.repo.test(draft.handle.id)
        val stamp = f.runtime.current.value
        val entered = CompletableDeferred<Unit>()
        f.verify = { entered.complete(Unit); awaitCancellation() }
        val job = launch { f.repo.test(draft.handle.id) }
        entered.await()
        job.cancelAndJoin()
        assertEquals(stamp, f.runtime.current.value)
        assertEquals(old, f.repo.restore())
        expect<StaleVerificationException> { f.repo.commit(previous, true) }
    }

    @Test fun capabilityPolicyRejectsSourcesAndArchiveDenialOnly() = runBlocking<Unit> {
        for (caps in listOf(
            ConnectionCapabilities(Capability.DENIED, Capability.UNVERIFIED, Capability.AVAILABLE),
            ConnectionCapabilities(Capability.AVAILABLE, Capability.DENIED, Capability.AVAILABLE),
            ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.DENIED),
            ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.UNVERIFIED),
        )) {
            val f = fixture()
            f.capabilities = caps
            val ticket = f.ticket("token")
            if (caps.sources == Capability.DENIED || caps.archive == Capability.DENIED) {
                expect<AppFailureException> { f.repo.commit(ticket, false) }
                assertNull(f.repo.restore())
            } else assertEquals(IDENTITY, f.repo.commit(ticket, false).identity)
        }
    }

    @Test fun restoreIsOfflineLazyAndIdempotentEvenWithExpiredStoredTls() = runBlocking<Unit> {
        val f = fixture()
        val saved = f.save("token")
        val pointerBytes = f.records.open(CONNECTION_POINTER)
        val pointer = ConnectionCodec.pointer(pointerBytes)
        val certificateRecord = "conn_certificate_${pointer.commitId}"
        val now = System.currentTimeMillis()
        val expired = HeldCertificate.Builder().commonName("offline-client")
            .validityInterval(now - 200000, now - 100000).build()
        f.records.seal(certificateRecord, encodedIdentity(expired))
        val withTls = saved.copy(certificateRecord = certificateRecord)
        f.records.seal(CONNECTION_POINTER, ConnectionCodec.encode(pointer.copy(saved = withTls)))
        val restarted = f.restart()
        assertEquals(withTls, restarted.repo.restore())
        val stamp = restarted.runtime.current.value!!
        assertEquals(withTls, restarted.repo.restore())
        assertEquals(stamp, restarted.runtime.current.value)
        assertEquals(0, restarted.networkCreations)
        expect<Pkcs12ImportException> { restarted.network.client(stamp) }
        assertEquals(stamp, restarted.runtime.current.value)
    }

    @Test fun metadataOrKeyFailureBlocksPublicationAndGarbageCollection() = runBlocking<Unit> {
        for (loss in listOf(false, true)) {
            val f = fixture()
            f.save("token")
            val orphan = "conn_credential_${UUID.randomUUID().toString().replace("-", "")}"
            f.records.seal(orphan, "orphan".toByteArray())
            if (loss) f.records.keyLost = true else f.records.corrupt(CONNECTION_POINTER)
            val before = f.records.rawSnapshot()
            val restarted = f.restart()
            expect<AppFailureException> { restarted.repo.restore() }
            assertNull(restarted.runtime.current.value)
            assertEquals(before, f.records.rawSnapshot())
        }
    }

    @Test fun garbageCollectionDeletesOnlyOwnedOrphansAndRetainsDatabaseRecords() = runBlocking<Unit> {
        val f = fixture()
        val saved = f.save("token")
        val orphan = "conn_credential_${UUID.randomUUID().toString().replace("-", "")}"
        listOf(orphan, "database", "conn_credential_unknown", "arbitrary").forEach { f.records.seal(it, byteArrayOf(7)) }
        f.restart().repo.restore()
        assertFalse(f.records.exists(orphan))
        listOf(saved.credentialRecord, "database", "conn_credential_unknown", "arbitrary").forEach { assertTrue(f.records.exists(it)) }
    }

    @Test fun barrierWaitingSessionFinalizerDoesNotDeadlockOrSurvivePurge() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val stamp = f.runtime.current.value!!
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        f.network.scope(stamp).launch {
            try { entered.complete(Unit); awaitCancellation() }
            finally { withContext(NonCancellable) { f.runtime.barrier { finished.complete(Unit) } } }
        }
        entered.await()
        f.beforePurge = { assertTrue(finished.isCompleted) }
        withTimeout(5000) { f.repo.commit(f.ticket("new", "u2"), true) }
        assertTrue(finished.isCompleted)
    }

    @Test fun liveRestoreAndMutationsFailWhileTransitionIsReserved() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val ticket = f.ticket("new", "u2")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        f.beforePurge = { entered.complete(Unit); release.await() }
        val transaction = async { f.repo.commit(ticket, true) }
        entered.await()
        assertNull(f.runtime.current.value)
        expect<ConnectionBusyException> { f.repo.restore() }
        expect<ConnectionBusyException> { f.repo.remove(true) }
        expect<ConnectionBusyException> { f.repo.createDraft(BASE, "competing") }
        release.complete(Unit)
        transaction.await()
    }

    @Test fun lazyCreationRacingRotationIsClosedAndCannotAcquireNewCredentials() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val stamp = f.runtime.current.value!!
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var oldSupplier: (() -> String)? = null
        var created: OkHttpClient? = null
        f.clientFactory = { base, token, tls ->
            oldSupplier = token
            assertEquals("old", token())
            entered.complete(Unit)
            release.await()
            ApiClientFactory.create(base, token, tls).also { created = it }
        }
        val lazy = async { runCatching { f.network.client(stamp) } }
        entered.await()
        f.save("replacement")
        release.complete(Unit)
        val lazyError = lazy.await().exceptionOrNull()
        assertTrue(lazyError is StaleSessionException)
        assertNull(lazyError!!.cause)
        assertTrue(created!!.dispatcher.executorService.isShutdown)
        assertThrows(StaleSessionException::class.java) { oldSupplier!!.invoke() }
    }

    @Test fun crashBeforeAndAfterEveryDurableEffectRecoversOnlyCompleteOldOrNew() = runBlocking<Unit> {
        for (operation in listOf("rotate", "replace", "remove")) {
            val probe = fixture().also { it.useTls = true }
            probe.save("old")
            probe.effects.trace.clear()
            probe.change(operation)
            val sequence = probe.effects.trace.toList()
            assertTrue(sequence.contains("seal:$CONNECTION_POINTER"))
            for (index in sequence.indices) for (after in listOf(false, true)) {
                val f = fixture().also { it.useTls = true }
                val old = f.save("old")
                f.effects.trace.clear()
                f.effects.failAt = index
                f.effects.after = after
                expect<IOException> { f.change(operation) }
                f.effects.failAt = null
                val effectsCompleted = sequence.take(index + if (after) 1 else 0)
                val irreversible = effectsCompleted.count { it == "seal:$CONNECTION_JOURNAL" } >= 2
                val committed = "seal:$CONNECTION_POINTER" in effectsCompleted
                val purgesBefore = f.effects.trace.count { it.startsWith("purge:") }
                val restarted = f.restart()
                val restored = restarted.repo.restore()
                val expectNew = committed || irreversible
                if (expectNew && operation == "remove") {
                    assertNull(restored)
                    assertTrue(f.records.exists(CONNECTION_POINTER))
                } else {
                    assertNotNull(restored)
                    val expected = if (expectNew) "new" else "old"
                    assertEquals("$operation $index $after", expected, f.records.open(restored!!.credentialRecord).decodeToString())
                    assertEquals(if (operation == "replace" && expectNew) "u2" else "u1", restored.identity.userId)
                    if (!expectNew) assertEquals(old, restored)
                }
                assertEquals(operation == "rotate" || !expectNew, f.userFile.exists())
                if (committed) assertEquals(purgesBefore, f.effects.trace.count { it.startsWith("purge:") })
                assertFalse(f.records.exists(CONNECTION_JOURNAL))
                val activeRecords = restored?.let { setOfNotNull(it.credentialRecord, it.certificateRecord) }.orEmpty()
                assertEquals(activeRecords, f.records.inventory().map { it.name }.filter { it.startsWith("conn_") }.toSet())
            }
        }
    }

    @Test fun cancelledPurgeRemainsPendingAndResumesWithoutRevivingOld() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val entered = CompletableDeferred<Unit>()
        f.beforePurge = { entered.complete(Unit); awaitCancellation() }
        val job = launch { f.repo.remove(true) }
        entered.await()
        job.cancelAndJoin()
        assertNull(f.runtime.current.value)
        assertTrue(f.records.exists(CONNECTION_JOURNAL))
        f.beforePurge = {}
        assertNull(f.repo.restore())
        assertFalse(f.userFile.exists())
        assertFalse(f.records.exists(CONNECTION_JOURNAL))
    }

    @Test fun interruptedRotationRestoresOldWithFreshScopeAndEpoch() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        val stamp = f.runtime.current.value!!
        val scope = f.network.scope(stamp)
        f.effects.failName = "seal:$CONNECTION_POINTER"
        expect<IOException> { f.save("new") }
        f.effects.failName = null
        assertEquals(old, f.repo.restore())
        assertFalse(scope.isActive)
        val next = f.runtime.current.value!!
        assertTrue(next.epoch > stamp.epoch)
        assertTrue(f.network.scope(next).isActive)
    }

    @Test fun liveMetadataCorruptionCannotBeOverwrittenByCommitOrRemove() = runBlocking<Unit> {
        for (remove in listOf(false, true)) {
            val f = fixture()
            f.save("old")
            val ticket = f.ticket("new")
            f.records.corrupt(CONNECTION_POINTER)
            val before = f.records.rawSnapshot()
            expect<AppFailureException> { if (remove) f.repo.remove(true) else f.repo.commit(ticket, false) }
            assertEquals(before, f.records.rawSnapshot())
            assertNull(f.runtime.current.value)
        }
    }

    @Test fun pkcs12InputsWipePasswordsEvenWhenAlreadyCancelled() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft(BASE, "token")
        for (inspect in listOf(false, true)) {
            val password = "fictitious-password".toCharArray()
            var closed = false
            val input = object : java.io.ByteArrayInputStream(byteArrayOf()) {
                override fun close() { closed = true; super.close() }
            }
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                currentCoroutineContext().cancel()
                if (inspect) f.repo.inspectPkcs12(draft.handle.id, input, password)
                else f.repo.importPkcs12(draft.handle.id, input, password, "client")
            }
            job.join()
            assertTrue(password.all { it == '\u0000' })
            assertTrue(closed)
        }
    }

    @Test fun explicitAliasImportExposesOnlySafeSummaryAndInvalidatesTicket() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft("https://archive.example", "fictitious-token")
        val ticket = f.repo.test(draft.handle.id)
        val password = P12_PASSWORD.toCharArray()
        val options = f.repo.inspectPkcs12(draft.handle.id, p12.inputStream(), password)
        assertEquals(listOf("client"), options.map { it.alias })
        assertTrue(password.all { it == '\u0000' })
        val importPassword = P12_PASSWORD.toCharArray()
        val summary = f.repo.importPkcs12(draft.handle.id, p12.inputStream(), importPassword, "client")
        assertTrue(importPassword.all { it == '\u0000' })
        assertEquals("client", summary.certificate!!.alias)
        assertEquals(BASE, summary.apiBase)
        assertTrue(summary.hasToken)
        assertFalse(summary.toString().contains("fictitious-token"))
        expect<StaleVerificationException> { f.repo.commit(ticket, false) }
        val saved = f.repo.commit(f.repo.test(draft.handle.id), false)
        assertNotNull(saved.certificateRecord)
        assertEquals("fictitious-client", TlsIdentity.decode(f.records.open(saved.certificateRecord!!))
            .certificateChain.first().subjectX500Principal.name.removePrefix("CN="))
        val wrong = P12_PASSWORD.toCharArray()
        expect<Pkcs12ImportException> { f.repo.importPkcs12(draft.handle.id, p12.inputStream(), wrong, "absent") }
        assertTrue(wrong.all { it == '\u0000' })
        assertNull(f.repo.clearCertificate(draft.handle.id).certificate)
    }

    @Test fun targetPointerWinsEvenIfJournalStillSaysStaged() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val old = ConnectionCodec.pointer(f.records.open(CONNECTION_POINTER))
        f.repo.commit(f.ticket("new", "u2"), true)
        val target = ConnectionCodec.pointer(f.records.open(CONNECTION_POINTER))
        val journal = ConnectionJournal(target.commitId, Operation.REPLACE, old, target, Phase.STAGED)
        f.records.seal(CONNECTION_JOURNAL, ConnectionCodec.encode(journal))
        val recovered = f.restart()
        recovered.beforePurge = { fail("Committed purge must not be repeated") }
        assertEquals(target.saved, recovered.repo.restore())
        assertEquals(0, recovered.purges)
    }

    @Test fun unexpectedPointerJournalCombinationFailsClosedWithoutCleanup() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        val old = ConnectionCodec.pointer(f.records.open(CONNECTION_POINTER))
        f.save("new")
        val target = ConnectionCodec.pointer(f.records.open(CONNECTION_POINTER))
        f.save("unrelated")
        f.records.seal(CONNECTION_JOURNAL, ConnectionCodec.encode(
            ConnectionJournal(target.commitId, Operation.ROTATE, old, target, Phase.STAGED)))
        val before = f.records.rawSnapshot()
        val recovered = f.restart()
        expect<AppFailureException> { recovered.repo.restore() }
        assertNull(recovered.runtime.current.value)
        assertEquals(before, f.records.rawSnapshot())
    }

    @Test fun corruptCandidateIsNeverPublishedOrPurged() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        f.effects.failName = "seal:$CONNECTION_JOURNAL"
        f.effects.after = true
        expect<IOException> { f.repo.commit(f.ticket("new", "u2"), true) }
        f.effects.failName = null
        val journal = ConnectionCodec.journal(f.records.open(CONNECTION_JOURNAL))
        f.records.corrupt(journal.target.saved!!.credentialRecord)
        f.records.seal(CONNECTION_JOURNAL, ConnectionCodec.encode(journal.copy(phase = Phase.PURGING)))
        val before = f.records.rawSnapshot()
        val recovered = f.restart()
        expect<AppFailureException> { recovered.repo.restore() }
        assertTrue(f.userFile.exists())
        assertEquals(0, recovered.purges)
        assertEquals(before, f.records.rawSnapshot())
    }

    @Test fun lostKeyWithOnlyOrphanArtifactsNeverErasesEvidence() = runBlocking<Unit> {
        val f = fixture()
        f.records.seal("conn_credential_${UUID.randomUUID().toString().replace("-", "")}", byteArrayOf(1))
        f.records.keyLost = true
        val before = f.records.rawSnapshot()
        expect<AppFailureException> { f.repo.restore() }
        assertEquals(before, f.records.rawSnapshot())
        assertNull(f.runtime.current.value)
    }

    @Test fun realVerifierDraftCommitAndSessionNetworkUseSealedCredentials() = runBlocking<Unit> {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost")
            .addSubjectAlternativeName("127.0.0.1").build()
        val trust = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate)
            .addTrustedCertificate(certificate.certificate).build()
        val server = okhttp3.mockwebserver.MockWebServer()
        server.useHttps(trust.sslSocketFactory(), false)
        server.start(java.net.InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        val f = fixture()
        val factory: (okhttp3.HttpUrl, () -> String, TlsIdentity?) -> OkHttpClient = { base, token, tls ->
            ApiClientFactory.create(base, token, tls).newBuilder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        }
        f.clientFactory = { base, token, tls -> factory(base, token, tls) }
        val verifier = ConnectionVerifier(java.time.Clock.systemUTC(), factory)
        f.verify = verifier::verify
        fun enqueue(body: String) { server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
            .setHeader("Date", "Tue, 08 Dec 2026 00:00:00 GMT").setBody(body)) }
        suspend fun save(token: String, user: String): SavedConnection {
            enqueue("{\"id\":\"$user\"}")
            enqueue("[]")
            enqueue("{\"hits\":[],\"total\":0,\"page\":1,\"limit\":1,\"totalPages\":0,\"processingTimeMs\":0}")
            val draft = f.repo.createDraft(server.url("/").newBuilder().host("localhost").build().toString(), token)
            return f.repo.commit(f.repo.test(draft.handle.id), true)
        }
        try {
            val first = save("first-fictitious-key", "u1")
            assertEquals(Instant.parse("2026-12-08T00:00:00Z"), first.baseline)
            repeat(3) { assertEquals("first-fictitious-key", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-API-Key")) }
            val stamp = f.runtime.current.value!!
            val client = f.network.client(stamp)
            val call = client.newCall(okhttp3.Request.Builder().url(server.url("/hold").newBuilder().host("localhost").build()).build())
            server.enqueue(okhttp3.mockwebserver.MockResponse().setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.NO_RESPONSE))
            val response = async { runCatching { call.awaitResponse().close() } }
            assertEquals("first-fictitious-key", withContext(Dispatchers.IO) {
                server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-API-Key")
            })
            f.beforePurge = {
                assertTrue(call.isCanceled())
                assertTrue(client.dispatcher.executorService.isShutdown)
                assertFalse(f.appScope.coroutineContext[Job]!!.isCancelled)
            }
            val second = save("second-fictitious-key", "u2")
            response.await()
            repeat(3) { assertEquals("second-fictitious-key", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-API-Key")) }
            assertEquals("u2", second.identity.userId)
            val next = f.network.client(f.runtime.current.value!!)
            enqueue("{}")
            withContext(Dispatchers.IO) { next.newCall(okhttp3.Request.Builder().url(server.url("/ping").newBuilder().host("localhost").build()).build()).execute().close() }
            assertEquals("second-fictitious-key", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-API-Key"))
        } finally {
            f.repo.remove(true)
            f.appScope.cancel()
            server.shutdown()
        }
    }

    @Test fun transitionsCancelAndAwaitDelayedHttpsVerification() = runBlocking<Unit> {
        for (operation in listOf("rotate", "replace", "remove")) {
            val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
            val trust = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate)
                .addTrustedCertificate(certificate.certificate).build()
            val server = okhttp3.mockwebserver.MockWebServer()
            server.useHttps(trust.sslSocketFactory(), false)
            server.start(java.net.InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
            val f = fixture()
            f.save("old")
            val replacement = if (operation == "remove") null else f.ticket("new", if (operation == "replace") "u2" else "u1")
            val activeCall = java.util.concurrent.atomic.AtomicReference<okhttp3.Call>()
            val verifier = ConnectionVerifier(java.time.Clock.systemUTC()) { base, token, tls ->
                ApiClientFactory.create(base, token, tls).newBuilder()
                    .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager)
                    .eventListener(object : okhttp3.EventListener() {
                        override fun callStart(call: okhttp3.Call) { activeCall.set(call) }
                    }).build()
            }
            f.verify = verifier::verify
            server.enqueue(okhttp3.mockwebserver.MockResponse().setHeader("Content-Type", "application/json")
                .setBody("{\"id\":\"u1\"}").throttleBody(1, 1, TimeUnit.SECONDS))
            val draft = f.repo.createDraft(server.url("/").newBuilder().host("localhost").build().toString(), "verification-secret")
            val pending = async { runCatching { f.repo.test(draft.handle.id) } }
            try {
                assertNotNull(withContext(Dispatchers.IO) { server.takeRequest(5, TimeUnit.SECONDS) })
                withTimeout(5000) {
                    if (replacement == null) f.repo.remove(true) else f.repo.commit(replacement, true)
                }
                assertTrue("$operation must cancel the verification call", activeCall.get().isCanceled())
                assertTrue(withTimeout(5000) { pending.await() }.exceptionOrNull() is CancellationException)
                assertEquals(1, server.requestCount)
            } finally {
                pending.cancelAndJoin()
                f.appScope.cancel()
                server.shutdown()
            }
        }
    }

    @Test fun failingInputClosureCannotAttachDiagnosticsToCancellationOrStaleDraft() = runBlocking<Unit> {
        for (cancel in listOf(false, true)) for (inspect in listOf(false, true)) {
            val f = fixture()
            val draft = f.repo.createDraft(BASE, "token")
            f.repo.discardDraft(draft.handle.id)
            val password = P12_PASSWORD.toCharArray()
            var closes = 0
            var failure: Throwable? = null
            val input = object : java.io.ByteArrayInputStream(p12) {
                override fun close() { closes++; throw IOException("provider-secret private-uri") }
            }
            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                if (cancel) currentCoroutineContext().cancel()
                try {
                    if (inspect) f.repo.inspectPkcs12(draft.handle.id, input, password)
                    else f.repo.importPkcs12(draft.handle.id, input, password, "client")
                } catch (caught: Throwable) { failure = caught }
            }
            job.join()
            assertTrue(if (cancel) failure is CancellationException else failure is StaleVerificationException)
            val caught = requireNotNull(failure)
            assertNull(caught.cause)
            assertTrue(caught.suppressed.isEmpty())
            assertFalse(caught.stackTraceToString().contains("provider-secret"))
            assertFalse(caught.stackTraceToString().contains("private-uri"))
            assertEquals(1, closes)
            assertTrue(password.all { it == '\u0000' })
        }
    }

    @Test fun pkcs12InputCloseRunsOffCallerThread() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft(BASE, "token")
        val callerThread = java.util.concurrent.atomic.AtomicReference<String>()
        val closeThread = java.util.concurrent.atomic.AtomicReference<String>()
        val singleThread = java.util.concurrent.Executors.newSingleThreadExecutor { Thread(it, "ui-caller-test-thread") }
        val dispatcher = singleThread.asCoroutineDispatcher()
        try {
            withContext(dispatcher) {
                callerThread.set(Thread.currentThread().name)
                val input = object : java.io.ByteArrayInputStream(p12) {
                    override fun close() {
                        closeThread.set(Thread.currentThread().name)
                        super.close()
                    }
                }
                f.repo.inspectPkcs12(draft.handle.id, input, P12_PASSWORD.toCharArray())
            }
            assertTrue(callerThread.get().startsWith("ui-caller-test-thread"))
            assertNotNull(closeThread.get())
            assertFalse("input.close() must not run on caller dispatcher", closeThread.get().startsWith("ui-caller-test-thread"))
        } finally {
            dispatcher.close()
            singleThread.shutdownNow()
        }
    }

    @Test fun staleSessionNetworkRequestThrowsStaleSessionExceptionNotAuthentication() = runBlocking<Unit> {
        val certificate = HeldCertificate.Builder().commonName("localhost").addSubjectAlternativeName("localhost").build()
        val trust = okhttp3.tls.HandshakeCertificates.Builder().heldCertificate(certificate)
            .addTrustedCertificate(certificate.certificate).build()
        val server = okhttp3.mockwebserver.MockWebServer()
        server.useHttps(trust.sslSocketFactory(), false)
        server.start(java.net.InetAddress.getByAddress("localhost", byteArrayOf(127, 0, 0, 1)), 0)
        val f = fixture()
        val baseUrl = server.url("/").newBuilder().host("localhost").build().toString()
        f.clientFactory = { base, token, tls ->
            ApiClientFactory.create(base, token, tls).newBuilder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager).build()
        }
        try {
            val draft1 = f.repo.createDraft(baseUrl, "first-token")
            f.repo.commit(f.repo.test(draft1.handle.id), false)
            val staleStamp = f.runtime.current.value!!
            val staleClient = f.network.client(staleStamp)
            val draft2 = f.repo.createDraft(baseUrl, "second-token")
            f.repo.commit(f.repo.test(draft2.handle.id), false)
            expect<StaleSessionException> {
                staleClient.newCall(okhttp3.Request.Builder().url(server.url("/api/v1/users/profile").newBuilder().host("localhost").build()).build())
                    .awaitResponse().close()
            }
            assertEquals(0, server.requestCount)
        } finally {
            f.repo.remove(true)
            f.appScope.cancel()
            server.shutdown()
        }
    }

    @Test fun discardDraftCancelsActiveVerification() = runBlocking<Unit> {
        val f = fixture()
        val entered = CompletableDeferred<Unit>()
        f.verify = { entered.complete(Unit); awaitCancellation() }
        val draft = f.repo.createDraft(BASE, "token")
        val pending = async { runCatching { f.repo.test(draft.handle.id) } }
        entered.await()
        f.repo.discardDraft(draft.handle.id)
        assertTrue(withTimeout(5000) { pending.await() }.exceptionOrNull() is CancellationException)
    }

    @Test fun resetAfterKeyUnavailableRequiresConfirmationAndWipesCorruptOrLostKeyState() = runBlocking<Unit> {
        val f = fixture()
        val saved = f.save("old-secret")
        val staleDraft = f.repo.createDraft(BASE, "draft-secret")
        f.records.keyLost = true
        val before = f.records.rawSnapshot()

        expect<AppFailureException> { f.repo.restore() }
        expect<ConfirmationRequiredException> { f.repo.resetAfterKeyUnavailable(false) }
        assertEquals(before, f.records.rawSnapshot())
        assertTrue(f.userFile.exists())
        assertEquals(0, f.purges)

        f.repo.resetAfterKeyUnavailable(true)
        assertNull(f.runtime.current.value)
        assertFalse(f.userFile.exists())
        assertEquals(1, f.purges)
        assertTrue(f.events.containsAll(listOf("stopAll", "purgeAll")))
        assertEquals(emptyMap<String, List<Byte>>(), f.records.rawSnapshot())
        expect<StaleVerificationException> { f.repo.draft(staleDraft.handle.id) }
        assertNull(f.repo.restore())

        val fresh = f.save("fresh-secret")
        assertNotEquals(saved.credentialRecord, fresh.credentialRecord)
        assertEquals("fresh-secret", f.records.open(fresh.credentialRecord).decodeToString())
    }

    @Test fun savedCertificateSummaryAndDraftSeedingSupportTokenOrCertificateOnlyRotation() = runBlocking<Unit> {
        val f = fixture()
        assertNull(f.repo.savedCertificateSummary())
        expect<StaleVerificationException> { f.repo.createDraftFromSaved() }

        f.useTls = true
        val initial = f.save("initial-token")
        val summary = f.repo.savedCertificateSummary()
        assertNotNull(summary)
        assertTrue(summary!!.subject.contains("fictitious-client"))
        assertTrue(summary.notBefore < summary.notAfter)
        assertEquals("CertificateSummary(redacted)", summary.toString())

        // Rotate ONLY API token while preserving sealed client certificate without original P12.
        val tokenOnlyDraft = f.repo.createDraftFromSaved(token = "rotated-token", keepCertificate = true)
        assertEquals(BASE, tokenOnlyDraft.apiBase)
        assertTrue(tokenOnlyDraft.hasToken)
        assertNotNull(tokenOnlyDraft.certificate)
        val afterTokenRotate = f.repo.commit(f.repo.test(tokenOnlyDraft.handle.id), false)
        assertEquals(initial.baseline, afterTokenRotate.baseline)
        assertEquals("rotated-token", f.records.open(afterTokenRotate.credentialRecord).decodeToString())
        assertNotNull(afterTokenRotate.certificateRecord)
        assertNotNull(f.repo.savedCertificateSummary())

        // Rotate ONLY client certificate while preserving saved API token.
        val certOnlyDraft = f.repo.createDraftFromSaved(keepCertificate = false)
        assertTrue(certOnlyDraft.hasToken)
        assertNull(certOnlyDraft.certificate)
        f.repo.importPkcs12(certOnlyDraft.handle.id, p12.inputStream(), P12_PASSWORD.toCharArray(), "client")
        val afterCertRotate = f.repo.commit(f.repo.test(certOnlyDraft.handle.id), false)
        assertEquals("rotated-token", f.records.open(afterCertRotate.credentialRecord).decodeToString())
        assertNotNull(afterCertRotate.certificateRecord)

        // Saved certificate summary remains readable even if the stored certificate has expired.
        val pointer = ConnectionCodec.pointer(f.records.open(CONNECTION_POINTER))
        val now = System.currentTimeMillis()
        val expired = HeldCertificate.Builder().commonName("expired-client")
            .validityInterval(now - 200_000, now - 100_000).build()
        f.records.seal(afterCertRotate.certificateRecord!!, encodedIdentity(expired))
        val expiredSummary = f.restart().repo.savedCertificateSummary()
        assertNotNull(expiredSummary)
        assertTrue(expiredSummary!!.subject.contains("expired-client"))
        assertTrue(expiredSummary.notAfter.isBefore(Instant.now()))
    }

    @Test fun sessionNetworkDefaultClientOmitsFixedCallTimeout() = runBlocking<Unit> {
        val f = fixture()
        val saved = f.save("streaming-token")
        val stamp = f.runtime.current.value!!
        val defaultNetwork = SessionNetwork(f.runtime, f.records, f.appScope)
        f.runtime.barrier { defaultNetwork.installLocked(saved, stamp) }
        val client = defaultNetwork.client(stamp)
        try {
            assertEquals(0, client.callTimeoutMillis)
            assertTrue(client.readTimeoutMillis > 0)
        } finally {
            defaultNetwork.stopAll()
            f.appScope.cancel()
        }
    }

    @Test fun allParticipantsCanStopBeforeAnyJoinCompletes() = runBlocking<Unit> {
        val secondStopped = CompletableDeferred<Unit>()
        var firstStopped = false
        val lifecycle = IdentityLifecycle(listOf(
            object : IdentityLifecycle.Participant {
                override suspend fun stop(identity: IdentityKey) { secondStopped.await(); firstStopped = true }
                override suspend fun stopAndPurge(identity: IdentityKey) { assertTrue(firstStopped) }
                override suspend fun stopAll() = Unit
                override suspend fun stopAndPurgeAll() = Unit
            },
            object : IdentityLifecycle.Participant {
                override suspend fun stop(identity: IdentityKey) { secondStopped.complete(Unit) }
                override suspend fun stopAndPurge(identity: IdentityKey) { assertTrue(firstStopped) }
                override suspend fun stopAll() = Unit
                override suspend fun stopAndPurgeAll() = Unit
            },
        ))
        withTimeout(1000) { lifecycle.stopAndPurge(IDENTITY) }
        assertTrue(firstStopped)
    }

    @Test fun oneStopFailureDoesNotLeaveOtherParticipantsRunning() = runBlocking<Unit> {
        var secondStopped = false
        val lifecycle = IdentityLifecycle(listOf(
            object : IdentityLifecycle.Participant {
                override suspend fun stop(identity: IdentityKey) { throw IOException("test stop failure") }
                override suspend fun stopAndPurge(identity: IdentityKey) { fail("No purge after failed stop") }
                override suspend fun stopAll() = Unit
                override suspend fun stopAndPurgeAll() = Unit
            },
            object : IdentityLifecycle.Participant {
                override suspend fun stop(identity: IdentityKey) { secondStopped = true }
                override suspend fun stopAndPurge(identity: IdentityKey) { fail("No purge after failed stop") }
                override suspend fun stopAll() = Unit
                override suspend fun stopAndPurgeAll() = Unit
            },
        ))
        expect<IOException> { lifecycle.stopAndPurge(IDENTITY) }
        assertTrue(secondStopped)
    }

    @Test fun corruptOrphanBlocksCollectionBeforeAnyArtifactIsDeleted() = runBlocking<Unit> {
        val f = fixture()
        val first = "conn_credential_${UUID.randomUUID().toString().replace("-", "") }"
        val second = "conn_credential_${UUID.randomUUID().toString().replace("-", "") }"
        f.records.seal(first, byteArrayOf(1))
        f.records.seal(second, byteArrayOf(2))
        f.records.corrupt(second)
        val before = f.records.rawSnapshot()
        expect<AppFailureException> { f.repo.restore() }
        assertEquals(before, f.records.rawSnapshot())
        assertNull(f.runtime.current.value)
    }

    @Test fun acknowledgedPurgeWriteWithAuthoritativeStagedBackupCannotPurge() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        f.records.preserveJournalBackup = true
        expect<AppFailureException> { f.repo.commit(f.ticket("new", "u2"), true) }
        assertTrue(f.userFile.exists())
        assertEquals(0, f.purges)
        assertNull(f.runtime.current.value)
        f.records.preserveJournalBackup = false
        assertEquals(old, f.restart().repo.restore())
    }

    @Test fun uncommittedJournalArtifactRollsBackToCompleteOldPointer() = runBlocking<Unit> {
        val f = fixture()
        val old = f.save("old")
        f.records.pending(CONNECTION_JOURNAL)
        val orphan = "conn_credential_${UUID.randomUUID().toString().replace("-", "") }"
        f.records.seal(orphan, "staged".toByteArray())
        assertEquals(old, f.restart().repo.restore())
        assertFalse(f.records.exists(CONNECTION_JOURNAL))
        assertFalse(f.records.exists(orphan))
        assertTrue(f.userFile.exists())
    }

    @Test fun interruptedFirstPointerWriteResumesCommittedPurgeIntent() = runBlocking<Unit> {
        val f = fixture()
        f.effects.failName = "seal:$CONNECTION_POINTER"
        expect<AppFailureException> { f.save("new") }
        f.effects.failName = null
        f.records.pending(CONNECTION_POINTER)
        val restored = f.restart().repo.restore()!!
        assertEquals("new", f.records.open(restored.credentialRecord).decodeToString())
        assertFalse(f.records.exists(CONNECTION_JOURNAL))
    }

    @Test fun providerCloseAndStorageDiagnosticsCannotEscapeRepository() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft(BASE, "token")
        val password = P12_PASSWORD.toCharArray()
        val input = object : java.io.ByteArrayInputStream(p12) {
            override fun close() { throw IOException("provider-secret private-uri") }
        }
        val failure = expect<Pkcs12ImportException> { f.repo.inspectPkcs12(draft.handle.id, input, password) }
        assertFalse(failure.stackTraceToString().contains("provider-secret"))
        assertFalse(failure.stackTraceToString().contains("private-uri"))
        assertTrue(password.all { it == '\u0000' })
    }

    @Test fun failingCloseOnImportPkcs12DoesNotMutateDraft() = runBlocking<Unit> {
        val f = fixture()
        val draft = f.repo.createDraft(BASE, "token")
        val password = P12_PASSWORD.toCharArray()
        var closes = 0
        val input = object : java.io.ByteArrayInputStream(p12) {
            override fun close() { closes++; throw IOException("provider-secret private-uri") }
        }
        val failure = expect<Pkcs12ImportException> { f.repo.importPkcs12(draft.handle.id, input, password, "client") }
        assertEquals(Pkcs12Failure.ReadFailed, failure.failure)
        assertNull(failure.cause)
        assertEquals(1, closes)
        assertTrue(password.all { it == '\u0000' })
        val unchanged = f.repo.draft(draft.handle.id)
        assertEquals(0L, unchanged.revision)
        assertNull(unchanged.certificate)
    }

    @Test fun concurrentRemovalDuringSavedReadThrowsStaleNotKeyUnavailable() = runBlocking<Unit> {
        for (readSummary in listOf(true, false)) {
            val f = fixture()
            f.useTls = true
            val saved = f.save("initial-token")
            val targetRecord = if (readSummary) saved.certificateRecord!! else saved.credentialRecord
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            f.records.onBeforeOpen = { name ->
                if (name == targetRecord) {
                    entered.complete(Unit)
                    runBlocking { release.await() }
                }
            }
            val reader = async(Dispatchers.IO) {
                runCatching {
                    if (readSummary) f.repo.savedCertificateSummary()
                    else f.repo.createDraftFromSaved()
                }
            }
            entered.await()
            f.records.onBeforeOpen = null
            f.repo.remove(true)
            release.complete(Unit)
            val failure = reader.await().exceptionOrNull()
            assertTrue(
                "Concurrent removal must not surface false KeyUnavailable, got $failure",
                failure is StaleVerificationException || failure is ConnectionBusyException,
            )
        }
    }

    @Test fun storageDiagnosticsCannotEscapeRepository() = runBlocking<Unit> {
        val f = fixture()
        f.save("old")
        f.beforePurge = { throw IOException("storage-secret private-path") }
        val storage = expect<AppFailureException> { f.repo.remove(true) }
        assertEquals(AppFailure.Storage, storage.failure)
        assertFalse(storage.stackTraceToString().contains("storage-secret"))
        assertNull(storage.cause)
        assertTrue(storage.suppressed.isEmpty())
    }

    @Test fun oversizedMetadataReportsLimitWithoutEchoingItsContent() = runBlocking<Unit> {
        val f = fixture()
        val ticket = f.ticket("token", "private-user-" + "x".repeat(65536))
        val failure = expect<AppFailureException> { f.repo.commit(ticket, false) }
        assertEquals(AppFailure.Limit, failure.failure)
        assertFalse(failure.stackTraceToString().contains("private-user-"))
        assertNull(f.runtime.current.value)
    }

    private suspend inline fun <reified T : Throwable> expect(crossinline block: suspend () -> Unit): T {
        try { block() } catch (failure: Throwable) {
            if (failure is T) return failure
            throw AssertionError("Expected ${T::class.java.simpleName}, got $failure", failure)
        }
        throw AssertionError("Expected ${T::class.java.simpleName}")
    }

    private fun fixture(): Fixture = Fixture(FileRecords(temporary.newFolder()), temporary.newFolder())

    private inner class Fixture(val records: FileRecords, private val userRoot: File) {
        val effects = records.effects
        val runtime = SessionRuntime()
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val userFile = File(userRoot, "user-state")
        var baseline = Instant.parse("2026-12-08T00:00:00Z")
        var fallback = true
        var user = "u1"
        var capabilities = ConnectionCapabilities(Capability.AVAILABLE, Capability.UNVERIFIED, Capability.DENIED)
        var verify: suspend (ConnectionDraft) -> VerifiedConnection = { report(it) }
        var beforePurge: suspend () -> Unit = {}
        var useTls = false
        var networkCreations = 0
        var clientFactory: suspend (okhttp3.HttpUrl, () -> String, TlsIdentity?) -> OkHttpClient = ApiClientFactory::create
        val network = SessionNetwork(runtime, records, appScope) { base, token, tls ->
            networkCreations++
            clientFactory(base, token, tls)
        }
        val events = mutableListOf<String>()
        var purges = 0
        val participant = object : IdentityLifecycle.Participant {
            override suspend fun stop(identity: IdentityKey) {
                assertNull(runtime.current.value)
                events += "stop"
            }
            override suspend fun stopAndPurge(identity: IdentityKey) {
                assertNull(runtime.current.value)
                beforePurge()
                events += "purge"
                effects.run("purge:partial") { userFile.delete(); purges++ }
                effects.run("purge:complete") { File(userRoot, "second").delete() }
            }
            override suspend fun stopAll() {
                assertNull(runtime.current.value)
                events += "stopAll"
            }
            override suspend fun stopAndPurgeAll() {
                assertNull(runtime.current.value)
                beforePurge()
                events += "purgeAll"
                effects.run("purge:partial") { userFile.delete(); purges++ }
                effects.run("purge:complete") { File(userRoot, "second").delete() }
            }
        }
        val repo = DefaultConnectionRepository(records, runtime, IdentityLifecycle(listOf(network, participant)), network,
            ConnectionCoordinator()) { verify(it) }

        suspend fun ticket(token: String, user: String = "u1"): VerifiedConnection {
            this.user = user
            val draft = repo.createDraft(BASE, token)
            if (useTls) repo.importPkcs12(draft.handle.id, p12.inputStream(), P12_PASSWORD.toCharArray(), "client")
            return repo.test(draft.handle.id)
        }
        suspend fun save(token: String): SavedConnection = repo.commit(ticket(token), false).also {
            if (!userFile.exists()) { userFile.writeText("fictitious user state"); File(userRoot, "second").writeText("second") }
        }
        suspend fun change(operation: String) {
            if (operation == "remove") repo.remove(true)
            else repo.commit(ticket("new", if (operation == "replace") "u2" else "u1"), true)
        }
        fun report(draft: ConnectionDraft) = VerifiedConnection(draft.draftId, draft.revision,
            IdentityKey(draft.apiBase.toString(), user), capabilities, baseline, fallback)
        fun restart(): Fixture = Fixture(records, userRoot).also {
            it.verify = { error("Offline restore must not verify") }
        }
    }

    private class Effects {
        val trace = mutableListOf<String>()
        var failAt: Int? = null
        var failName: String? = null
        var after = false
        fun run(name: String, effect: () -> Unit) {
            val fail = trace.size == failAt || name == failName
            trace += name
            if (fail && !after) throw IOException("Injected storage failure")
            effect()
            if (fail && after) throw IOException("Injected storage failure after effect")
        }
    }

    private class FileRecords(private val directory: File) : EncryptedRecords {
        val effects = Effects()
        private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var keyLost = false
        var preserveJournalBackup = false
        @Volatile var onBeforeOpen: ((String) -> Unit)? = null
        override fun inventory(): List<VaultRecord> {
            val files = directory.listFiles() ?: throw AppFailureException(AppFailure.Storage)
            if (files.isNotEmpty() && keyLost) throw AppFailureException(AppFailure.KeyUnavailable)
            return files.groupBy { it.name.removeSuffix(".new").removeSuffix(".bak") }.map { (name, artifacts) ->
                VaultRecord(name, artifacts.any { it.name == name || it.name == "$name.bak" },
                    artifacts.any { it.name == "$name.new" })
            }
        }
        override fun exists(name: String) = inventory().any { it.name == name }
        override fun seal(name: String, plaintext: ByteArray) = effects.run("seal:$name") {
            if (keyLost) throw AppFailureException(AppFailure.KeyUnavailable)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            cipher.updateAAD(name.toByteArray())
            val file = File(directory, name)
            if (preserveJournalBackup && name == CONNECTION_JOURNAL && file.exists()) {
                file.copyTo(File(directory, "$name.bak"), overwrite = true)
            }
            file.writeBytes(cipher.iv + cipher.doFinal(plaintext))
        }
        override fun open(name: String): ByteArray {
            onBeforeOpen?.invoke(name)
            try {
                if (keyLost) throw IOException()
                val backup = File(directory, "$name.bak")
                if (backup.exists()) {
                    backup.copyTo(File(directory, name), overwrite = true)
                    check(backup.delete())
                }
                val bytes = File(directory, name).readBytes()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
                cipher.updateAAD(name.toByteArray())
                return cipher.doFinal(bytes.copyOfRange(12, bytes.size))
            } catch (_: Exception) { throw AppFailureException(AppFailure.KeyUnavailable) }
        }
        override fun remove(name: String) = effects.run("remove:$name") {
            listOf(name, "$name.bak", "$name.new").forEach { Files.deleteIfExists(File(directory, it).toPath()) }
        }
        override fun reset() = effects.run("reset") {
            directory.listFiles()?.forEach { Files.deleteIfExists(it.toPath()) }
            keyLost = false
        }
        fun pending(name: String) { File(directory, "$name.new").writeBytes(byteArrayOf(1)) }
        fun corrupt(name: String) { File(directory, name).appendBytes(byteArrayOf(99)) }
        fun rawSnapshot() = directory.listFiles()!!.associate { it.name to it.readBytes().toList() }
    }

    private companion object {
        const val BASE = "https://archive.example/api/v1/"
        val IDENTITY = IdentityKey(BASE, "u1")
        const val P12_PASSWORD = "fixture-password"
        val p12: ByteArray by lazy {
            val certificate = HeldCertificate.Builder().commonName("fictitious-client").build()
            val store = java.security.KeyStore.getInstance("PKCS12").apply {
                load(null, null)
                setKeyEntry("client", certificate.keyPair.private, P12_PASSWORD.toCharArray(), arrayOf(certificate.certificate))
            }
            ByteArrayOutputStream().also { store.store(it, P12_PASSWORD.toCharArray()) }.toByteArray()
        }
    }

    private fun encodedIdentity(certificate: HeldCertificate): ByteArray = ByteArrayOutputStream().also { buffer ->
        DataOutputStream(buffer).use { output ->
            output.writeInt(1)
            output.writeByte(if (certificate.keyPair.private.algorithm == "RSA") 0 else 1)
            val key = certificate.keyPair.private.encoded
            output.writeInt(key.size)
            output.write(key)
            output.writeInt(1)
            val cert = certificate.certificate.encoded
            output.writeInt(cert.size)
            output.write(cert)
        }
    }.toByteArray()
}
