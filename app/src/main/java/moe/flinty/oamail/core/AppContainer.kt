package moe.flinty.oamail.core

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import moe.flinty.oamail.connection.ConnectionCoordinator
import moe.flinty.oamail.connection.ConnectionRepository
import moe.flinty.oamail.connection.ConnectionVerifier
import moe.flinty.oamail.connection.CredentialVault
import moe.flinty.oamail.connection.DefaultConnectionRepository
import moe.flinty.oamail.connection.IdentityLifecycle
import moe.flinty.oamail.connection.SessionNetwork
import moe.flinty.oamail.connection.SessionRuntime
import moe.flinty.oamail.connection.VaultRecords

class AppContainer(context: Context) {
    val applicationContext: Context = context.applicationContext
    val applicationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val sessionRuntime = SessionRuntime()
    private val credentialVault = CredentialVault(applicationContext)
    private val records = VaultRecords(credentialVault)
    private val connectionCoordinator = ConnectionCoordinator(applicationScope)
    val sessionNetwork = SessionNetwork(sessionRuntime, records, applicationScope)
    private val identityLifecycle = IdentityLifecycle(listOf(sessionNetwork))
    val connectionRepository: ConnectionRepository = DefaultConnectionRepository(
        records, sessionRuntime, identityLifecycle, sessionNetwork, connectionCoordinator, ConnectionVerifier()::verify,
    )
}
