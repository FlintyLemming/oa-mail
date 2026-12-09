package moe.flinty.oamail.reader

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicAddressPolicyTest {

    @Test
    fun localAndMappedAddressesAreNeverPublic() {
        listOf(
            "127.0.0.1", "127.255.255.254",
            "0.0.0.0", "0.1.2.3",
            "10.0.0.1", "10.255.255.255",
            "172.16.0.1", "172.31.255.255",
            "192.168.1.1", "192.168.0.0",
            "169.254.169.254", "169.254.0.1",
            "100.64.0.1", "100.127.255.254",
            "192.0.0.1", "192.0.2.1", "192.88.99.1",
            "198.18.0.1", "198.19.255.254",
            "198.51.100.1", "203.0.113.1",
            "224.0.0.1", "239.255.255.255",
            "240.0.0.1", "255.255.255.255",
            "::1", "::",
            "fc00::1", "fd12:3456:789a::1",
            "fe80::1", "febf::1",
            "fec0::1",
            "ff02::1", "ff0e::1",
            "::ffff:127.0.0.1",
            "::ffff:10.0.0.1",
            "::ffff:192.168.1.1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::8.8.8.8",
            "64:ff9b:1::1",
            "100::1",
            "2001::1",
            "2001:2::1",
            "2001:db8::1",
            "2001:10::1",
            "2001:20::1",
            "2002:0808:0808::1",
            "3fff::1",
        ).forEach { ip ->
            assertFalse("Expected $ip to be rejected", PublicAddressPolicy.isPublic(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun ipv4MappedIpv6AndScopedIpv6AreRejected() {
        // Explicit 16-byte IPv4-mapped IPv6 for a public IPv4 (::ffff:8.8.8.8) must still be rejected.
        val mappedPublic = ByteArray(16).apply {
            this[10] = 0xFF.toByte()
            this[11] = 0xFF.toByte()
            this[12] = 8
            this[13] = 8
            this[14] = 8
            this[15] = 8
        }
        assertFalse(PublicAddressPolicy.isPublic(Inet6Address.getByAddress(null, mappedPublic, null)))

        // IPv4-translated (::ffff:0:8.8.8.8) must be rejected.
        val translatedPublic = ByteArray(16).apply {
            this[8] = 0xFF.toByte()
            this[9] = 0xFF.toByte()
            this[12] = 8
            this[13] = 8
            this[14] = 8
            this[15] = 8
        }
        assertFalse(PublicAddressPolicy.isPublic(Inet6Address.getByAddress(null, translatedPublic, null)))

        // Global unicast IPv6 WITH a non-zero scopeId must be rejected.
        val globalBytes = InetAddress.getByName("2606:4700:4700::1111").address
        val scopedGlobal = Inet6Address.getByAddress("cdn.example", globalBytes, 1)
        assertFalse(PublicAddressPolicy.isPublic(scopedGlobal))
    }

    @Test
    fun publicIpv4AndGlobalUnicastIpv6AreAccepted() {
        listOf(
            "1.1.1.1",
            "8.8.8.8",
            "93.184.216.34",
            "172.15.255.255",
            "172.32.0.1",
            "100.63.255.255",
            "100.128.0.1",
            "192.167.255.255",
            "2606:4700:4700::1111",
            "2001:4860:4860::8888",
            "2a00:1450:4001:801::200e",
        ).forEach { ip ->
            assertTrue("Expected $ip to be public", PublicAddressPolicy.isPublic(InetAddress.getByName(ip)))
        }
    }

    @Test
    fun defenseInDepthHostnamePolicyRejectsLocalAndInternalNames() {
        listOf(
            "localhost",
            "LOCALHOST.",
            "api.localhost",
            "printer.local",
            "service.internal",
            "body.oamail.invalid",
            "router.home.arpa",
            "fe80::1%eth0",
            "",
            " ",
        ).forEach { host ->
            assertFalse("Expected hostname '$host' to be rejected", PublicAddressPolicy.isAllowedHostname(host))
        }
        assertTrue(PublicAddressPolicy.isAllowedHostname("cdn.example.com"))
        assertTrue(PublicAddressPolicy.isAllowedHostname("images.archive.org"))
        // Explicit Fake-IP and NAT64 IP literals must ALWAYS be rejected before DNS.
        listOf(
            "198.18.0.36",
            "198.19.255.254",
            "[2001:2::24]",
            "[fc00::1]",
            "[64:ff9b::8.8.8.8]",
        ).forEach { literal ->
            assertFalse("Expected literal '$literal' to be rejected", PublicAddressPolicy.isAllowedHostname(literal))
        }
    }

    @Test
    fun dnsResolutionAllowsFakeIpAndPublicNat64WhileBlockingPrivateAndLocalRanges() {
        // Benchmarking Fake-IP ranges (RFC 2544 & RFC 5180) are allowed for DNS resolution under both
        // on-device VPN and transparent LAN gateways, while isPublic() remains false.
        listOf(
            "198.18.0.1",
            "198.18.0.36",
            "198.19.255.254",
            "2001:2::1",
            "2001:2::24",
            "2001:2:0:ffff::1",
            "64:ff9b::8.8.8.8",
            "64:ff9b::93.184.216.34",
        ).forEach { ip ->
            val addr = InetAddress.getByName(ip)
            assertFalse("isPublic($ip) must remain false", PublicAddressPolicy.isPublic(addr))
            assertTrue("DNS resolution should allow $ip (vpnActive=false)", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = false))
            assertTrue("DNS resolution should allow $ip (vpnActive=true)", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = true))
        }

        // Clash/Mihomo IPv6 Fake-IP (fc00::/18) is allowed ONLY when VPN is active.
        listOf("fc00::1", "fc00:0:1::2", "fc00:3fff:ffff::1").forEach { ip ->
            val addr = InetAddress.getByName(ip)
            assertFalse("fc00::/18 ($ip) must be blocked without VPN", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = false))
            assertTrue("fc00::/18 ($ip) should be allowed with VPN", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = true))
        }

        // Private, loopback, link-local, CGNAT, real LAN ULA (fd00::/8), out-of-range fc00,
        // and private/non-public NAT64 must remain blocked even when VPN is active.
        listOf(
            "127.0.0.1",
            "0.0.0.0",
            "10.0.0.1",
            "172.16.0.1",
            "192.168.1.1",
            "169.254.169.254",
            "100.64.0.1",
            "198.51.100.1",
            "224.0.0.1",
            "::1",
            "::",
            "fe80::1",
            "fd00::1",
            "fd58:8680:b319::1",
            "fdfe:dcba:9876::1",
            "fc00:4000::1",
            "fc01::1",
            "2001:db8::1",
            "64:ff9b::127.0.0.1",
            "64:ff9b::10.0.0.1",
            "64:ff9b::192.168.1.1",
            "64:ff9b::169.254.169.254",
            "64:ff9b::100.64.0.1",
            "64:ff9b::198.18.0.1",
            "64:ff9b:1::8.8.8.8",
        ).forEach { ip ->
            val addr = InetAddress.getByName(ip)
            assertFalse("Expected $ip blocked (vpnActive=false)", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = false))
            assertFalse("Expected $ip blocked (vpnActive=true)", PublicAddressPolicy.isAllowedDnsResolution(addr, vpnActive = true))
        }

        // Scoped IPv6 Fake-IP and NAT64 addresses must always be rejected.
        listOf("2001:2::24", "fc00::1", "64:ff9b::8.8.8.8").forEach { ip ->
            val scoped = Inet6Address.getByAddress("cdn.example", InetAddress.getByName(ip).address, 1)
            assertFalse("Scoped $ip must be blocked", PublicAddressPolicy.isAllowedDnsResolution(scoped, vpnActive = true))
        }
    }
}
