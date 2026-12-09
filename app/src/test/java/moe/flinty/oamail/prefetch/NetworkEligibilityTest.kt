package moe.flinty.oamail.prefetch

import moe.flinty.oamail.state.PrefetchPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkEligibilityTest {

    @Test
    fun unmeteredDoesNotMeanWifi() {
        val policy = PrefetchPolicy()
        assertFalse(eligibleNetwork(policy, NetworkSnapshot(connected = true, validated = true, wifi = false, metered = false)))
        assertFalse(eligibleNetwork(policy, NetworkSnapshot(connected = true, validated = true, wifi = true, metered = true)))
        assertTrue(eligibleNetwork(policy, NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)))
        assertTrue(
            eligibleNetwork(
                policy.copy(wifiOnly = false),
                NetworkSnapshot(connected = true, validated = true, wifi = false, metered = true),
            ),
        )
    }

    @Test
    fun disabledDisconnectedOrUnvalidatedNetworksAreIneligible() {
        val unmeteredWifi = NetworkSnapshot(connected = true, validated = true, wifi = true, metered = false)
        assertFalse(eligibleNetwork(PrefetchPolicy(enabled = false), unmeteredWifi))
        assertFalse(eligibleNetwork(PrefetchPolicy(wifiOnly = false), NetworkSnapshot(connected = false, validated = true, wifi = true, metered = false)))
        assertFalse(eligibleNetwork(PrefetchPolicy(wifiOnly = false), NetworkSnapshot(connected = true, validated = false, wifi = true, metered = false)))
    }

    @Test
    fun vpnWithoutConfirmedUnderlyingWifiIsNeverTreatedAsWifi() {
        val wifiOnlyPolicy = PrefetchPolicy(wifiOnly = true)
        val allowCellularPolicy = PrefetchPolicy(wifiOnly = false)

        // VPN reporting NOT_METERED without confirmed underlying Wi-Fi transport -> conservatively wifi = false.
        val opaqueVpn = snapshotFromRawNetwork(
            RawNetworkInfo(
                hasInternet = true,
                isValidated = true,
                hasWifiTransport = false,
                hasVpnTransport = true,
                hasOtherNonWifiTransport = false,
                isNotMeteredCapability = true,
                isActiveNetworkMetered = false,
            ),
        )
        assertTrue(opaqueVpn.connected)
        assertTrue(opaqueVpn.validated)
        assertFalse(opaqueVpn.wifi)
        assertFalse(eligibleNetwork(wifiOnlyPolicy, opaqueVpn))
        assertTrue(eligibleNetwork(allowCellularPolicy, opaqueVpn))

        // VPN with ambiguous Wi-Fi + cellular transports -> conservatively wifi = false.
        val mixedVpn = snapshotFromRawNetwork(
            RawNetworkInfo(
                hasInternet = true,
                isValidated = true,
                hasWifiTransport = true,
                hasVpnTransport = true,
                hasOtherNonWifiTransport = true,
                isNotMeteredCapability = true,
                isActiveNetworkMetered = false,
            ),
        )
        assertFalse(mixedVpn.wifi)
        assertFalse(eligibleNetwork(wifiOnlyPolicy, mixedVpn))

        // VPN over metered Wi-Fi -> metered = true -> ineligible for wifiOnly.
        val meteredWifiVpn = snapshotFromRawNetwork(
            RawNetworkInfo(
                hasInternet = true,
                isValidated = true,
                hasWifiTransport = true,
                hasVpnTransport = true,
                hasOtherNonWifiTransport = false,
                isNotMeteredCapability = true,
                isActiveNetworkMetered = true,
            ),
        )
        assertTrue(meteredWifiVpn.metered)
        assertFalse(eligibleNetwork(wifiOnlyPolicy, meteredWifiVpn))

        // Unmetered ethernet (no Wi-Fi) -> wifi = false, metered = false -> ineligible for wifiOnly.
        val ethernet = snapshotFromRawNetwork(
            RawNetworkInfo(
                hasInternet = true,
                isValidated = true,
                hasWifiTransport = false,
                hasVpnTransport = false,
                hasOtherNonWifiTransport = true,
                isNotMeteredCapability = true,
                isActiveNetworkMetered = false,
            ),
        )
        assertEquals(NetworkSnapshot(connected = true, validated = true, wifi = false, metered = false), ethernet)
        assertFalse(eligibleNetwork(wifiOnlyPolicy, ethernet))
        assertTrue(eligibleNetwork(allowCellularPolicy, ethernet))

        // Metered Wi-Fi hotspot (either missing NOT_METERED or ConnectivityManager.isActiveNetworkMetered == true).
        val meteredWifi = snapshotFromRawNetwork(
            RawNetworkInfo(
                hasInternet = true,
                isValidated = true,
                hasWifiTransport = true,
                hasVpnTransport = false,
                hasOtherNonWifiTransport = false,
                isNotMeteredCapability = true,
                isActiveNetworkMetered = true,
            ),
        )
        assertTrue(meteredWifi.wifi)
        assertTrue(meteredWifi.metered)
        assertFalse(eligibleNetwork(wifiOnlyPolicy, meteredWifi))

        // Null or no-internet network -> disconnected.
        assertEquals(
            NetworkSnapshot(connected = false, validated = false, wifi = false, metered = true),
            snapshotFromRawNetwork(null),
        )
    }
}
