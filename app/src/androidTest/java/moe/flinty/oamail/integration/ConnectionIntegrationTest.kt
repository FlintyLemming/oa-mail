package moe.flinty.oamail.integration

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Instant
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import moe.flinty.oamail.connection.Capability
import moe.flinty.oamail.connection.ConnectionCapabilities
import moe.flinty.oamail.connection.Pkcs12Failure
import moe.flinty.oamail.connection.Pkcs12ImportException
import moe.flinty.oamail.connection.Pkcs12Importer
import moe.flinty.oamail.connection.SavedConnection
import moe.flinty.oamail.connection.StaleSessionException
import moe.flinty.oamail.core.AppFailure
import moe.flinty.oamail.core.AppFailureException
import moe.flinty.oamail.core.IdentityKey
import moe.flinty.oamail.core.MailKey
import moe.flinty.oamail.core.ReadStatus
import moe.flinty.oamail.core.SessionStamp
import moe.flinty.oamail.mail.ListQuery
import moe.flinty.oamail.state.ReadFacts
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ConnectionIntegrationTest {
    private val closeables = mutableListOf<AutoCloseable>()

    @After
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        closeables.clear()
    }

    private fun <T : AutoCloseable> track(resource: T): T = resource.also { closeables += it }

    @Test
    fun plainHttpsConnectsWithTestCaAndProductionTrustRejectsCustomCa() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = false) }

        // 1. Production TrustManager (no test CA injected) MUST reject the local test CA.
        val prodDeps = track(IntegrationAppDependencies(trustedCa = null, tag = "plain-prod"))
        val prodDraft = prodDeps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertTlsConnectionRejected(
            server = server,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            prodDeps.connectionRepository.test(prodDraft.handle.id)
        }

        // 2. Test-CA injected AppDependencies connects cleanly over plain HTTPS (no client cert).
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "plain-ok"))
        val draft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val verified = deps.connectionRepository.test(draft.handle.id)
        assertEquals(
            ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
            verified.capabilities,
        )
        assertEquals(ArchiveScenario.FIXTURE_USER_ID, verified.identity.userId)
        assertEquals("${server.rawAddress("/oa")}/api/v1/", verified.identity.apiBase)
        assertEquals(ArchiveScenario.FIXTURE_PROFILE_DATE, verified.baselineCandidate)
        assertFalse(verified.deviceClockFallback)

        val saved = deps.connectionRepository.commit(verified, confirmIdentityChange = false)
        assertNull(saved.certificateRecord)
        val stamp = requireNotNull(deps.currentSession.value)

        val sources = deps.openArchiverApi.sources(stamp)
        assertEquals(2, sources.size)

        val recorded = server.requests()
        assertTrue(recorded.size >= 6)
        assertApiKeyOnlyNoBearer(recorded, ArchiveScenario.FIXTURE_TOKEN)
        recorded.forEach { req ->
            assertTrue("Plain HTTPS should not present client certs", req.handshake!!.peerCertificates.isEmpty())
        }
    }

    @Test
    fun missingClientCertFailsMtlsHandshakeWithoutCallingApi() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = true) }
        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "missing-cert"))

        val draft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        val error = expectAppFailure { deps.connectionRepository.test(draft.handle.id) }
        assertNotEquals(
            "Missing mTLS client cert must never be misclassified as API key auth error",
            AppFailure.Authentication,
            error.failure,
        )
        assertEquals(AppFailure.ServerTls, error.failure)
        assertSanitizedFailure(error, ArchiveScenario.FIXTURE_TOKEN)
        assertTrue("Server must receive zero HTTP requests when mTLS handshake fails", server.requests().isEmpty())
    }

    @Test
    fun validClientCertImportedViaPkcs12AuthenticatesMtlsAndNeverEntersServerTrust() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = true) }
        val clientEntry = IntegrationCertificates.clientAuthLeaf(
            issuer = server.ca,
            commonName = "valid-mtls-client",
        )
        val p12Bytes = IntegrationCertificates.pkcs12("client-main" to clientEntry)

        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "valid-mtls"))
        val draft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)

        // Real 01 inspectPkcs12 + importPkcs12 path, checking password wiping.
        val inspectPassword = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val options = deps.connectionRepository.inspectPkcs12(draft.handle.id, p12Bytes.inputStream(), inspectPassword)
        assertTrue("Inspect must wipe password buffer", inspectPassword.all { it == '\u0000' })
        assertEquals(listOf("client-main"), options.map { it.alias })
        assertTrue(options.single().subject.contains("valid-mtls-client"))

        val importPassword = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val updatedDraft = deps.connectionRepository.importPkcs12(
            draft.handle.id,
            p12Bytes.inputStream(),
            importPassword,
            "client-main",
        )
        assertTrue("Import must wipe password buffer", importPassword.all { it == '\u0000' })
        assertNotNull(updatedDraft.certificate)

        val verified = deps.connectionRepository.test(draft.handle.id)
        assertEquals(
            ConnectionCapabilities(Capability.AVAILABLE, Capability.AVAILABLE, Capability.AVAILABLE),
            verified.capabilities,
        )
        val saved = deps.connectionRepository.commit(verified, confirmIdentityChange = false)
        assertNotNull(saved.certificateRecord)
        val summary = requireNotNull(deps.connectionRepository.savedCertificateSummary())
        assertTrue(summary.subject.contains("valid-mtls-client"))

        val stamp = requireNotNull(deps.currentSession.value)
        assertEquals(2, deps.openArchiverApi.sources(stamp).size)

        val recorded = server.requests()
        assertTrue(recorded.size >= 6)
        assertApiKeyOnlyNoBearer(recorded, ArchiveScenario.FIXTURE_TOKEN)
        recorded.forEach { req ->
            assertEquals(
                "Every mTLS request must present the imported client leaf",
                clientEntry.leaf,
                req.handshake!!.peerCertificates.first(),
            )
        }

        // Verify production ApiClientFactory with this exact TlsIdentity NEVER adds client CA chain to server trust.
        val tlsIdentity = Pkcs12Importer().importSelected(
            p12Bytes.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "client-main",
        )
        val prodClient = IntegrationClientFactory.createWithProductionTrust(
            base = server.apiBaseUrl(),
            token = { ArchiveScenario.FIXTURE_TOKEN },
            tls = tlsIdentity,
        )
        try {
            val requestCountBefore = server.requests().size
            val prodError = assertThrows(AppFailureException::class.java) {
                prodClient.newCall(
                    Request.Builder().url(server.apiBaseUrl("/oa/api/v1/users/profile")).get().build(),
                ).execute().close()
            }
            assertEquals(AppFailure.ServerTls, prodError.failure)
            assertEquals(requestCountBefore, server.requests().size)
        } finally {
            prodClient.dispatcher.cancelAll()
            prodClient.connectionPool.evictAll()
            prodClient.dispatcher.executorService.shutdownNow()
        }
    }

    @Test
    fun wrongCaRejectedForBothServerTrustAndClientAuth() = runBlocking<Unit> {
        val serverCa = LocalArchiveServer.defaultCa("server-ca")
        val unrelatedCa = LocalArchiveServer.defaultCa("unrelated-ca")

        // Case A: Server cert signed by serverCa, client trusts only unrelatedCa (even with valid client cert).
        val serverA = track(LocalArchiveServer(ca = serverCa, clientTrustCa = serverCa)).apply {
            start(requireClientCertificate = false)
        }
        val clientSignedByServerCa = IntegrationCertificates.clientAuthLeaf(issuer = serverCa, commonName = "client-a")
        val p12A = IntegrationCertificates.pkcs12("client" to clientSignedByServerCa)

        val depsWrongServerCa = track(IntegrationAppDependencies(trustedCa = unrelatedCa, tag = "wrong-server-ca"))
        val draftA = depsWrongServerCa.connectionRepository.createDraft(serverA.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        depsWrongServerCa.connectionRepository.importPkcs12(
            draftA.handle.id,
            p12A.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "client",
        )
        assertTlsConnectionRejected(
            server = serverA,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            depsWrongServerCa.connectionRepository.test(draftA.handle.id)
        }

        // Case B: Server requires client cert signed by serverCa, client presents client cert signed by unrelatedCa.
        val serverB = track(LocalArchiveServer(ca = serverCa, clientTrustCa = serverCa)).apply {
            start(requireClientCertificate = true)
        }
        val wrongClientEntry = IntegrationCertificates.clientAuthLeaf(issuer = unrelatedCa, commonName = "client-wrong-ca")
        val p12WrongClient = IntegrationCertificates.pkcs12("wrong-client" to wrongClientEntry)

        val depsWrongClientCa = track(IntegrationAppDependencies(trustedCa = serverCa, tag = "wrong-client-ca"))
        val draftB = depsWrongClientCa.connectionRepository.createDraft(serverB.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        depsWrongClientCa.connectionRepository.importPkcs12(
            draftB.handle.id,
            p12WrongClient.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "wrong-client",
        )
        assertTlsConnectionRejected(
            server = serverB,
            expectedFailure = AppFailure.ClientTlsUncertain,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            depsWrongClientCa.connectionRepository.test(draftB.handle.id)
        }
    }

    @Test
    fun sanMismatchRejectedWithAndWithoutClientCertificate() = runBlocking<Unit> {
        val ca = LocalArchiveServer.defaultCa("san-test-ca")
        val wrongSanServerCert = LocalArchiveServer.defaultServerCertificate(
            ca = ca,
            commonName = "wrong-host.example",
            sans = listOf("wrong-host.example"),
        )

        // Case A: Plain HTTPS with SAN mismatch.
        val plainServer = track(LocalArchiveServer(ca = ca, serverCertificate = wrongSanServerCert)).apply {
            start(requireClientCertificate = false)
        }
        val plainDeps = track(IntegrationAppDependencies(trustedCa = ca, tag = "san-plain"))
        val plainDraft = plainDeps.connectionRepository.createDraft(plainServer.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertTlsConnectionRejected(
            server = plainServer,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            plainDeps.connectionRepository.test(plainDraft.handle.id)
        }

        // Case B: mTLS with valid client cert STILL enforces strict hostname/SAN verification.
        val mtlsServer = track(LocalArchiveServer(ca = ca, serverCertificate = wrongSanServerCert)).apply {
            start(requireClientCertificate = true)
        }
        val clientEntry = IntegrationCertificates.clientAuthLeaf(issuer = ca, commonName = "san-mtls-client")
        val p12 = IntegrationCertificates.pkcs12("client" to clientEntry)
        val mtlsDeps = track(IntegrationAppDependencies(trustedCa = ca, tag = "san-mtls"))
        val mtlsDraft = mtlsDeps.connectionRepository.createDraft(mtlsServer.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        mtlsDeps.connectionRepository.importPkcs12(
            mtlsDraft.handle.id,
            p12.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "client",
        )
        assertTlsConnectionRejected(
            server = mtlsServer,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            mtlsDeps.connectionRepository.test(mtlsDraft.handle.id)
        }
    }

    @Test
    fun expiredAndNotYetValidCertificatesRejectedForBothClientAndServer() = runBlocking<Unit> {
        val now = System.currentTimeMillis()
        val ca = LocalArchiveServer.defaultCa("validity-test-ca")

        // Case A: Expired and not-yet-valid client certificates rejected at 01 P12 import stage,
        // keeping an existing working connection intact.
        val validServer = track(LocalArchiveServer(ca = ca)).apply { start(requireClientCertificate = false) }
        val deps = track(IntegrationAppDependencies(trustedCa = ca, tag = "validity-client"))
        val (savedBefore, stampBefore) = deps.connectAndCommit(validServer.rawAddress("/oa"))

        val expiredClient = IntegrationCertificates.clientAuthLeaf(
            issuer = ca,
            commonName = "expired-client",
            notBeforeMillis = now - 300_000L,
            notAfterMillis = now - 60_000L,
        )
        val futureClient = IntegrationCertificates.clientAuthLeaf(
            issuer = ca,
            commonName = "future-client",
            notBeforeMillis = now + 60_000L,
            notAfterMillis = now + 300_000L,
        )
        val expiredP12 = IntegrationCertificates.pkcs12("expired" to expiredClient)
        val futureP12 = IntegrationCertificates.pkcs12("future" to futureClient)

        val draft = deps.connectionRepository.createDraftFromSaved(keepCertificate = false)

        val expiredInspectPw = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val expiredErr = expectPkcs12Failure {
            deps.connectionRepository.inspectPkcs12(draft.handle.id, expiredP12.inputStream(), expiredInspectPw)
        }
        assertEquals(Pkcs12Failure.Expired, expiredErr.failure)
        assertTrue(expiredInspectPw.all { it == '\u0000' })

        val expiredImportPw = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val expiredImportErr = expectPkcs12Failure {
            deps.connectionRepository.importPkcs12(draft.handle.id, expiredP12.inputStream(), expiredImportPw, "expired")
        }
        assertEquals(Pkcs12Failure.Expired, expiredImportErr.failure)
        assertTrue(expiredImportPw.all { it == '\u0000' })

        val futureInspectPw = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val futureErr = expectPkcs12Failure {
            deps.connectionRepository.inspectPkcs12(draft.handle.id, futureP12.inputStream(), futureInspectPw)
        }
        assertEquals(Pkcs12Failure.NotYetValid, futureErr.failure)
        assertTrue(futureInspectPw.all { it == '\u0000' })

        val futureImportPw = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val futureImportErr = expectPkcs12Failure {
            deps.connectionRepository.importPkcs12(draft.handle.id, futureP12.inputStream(), futureImportPw, "future")
        }
        assertEquals(Pkcs12Failure.NotYetValid, futureImportErr.failure)
        assertTrue(futureImportPw.all { it == '\u0000' })

        // Existing saved connection remains active and unaffected.
        assertEquals(stampBefore, deps.currentSession.value)
        assertEquals(savedBefore, deps.connectionRepository.restore())
        assertEquals(2, deps.openArchiverApi.sources(stampBefore).size)

        // Case B: Expired and not-yet-valid server certificates rejected during TLS handshake.
        val expiredServerCert = LocalArchiveServer.defaultServerCertificate(
            ca = ca,
            notBeforeMillis = now - 300_000L,
            notAfterMillis = now - 60_000L,
        )
        val expiredServer = track(LocalArchiveServer(ca = ca, serverCertificate = expiredServerCert)).apply {
            start(requireClientCertificate = false)
        }
        val expiredServerDraft = deps.connectionRepository.createDraft(expiredServer.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertTlsConnectionRejected(
            server = expiredServer,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            deps.connectionRepository.test(expiredServerDraft.handle.id)
        }

        val futureServerCert = LocalArchiveServer.defaultServerCertificate(
            ca = ca,
            notBeforeMillis = now + 60_000L,
            notAfterMillis = now + 300_000L,
        )
        val futureServer = track(LocalArchiveServer(ca = ca, serverCertificate = futureServerCert)).apply {
            start(requireClientCertificate = false)
        }
        val futureServerDraft = deps.connectionRepository.createDraft(futureServer.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)
        assertTlsConnectionRejected(
            server = futureServer,
            expectedFailure = AppFailure.ServerTls,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            deps.connectionRepository.test(futureServerDraft.handle.id)
        }
    }

    @Test
    fun multiAliasPkcs12RequiresExplicitSelectionAndUsesSelectedAlias() = runBlocking<Unit> {
        val server = track(LocalArchiveServer()).apply { start(requireClientCertificate = true) }
        val wrongCa = LocalArchiveServer.defaultCa("multi-alias-wrong-ca")
        val now = System.currentTimeMillis()

        val untrustedEntry = IntegrationCertificates.clientAuthLeaf(
            issuer = wrongCa,
            commonName = "client-untrusted-alias",
            rsa = false,
        )
        val trustedEntry = IntegrationCertificates.clientAuthLeaf(
            issuer = server.ca,
            commonName = "client-trusted-alias",
            rsa = true,
        )
        val expiredEntry = IntegrationCertificates.clientAuthLeaf(
            issuer = server.ca,
            commonName = "client-expired-alias",
            notBeforeMillis = now - 300_000L,
            notAfterMillis = now - 60_000L,
        )
        val multiP12 = IntegrationCertificates.pkcs12(
            "alias-untrusted" to untrustedEntry,
            "alias-trusted" to trustedEntry,
            "alias-expired" to expiredEntry,
        )

        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "multi-alias"))
        val draft = deps.connectionRepository.createDraft(server.rawAddress("/oa"), ArchiveScenario.FIXTURE_TOKEN)

        // Inspect exposes both usable aliases (filtering out expired) so the user must choose explicitly.
        val inspectPw = ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray()
        val options = deps.connectionRepository.inspectPkcs12(draft.handle.id, multiP12.inputStream(), inspectPw)
        assertTrue(inspectPw.all { it == '\u0000' })
        assertEquals(setOf("alias-trusted", "alias-untrusted"), options.map { it.alias }.toSet())

        // Unknown alias rejected cleanly.
        val missingAliasErr = expectPkcs12Failure {
            deps.connectionRepository.importPkcs12(
                draft.handle.id,
                multiP12.inputStream(),
                ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
                "alias-nonexistent",
            )
        }
        assertEquals(Pkcs12Failure.AliasNotFound, missingAliasErr.failure)

        // Selecting the wrong-CA alias imports locally (valid clientAuth) but fails mTLS handshake.
        deps.connectionRepository.importPkcs12(
            draft.handle.id,
            multiP12.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "alias-untrusted",
        )
        assertTlsConnectionRejected(
            server = server,
            expectedFailure = AppFailure.ClientTlsUncertain,
            tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
        ) {
            deps.connectionRepository.test(draft.handle.id)
        }

        // Selecting the trusted alias succeeds end-to-end and presents that exact RSA certificate.
        deps.connectionRepository.importPkcs12(
            draft.handle.id,
            multiP12.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "alias-trusted",
        )
        val verified = deps.connectionRepository.test(draft.handle.id)
        deps.connectionRepository.commit(verified, confirmIdentityChange = false)

        val recorded = server.requests()
        assertTrue(recorded.isNotEmpty())
        assertApiKeyOnlyNoBearer(recorded, ArchiveScenario.FIXTURE_TOKEN)
        recorded.forEach { req ->
            assertEquals(trustedEntry.leaf, req.handshake!!.peerCertificates.first())
        }
    }

    @Test
    fun sameIdentityTokenAndClientCertRotationPreservesBaselineStateAndCache() = runBlocking<Unit> {
        val tokenV1 = "rotation-fixture-token-v1"
        val tokenV2 = "rotation-fixture-token-v2"
        val tokenV3 = "rotation-fixture-token-v3"

        val server = track(
            LocalArchiveServer(
                initialScenario = ArchiveScenario.default().copy(expectedApiKey = tokenV1),
            ),
        ).apply { start(requireClientCertificate = true) }

        val certV1 = IntegrationCertificates.clientAuthLeaf(issuer = server.ca, commonName = "rotation-client-v1")
        val certV2 = IntegrationCertificates.clientAuthLeaf(issuer = server.ca, commonName = "rotation-client-v2")
        val p12V1 = IntegrationCertificates.pkcs12("v1" to certV1)
        val p12V2 = IntegrationCertificates.pkcs12("v2" to certV2)

        val deps = track(IntegrationAppDependencies(trustedCa = server.ca, tag = "rotation"))
        val (savedV1, stamp1) = deps.connectAndCommit(
            rawBaseUrl = server.rawAddress("/oa"),
            token = tokenV1,
            p12Bytes = p12V1,
            alias = "v1",
        )
        assertEquals(ArchiveScenario.FIXTURE_PROFILE_DATE, savedV1.baseline)

        // Populate persistent user state AND mail cache under V1.
        val mailFlow = deps.mailRepository.list(ListQuery())
        deps.mailRepository.refresh()
        assertEquals(2, mailFlow.first().items.size)

        val mail1Key = MailKey(savedV1.identity, "mail-0001")
        val servicesBefore = deps.identityServices(savedV1.identity)
        servicesBefore.readStateStore.markOpened(mail1Key)
        servicesBefore.imagePermissionStore.allow("alice@example.test")

        // Server rotates accepted token to V2 and returns a LATER Profile Date header.
        server.clearRequests()
        server.enqueueScenario(
            ArchiveScenario.default().copy(
                expectedApiKey = tokenV2,
                profileDateHeader = "Wed, 9 Dec 2026 12:00:00 GMT",
            ),
        )

        // Rotate both token and client certificate for the SAME identity (no identity-change confirmation needed).
        val rotateDraft = deps.connectionRepository.createDraftFromSaved(
            token = tokenV2,
            keepCertificate = false,
        )
        deps.connectionRepository.importPkcs12(
            rotateDraft.handle.id,
            p12V2.inputStream(),
            ArchiveScenario.FIXTURE_P12_PASSWORD.toCharArray(),
            "v2",
        )
        val verifiedV2 = deps.connectionRepository.test(rotateDraft.handle.id)
        val savedV2 = deps.connectionRepository.commit(verifiedV2, confirmIdentityChange = false)
        val stamp2 = requireNotNull(deps.currentSession.value)

        // Old session stamp MUST be rejected as stale.
        val oldStampRejected = try {
            deps.openArchiverApi.sources(stamp1)
            false
        } catch (_: StaleSessionException) {
            true
        }
        assertTrue("Old session stamp must throw StaleSessionException after rotation", oldStampRejected)

        // Verify live calls under rotated session use V2 token and V2 client cert.
        server.clearRequests()
        assertEquals(2, deps.openArchiverApi.sources(stamp2).size)
        val v2Request = server.requests().single()
        assertEquals(tokenV2, v2Request.getHeader("X-API-Key"))
        assertNull(v2Request.getHeader("Authorization"))
        assertEquals(certV2.leaf, v2Request.handshake!!.peerCertificates.first())
        assertNotEquals(certV1.leaf, v2Request.handshake!!.peerCertificates.first())

        // Verify baseline, read record, image permission, and cached mail are ALL preserved.
        val servicesAfter = deps.identityServices(savedV2.identity)
        val mail1StatusAfter = servicesAfter.readStateStore.observe(
            mail1Key,
            ReadFacts(
                sentAt = Instant.parse("2026-12-08T11:15:00Z"),
                archivedAt = Instant.parse("2026-12-08T11:16:00Z"),
            ),
        ).first()
        val allowedSendersAfter = servicesAfter.imagePermissionStore.allowed.first()
        val cachedMailAfter = deps.storageRuntime.getOrOpen(savedV2.identity).cacheManager
            .readExistingCache(stamp2) { db -> db.mailDao().findById("mail-0001") }

        assertSameIdentityRotationInvariants(
            before = savedV1,
            after = savedV2,
            stampBefore = stamp1,
            stampAfter = stamp2,
            preservedReadStatus = mail1StatusAfter,
            preservedAllowedSenders = allowedSendersAfter,
            cachedMailStillPresent = cachedMailAfter != null,
        )

        // Also test token-only rotation keeping existing client certificate (keepCertificate = true).
        server.clearRequests()
        server.enqueueScenario(ArchiveScenario.default().copy(expectedApiKey = tokenV3))
        val tokenOnlyDraft = deps.connectionRepository.createDraftFromSaved(
            token = tokenV3,
            keepCertificate = true,
        )
        val verifiedV3 = deps.connectionRepository.test(tokenOnlyDraft.handle.id)
        val savedV3 = deps.connectionRepository.commit(verifiedV3, confirmIdentityChange = false)
        val stamp3 = requireNotNull(deps.currentSession.value)

        assertEquals(savedV1.baseline, savedV3.baseline)
        assertTrue(stamp3.epoch > stamp2.epoch)
        server.clearRequests()
        assertEquals(2, deps.openArchiverApi.sources(stamp3).size)
        val v3Request = server.requests().single()
        assertEquals(tokenV3, v3Request.getHeader("X-API-Key"))
        assertEquals(certV2.leaf, v3Request.handshake!!.peerCertificates.first())
    }

    @Test
    fun redProofTlsAndRotationAssertionsCatchBrokenImplementations() = runBlocking<Unit> {
        val ca = LocalArchiveServer.defaultCa("red-proof-ca")
        val wrongSanCert = LocalArchiveServer.defaultServerCertificate(
            ca = ca,
            commonName = "wrong-host.example",
            sans = listOf("wrong-host.example"),
        )
        val server = track(LocalArchiveServer(ca = ca, serverCertificate = wrongSanCert)).apply {
            start(requireClientCertificate = false)
        }

        // RED-proof 1: A broken client that disables TrustManager and HostnameVerifier connects despite
        // SAN mismatch -> our assertTlsConnectionRejected assertion MUST catch it (throw AssertionError).
        val brokenTlsDeps = track(
            IntegrationAppDependencies(
                trustedCa = ca,
                customClientFactory = { _, token, _, _ ->
                    val trustAll = object : X509TrustManager {
                        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
                        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
                    }
                    val sslContext = SSLContext.getInstance("TLS").apply {
                        init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
                    }
                    OkHttpClient.Builder()
                        .dns(IntegrationClientFactory.loopbackOnlyDns)
                        .sslSocketFactory(sslContext.socketFactory, trustAll)
                        .hostnameVerifier(HostnameVerifier { _, _ -> true })
                        .addInterceptor { chain ->
                            val req = chain.request().newBuilder()
                                .header("X-API-Key", token())
                                .build()
                            chain.proceed(req)
                        }
                        .build()
                },
                tag = "red-broken-tls",
            ),
        )
        val brokenDraft = brokenTlsDeps.connectionRepository.createDraft(
            server.rawAddress("/oa"),
            ArchiveScenario.FIXTURE_TOKEN,
        )
        assertThrows(AssertionError::class.java) {
            runBlocking {
                assertTlsConnectionRejected(
                    server = server,
                    expectedFailure = AppFailure.ServerTls,
                    tokenSecret = ArchiveScenario.FIXTURE_TOKEN,
                ) {
                    brokenTlsDeps.connectionRepository.test(brokenDraft.handle.id)
                }
            }
        }

        // RED-proof 2: A broken client sending Authorization: Bearer instead of X-API-Key MUST fail
        // our assertApiKeyOnlyNoBearer assertion.
        val bearerServer = track(
            LocalArchiveServer(
                initialScenario = ArchiveScenario.default().copy(expectedApiKey = null),
            ),
        ).apply { start(requireClientCertificate = false) }
        val brokenBearerClient = IntegrationClientFactory.createWithTestCa(
            base = bearerServer.apiBaseUrl(),
            token = { ArchiveScenario.FIXTURE_TOKEN },
            tls = null,
            trustedCa = bearerServer.ca,
        ).newBuilder()
            .addNetworkInterceptor { chain ->
                val broken = chain.request().newBuilder()
                    .removeHeader("X-API-Key")
                    .header("Authorization", "Bearer ${ArchiveScenario.FIXTURE_TOKEN}")
                    .build()
                chain.proceed(broken)
            }
            .build()
        try {
            brokenBearerClient.newCall(
                Request.Builder().url(bearerServer.apiBaseUrl("/oa/api/v1/users/profile")).get().build(),
            ).execute().close()
            assertThrows(AssertionError::class.java) {
                assertApiKeyOnlyNoBearer(bearerServer.requests(), ArchiveScenario.FIXTURE_TOKEN)
            }
        } finally {
            brokenBearerClient.dispatcher.cancelAll()
            brokenBearerClient.connectionPool.evictAll()
            brokenBearerClient.dispatcher.executorService.shutdownNow()
        }

        // RED-proof 3: A broken rotation that resets baseline or fails to increment epoch MUST fail
        // our assertSameIdentityRotationInvariants assertion.
        val id = IdentityKey("https://archive.example/oa/api/v1/", ArchiveScenario.FIXTURE_USER_ID)
        val before = SavedConnection(id, ArchiveScenario.FIXTURE_PROFILE_DATE, false, "conn_credential_1", null)
        val brokenResetBaseline = before.copy(baseline = Instant.parse("2026-12-09T12:00:00Z"))
        assertThrows(AssertionError::class.java) {
            assertSameIdentityRotationInvariants(
                before = before,
                after = brokenResetBaseline,
                stampBefore = SessionStamp(id, 1L),
                stampAfter = SessionStamp(id, 2L),
                preservedReadStatus = ReadStatus.READ,
                preservedAllowedSenders = setOf("alice@example.test"),
                cachedMailStillPresent = true,
            )
        }
        assertThrows(AssertionError::class.java) {
            assertSameIdentityRotationInvariants(
                before = before,
                after = before,
                stampBefore = SessionStamp(id, 2L),
                stampAfter = SessionStamp(id, 2L), // broken: epoch did not advance
                preservedReadStatus = ReadStatus.READ,
                preservedAllowedSenders = setOf("alice@example.test"),
                cachedMailStillPresent = true,
            )
        }
    }

    private suspend fun assertTlsConnectionRejected(
        server: LocalArchiveServer,
        expectedFailure: AppFailure,
        tokenSecret: String,
        action: suspend () -> Any?,
    ) {
        val beforeCount = server.requests().size
        val error = expectAppFailure(action)
        assertEquals(expectedFailure, error.failure)
        assertSanitizedFailure(error, tokenSecret)
        assertEquals(
            "Rejected TLS handshake must not deliver HTTP requests to server",
            beforeCount,
            server.requests().size,
        )
    }

    private fun assertApiKeyOnlyNoBearer(
        requests: List<RecordedRequest>,
        expectedToken: String,
    ) {
        assertTrue("Expected at least one recorded request", requests.isNotEmpty())
        for (req in requests) {
            assertEquals("GET", req.method)
            assertEquals(listOf(expectedToken), req.headers.values("X-API-Key"))
            assertNull("Must never send Authorization header", req.getHeader("Authorization"))
            assertNull("Must never send Cookie header", req.getHeader("Cookie"))
        }
    }

    private fun assertSameIdentityRotationInvariants(
        before: SavedConnection,
        after: SavedConnection,
        stampBefore: SessionStamp,
        stampAfter: SessionStamp,
        preservedReadStatus: ReadStatus,
        preservedAllowedSenders: Set<String>,
        cachedMailStillPresent: Boolean,
    ) {
        assertEquals("Identity must remain unchanged on rotation", before.identity, after.identity)
        assertEquals("Baseline must never reset on same-identity rotation", before.baseline, after.baseline)
        assertEquals(before.deviceClockFallback, after.deviceClockFallback)
        assertTrue("Session epoch must strictly advance on rotation", stampAfter.epoch > stampBefore.epoch)
        assertEquals("User read state must survive rotation", ReadStatus.READ, preservedReadStatus)
        assertTrue("Image permissions must survive rotation", "alice@example.test" in preservedAllowedSenders)
        assertTrue("Cached mail must survive same-identity rotation", cachedMailStillPresent)
    }

    private fun assertSanitizedFailure(error: Throwable, secret: String) {
        assertNull(error.cause)
        assertTrue(error.suppressed.isEmpty())
        assertFalse("Exception must not leak token", error.stackTraceToString().contains(secret))
    }

    private suspend fun expectAppFailure(block: suspend () -> Any?): AppFailureException {
        try {
            block()
        } catch (error: AppFailureException) {
            return error
        }
        fail("Expected AppFailureException")
        throw AssertionError("Unreachable")
    }

    private suspend fun expectPkcs12Failure(block: suspend () -> Any?): Pkcs12ImportException {
        try {
            block()
        } catch (error: Pkcs12ImportException) {
            return error
        }
        fail("Expected Pkcs12ImportException")
        throw AssertionError("Unreachable")
    }
}
