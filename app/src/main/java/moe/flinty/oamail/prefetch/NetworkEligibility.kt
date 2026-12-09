package moe.flinty.oamail.prefetch

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.StatFs
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import moe.flinty.oamail.cache.MIB
import moe.flinty.oamail.state.PrefetchPolicy

data class NetworkSnapshot(
    val connected: Boolean,
    val validated: Boolean,
    val wifi: Boolean,
    val metered: Boolean,
)

fun eligibleNetwork(policy: PrefetchPolicy, network: NetworkSnapshot): Boolean =
    policy.enabled && network.connected && network.validated &&
        (!policy.wifiOnly || (network.wifi && !network.metered))

internal data class RawNetworkInfo(
    val hasInternet: Boolean,
    val isValidated: Boolean,
    val hasWifiTransport: Boolean,
    val hasVpnTransport: Boolean,
    val hasOtherNonWifiTransport: Boolean,
    val isNotMeteredCapability: Boolean,
    val isActiveNetworkMetered: Boolean,
)

internal fun snapshotFromRawNetwork(info: RawNetworkInfo?): NetworkSnapshot {
    if (info == null || !info.hasInternet) {
        return NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true)
    }
    val metered = !info.isNotMeteredCapability || info.isActiveNetworkMetered
    // Under TRANSPORT_VPN, never treat VPN's own unmetered flag or ambiguous transports as Wi-Fi.
    val confirmedWifi = info.hasWifiTransport && !info.hasOtherNonWifiTransport &&
        (!info.hasVpnTransport || !metered)
    return NetworkSnapshot(
        connected = true,
        validated = info.isValidated,
        wifi = confirmedWifi,
        metered = if (info.hasVpnTransport && !confirmedWifi) true else metered,
    )
}

interface NetworkEligibilityProvider {
    fun currentSnapshot(): NetworkSnapshot
    fun observe(): Flow<NetworkSnapshot>
}

class AndroidNetworkEligibilityProvider(
    context: Context,
) : NetworkEligibilityProvider {
    private val appContext = context.applicationContext
    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    override fun currentSnapshot(): NetworkSnapshot {
        val cm = connectivityManager ?: return DISCONNECTED
        return try {
            val active = cm.activeNetwork
            val caps = active?.let { cm.getNetworkCapabilities(it) }
            snapshotFromRawNetwork(extractRawInfo(cm, active, caps))
        } catch (_: SecurityException) {
            DISCONNECTED
        } catch (_: RuntimeException) {
            DISCONNECTED
        }
    }

    override fun observe(): Flow<NetworkSnapshot> = callbackFlow {
        val cm = connectivityManager
        if (cm == null) {
            trySend(DISCONNECTED)
            close()
            return@callbackFlow
        }
        trySend(currentSnapshot())
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                trySend(currentSnapshot())
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val active = runCatching { cm.activeNetwork }.getOrNull()
                if (active != null && active == network) {
                    val snapshot = runCatching {
                        snapshotFromRawNetwork(extractRawInfo(cm, network, networkCapabilities))
                    }.getOrElse { currentSnapshot() }
                    trySend(snapshot)
                } else {
                    trySend(currentSnapshot())
                }
            }

            override fun onLost(network: Network) {
                trySend(currentSnapshot())
            }

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) {
                trySend(currentSnapshot())
            }
        }
        val registered = try {
            cm.registerDefaultNetworkCallback(callback)
            true
        } catch (_: SecurityException) {
            trySend(DISCONNECTED)
            false
        } catch (_: RuntimeException) {
            trySend(DISCONNECTED)
            false
        }
        awaitClose {
            if (registered) {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        }
    }.distinctUntilChanged()

    private fun extractRawInfo(
        cm: ConnectivityManager,
        network: Network?,
        capabilities: NetworkCapabilities?,
    ): RawNetworkInfo? {
        if (network == null || capabilities == null) return null
        val hasVpn = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        val hasWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        val hasUsb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_USB)
        val hasOtherNonWifi = capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ||
            hasUsb
        return RawNetworkInfo(
            hasInternet = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            isValidated = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            hasWifiTransport = hasWifi,
            hasVpnTransport = hasVpn,
            hasOtherNonWifiTransport = hasOtherNonWifi,
            isNotMeteredCapability = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            isActiveNetworkMetered = cm.isActiveNetworkMetered,
        )
    }

    override fun toString(): String = "AndroidNetworkEligibilityProvider(redacted)"

    private companion object {
        val DISCONNECTED = NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true)
    }
}

data class DeviceConditions(
    val batteryNotLow: Boolean,
    val storageNotLow: Boolean,
)

interface DeviceConditionsProvider {
    fun currentConditions(): DeviceConditions
}

class AndroidDeviceConditionsProvider(
    context: Context,
) : DeviceConditionsProvider {
    private val appContext = context.applicationContext

    override fun currentConditions(): DeviceConditions = DeviceConditions(
        batteryNotLow = isBatteryNotLow(),
        storageNotLow = isStorageNotLow(),
    )

    private fun isBatteryNotLow(): Boolean {
        val batteryStatus = try {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: RuntimeException) {
            return true
        } ?: return true

        val plugged = batteryStatus.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        if (plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        ) {
            return true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            if (batteryStatus.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false)) {
                return false
            }
        }
        val level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level >= 0 && scale > 0) {
            return (level.toLong() * 100L) / scale.toLong() > LOW_BATTERY_PERCENT_THRESHOLD
        }
        return true
    }

    private fun isStorageNotLow(): Boolean {
        val targetDir = appContext.noBackupFilesDir ?: appContext.filesDir ?: return false
        return try {
            val stats = StatFs(targetDir.absolutePath)
            val totalBytes = stats.totalBytes
            val availableBytes = stats.availableBytes
            if (totalBytes <= 0L) return availableBytes > 0L
            val lowThreshold = minOf(
                MAX_LOW_STORAGE_THRESHOLD_BYTES,
                maxOf(MIN_LOW_STORAGE_THRESHOLD_BYTES, totalBytes / 10L),
            )
            if (totalBytes <= MIN_LOW_STORAGE_THRESHOLD_BYTES) {
                availableBytes > 0L
            } else {
                availableBytes >= lowThreshold
            }
        } catch (_: RuntimeException) {
            false
        }
    }

    override fun toString(): String = "AndroidDeviceConditionsProvider(redacted)"

    private companion object {
        const val LOW_BATTERY_PERCENT_THRESHOLD = 15L
        const val MIN_LOW_STORAGE_THRESHOLD_BYTES = 16L * MIB
        const val MAX_LOW_STORAGE_THRESHOLD_BYTES = 500L * MIB
    }
}
