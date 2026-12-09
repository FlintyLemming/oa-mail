package moe.flinty.oamail.reader

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.Locale

/**
 * Strict SSRF / private-network address policy for anonymous external image loading.
 *
 * Rejects all non-public IPv4 and IPv6 ranges (RFC 1918, CGNAT, loopback, link-local,
 * documentation, benchmarking, multicast, reserved, ULA, NAT64, Teredo, 6to4, IPv4-mapped/
 * translated IPv6, and any scoped IPv6 address).
 */
object PublicAddressPolicy {
    fun isPublic(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        return when (address) {
            is Inet4Address -> isPublicIpv4(address.address)
            is Inet6Address -> isPublicIpv6(address)
            else -> false
        }
    }

    /**
     * Validates an [InetAddress] returned by system DNS resolution for a non-IP external hostname.
     *
     * Unlike [isPublic] (which also gates explicit IP literals in URLs), this permits:
     * - Standard public unicast addresses ([isPublic]).
     * - RFC 2544 (`198.18.0.0/15`) and RFC 5180 (`2001:2::/48`) benchmarking ranges widely used as
     *   synthetic Fake-IP pools by on-device TUN VPNs and transparent LAN gateways.
     * - Clash/Mihomo IPv6 Fake-IP (`fc00::/18`, unassigned `L=0` ULA) strictly while [vpnActive] is
     *   true (real locally-assigned `fd00::/8` ULA LANs remain unconditionally blocked).
     * - RFC 6052 Well-Known NAT64 (`64:ff9b::/96`) strictly when the embedded IPv4 destination is
     *   public ([isPublicIpv4]).
     *
     * Explicit IP literals in URLs MUST still pass [isAllowedHostname] -> [isPublic] before DNS.
     */
    fun isAllowedDnsResolution(address: InetAddress, vpnActive: Boolean = false): Boolean {
        if (isPublic(address)) return true
        if (address.isAnyLocalAddress ||
            address.isLoopbackAddress ||
            address.isLinkLocalAddress ||
            address.isSiteLocalAddress ||
            address.isMulticastAddress
        ) {
            return false
        }
        return when (address) {
            is Inet4Address -> isBenchmarkingFakeIpv4(address.address)
            is Inet6Address -> isAllowedSpecialDnsIpv6(address, vpnActive)
            else -> false
        }
    }

    /**
     * Defense-in-depth hostname filter that blocks local/internal names before DNS resolution.
     * Never replaces [isPublic] IP verification on resolved addresses.
     */
    fun isAllowedHostname(rawHost: String): Boolean {
        val trimmed = rawHost.trim().trimEnd('.')
        if (trimmed.isEmpty() || trimmed.length > MAX_HOSTNAME_LENGTH) return false
        for (ch in trimmed) {
            if (ch.code <= 0x20 || ch.code == 0x7F || ch == '%') return false
        }
        val lower = trimmed.lowercase(Locale.ROOT)
        if (lower == "localhost") return false
        for (suffix in FORBIDDEN_HOST_SUFFIXES) {
            if (lower.endsWith(suffix)) return false
        }
        // If the host is an explicit IPv4 or IPv6 literal, validate its IP directly without DNS.
        val unbracketed = if (lower.startsWith('[') && lower.endsWith(']') && lower.length > 2) {
            lower.substring(1, lower.length - 1)
        } else {
            lower
        }
        if (isExplicitIpLiteral(unbracketed)) {
            val parsed = runCatching { InetAddress.getByName(unbracketed) }.getOrNull() ?: return false
            // Java maps IPv4-mapped IPv6 literals (::ffff:a.b.c.d) to Inet4Address; reject them unconditionally.
            if (':' in unbracketed && parsed !is Inet6Address) return false
            return isPublic(parsed)
        }
        return true
    }

    internal fun isPublicIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF

        // 0.0.0.0/8 ("this network" / unspecified)
        if (b0 == 0) return false
        // 10.0.0.0/8 (RFC 1918 private)
        if (b0 == 10) return false
        // 100.64.0.0/10 (RFC 6598 CGNAT)
        if (b0 == 100 && (b1 and 0xC0) == 64) return false
        // 127.0.0.0/8 (loopback)
        if (b0 == 127) return false
        // 169.254.0.0/16 (link-local / cloud metadata)
        if (b0 == 169 && b1 == 254) return false
        // 172.16.0.0/12 (RFC 1918 private)
        if (b0 == 172 && (b1 and 0xF0) == 16) return false
        // 192.0.0.0/24 (IETF Protocol Assignments)
        if (b0 == 192 && b1 == 0 && b2 == 0) return false
        // 192.0.2.0/24 (TEST-NET-1 documentation)
        if (b0 == 192 && b1 == 0 && b2 == 2) return false
        // 192.88.99.0/24 (6to4 Relay Anycast)
        if (b0 == 192 && b1 == 88 && b2 == 99) return false
        // 192.168.0.0/16 (RFC 1918 private)
        if (b0 == 192 && b1 == 168) return false
        // 198.18.0.0/15 (Benchmarking)
        if (b0 == 198 && (b1 and 0xFE) == 18) return false
        // 198.51.100.0/24 (TEST-NET-2 documentation)
        if (b0 == 198 && b1 == 51 && b2 == 100) return false
        // 203.0.113.0/24 (TEST-NET-3 documentation)
        if (b0 == 203 && b1 == 0 && b2 == 113) return false
        // 224.0.0.0/4 (Multicast) and 240.0.0.0/4 (Reserved / Broadcast)
        if ((b0 and 0xE0) == 224) return false

        return true
    }

    internal fun isPublicIpv6(address: Inet6Address): Boolean {
        if (address.scopeId != 0 || address.scopedInterface != null) return false
        if (address.isIPv4CompatibleAddress) return false

        val bytes = address.address
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF

        // ::/96 (includes ::/128, ::1/128, deprecated IPv4-compatible)
        if (allZero(bytes, 0, 12)) return false
        // ::ffff:0:0/96 (IPv4-mapped IPv6)
        if (allZero(bytes, 0, 10) && (bytes[10].toInt() and 0xFF) == 0xFF && (bytes[11].toInt() and 0xFF) == 0xFF) {
            return false
        }
        // ::ffff:0:0:0/96 (SIIT IPv4-translated)
        if (allZero(bytes, 0, 8) &&
            (bytes[8].toInt() and 0xFF) == 0xFF &&
            (bytes[9].toInt() and 0xFF) == 0xFF &&
            bytes[10].toInt() == 0 &&
            bytes[11].toInt() == 0
        ) {
            return false
        }
        // 64:ff9b::/96 (NAT64 Well-Known Prefix)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && allZero(bytes, 4, 12)) {
            return false
        }
        // 64:ff9b:1::/48 (NAT64 Local-Use Prefix)
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && b4 == 0x00 && b5 == 0x01) {
            return false
        }
        // 100::/64 (Discard-Only)
        if (b0 == 0x01 && b1 == 0x00 && allZero(bytes, 2, 8)) return false
        // fc00::/7 (Unique Local Addresses)
        if ((b0 and 0xFE) == 0xFC) return false
        // fe80::/10 (Link-Local) and fec0::/10 (Deprecated Site-Local)
        if (b0 == 0xFE && (b1 and 0xC0) == 0x80) return false
        if (b0 == 0xFE && (b1 and 0xC0) == 0xC0) return false
        // ff00::/8 (Multicast)
        if (b0 == 0xFF) return false

        // Only 2000::/3 is IANA-allocated Global Unicast IPv6; reject all other unallocated space.
        if ((b0 and 0xE0) != 0x20) return false

        // Reserved special-purpose prefixes inside 2000::/3:
        // 2001::/32 (Teredo)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) return false
        // 2001:2::/48 (Benchmarking)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) return false
        // 2001:db8::/32 (Documentation)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) return false
        // 2001:10::/28 (ORCHID) and 2001:20::/28 (ORCHIDv2)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && ((b3 and 0xF0) == 0x10 || (b3 and 0xF0) == 0x20)) {
            return false
        }
        // 2002::/16 (6to4 tunneling)
        if (b0 == 0x20 && b1 == 0x02) return false
        // 3fff::/20 (RFC 9637 Documentation)
        if (b0 == 0x3F && b1 == 0xFF && (b2 and 0xF0) == 0x00) return false

        return true
    }

    private fun isBenchmarkingFakeIpv4(bytes: ByteArray): Boolean {
        if (bytes.size != 4) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        // 198.18.0.0/15 (RFC 2544 Benchmarking / universal Fake-IPv4 pool)
        return b0 == 198 && (b1 and 0xFE) == 18
    }

    private fun isAllowedSpecialDnsIpv6(address: Inet6Address, vpnActive: Boolean): Boolean {
        if (address.scopeId != 0 || address.scopedInterface != null) return false
        if (address.isIPv4CompatibleAddress) return false

        val bytes = address.address
        if (bytes.size != 16) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val b4 = bytes[4].toInt() and 0xFF
        val b5 = bytes[5].toInt() and 0xFF

        // 2001:2::/48 (RFC 5180 IPv6 Benchmarking / sing-box & Mdbox Fake-IPv6 pool)
        if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02 && b4 == 0x00 && b5 == 0x00) {
            return true
        }
        // fc00::/18 (unassigned L=0 ULA range used as Fake-IPv6 by Clash/Mihomo when VPN is active;
        // real local ULA networks use fd00::/8 and remain unconditionally blocked).
        if (vpnActive && b0 == 0xFC && b1 == 0x00 && (b2 and 0xC0) == 0x00) {
            return true
        }
        // 64:ff9b::/96 (RFC 6052 Well-Known NAT64): allow ONLY when the embedded IPv4 is public.
        if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B && allZero(bytes, 4, 12)) {
            return isPublicIpv4(bytes.copyOfRange(12, 16))
        }
        return false
    }

    private fun allZero(bytes: ByteArray, start: Int, endExclusive: Int): Boolean {
        for (i in start until endExclusive) {
            if (bytes[i].toInt() != 0) return false
        }
        return true
    }

    private fun isExplicitIpLiteral(host: String): Boolean {
        if (':' in host) return true
        return IPV4_LITERAL_REGEX.matches(host)
    }

    private const val MAX_HOSTNAME_LENGTH = 253
    private val IPV4_LITERAL_REGEX = Regex("^[0-9]{1,3}(?:\\.[0-9]{1,3}){3}$")
    private val FORBIDDEN_HOST_SUFFIXES = listOf(
        ".localhost",
        ".local",
        ".internal",
        ".invalid",
        ".home.arpa",
        ".localdomain",
    )
}
