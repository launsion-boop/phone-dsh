// SPDX-License-Identifier: MIT
// spec/v1/gateway-security.md §5 "Classes" (PC-20261216-private-lan-egress):
// the one IP-literal class the egress allow-list admits without an entry.
// Mirrors Swift `PrivateNetworkAddress`; the shared judge is
// spec/v1/golden/gateway/egress-008…013.json.
package com.phonedsh.gateway

object PrivateNetworkAddress {
    /**
     * True when [host] is a strict private-LAN IP literal: IPv4 10/8, 172.16/12,
     * 192.168/16, 169.254/16, 100.64/10; IPv6 fc00::/7, fe80::/10; or IPv4-mapped
     * IPv6 whose IPv4 part is one of those. Loopback, unspecified, multicast,
     * public literals and every DNS name are false. Never resolves names.
     */
    fun isPrivateLanLiteral(host: String): Boolean {
        var text = host
        if (text.startsWith("[") && text.endsWith("]")) text = text.substring(1, text.length - 1)
        parseIPv4(text)?.let { return isPrivateIPv4(it) }
        val v6 = parseIPv6(text) ?: return false
        if ((0 until 5).all { v6[it] == 0 } && v6[5] == 0xFFFF) {
            return isPrivateIPv4(intArrayOf(v6[6] shr 8, v6[6] and 0xFF, v6[7] shr 8, v6[7] and 0xFF))
        }
        return (v6[0] and 0xFE00) == 0xFC00 || (v6[0] and 0xFFC0) == 0xFE80
    }

    internal fun isPrivateIPv4(o: IntArray): Boolean = when {
        o[0] == 10 -> true
        o[0] == 172 && o[1] in 16..31 -> true
        o[0] == 192 && o[1] == 168 -> true
        o[0] == 169 && o[1] == 254 -> true
        o[0] == 100 && o[1] in 64..127 -> true
        else -> false
    }

    /** Strict dotted quad: four parts, each `0` or `[1-9][0-9]{0,2}` ≤ 255. */
    internal fun parseIPv4(text: String): IntArray? {
        val parts = text.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for ((i, part) in parts.withIndex()) {
            if (part.length !in 1..3 || !part.all { it in '0'..'9' } || (part.length > 1 && part[0] == '0')) return null
            val value = part.toInt()
            if (value > 255) return null
            out[i] = value
        }
        return out
    }

    /** RFC 4291 text form, at most one `::`, optional trailing dotted quad, no zone id. 8 groups. */
    internal fun parseIPv6(text: String): IntArray? {
        if (':' !in text || '%' in text || text.length > 45) return null
        var tail = IntArray(0)
        var body = text
        val lastColon = text.lastIndexOf(':')
        if ('.' in text.substring(lastColon + 1)) {
            val v4 = parseIPv4(text.substring(lastColon + 1)) ?: return null
            tail = intArrayOf((v4[0] shl 8) or v4[1], (v4[2] shl 8) or v4[3])
            body = text.substring(0, lastColon + 1)
            if (body.endsWith(":") && !body.endsWith("::")) body = body.dropLast(1)
        }
        fun groups(s: String): IntArray? {
            if (s.isEmpty()) return IntArray(0)
            val raw = s.split(':')
            val out = IntArray(raw.size)
            for ((i, g) in raw.withIndex()) {
                if (g.length !in 1..4 || !g.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
                out[i] = g.toInt(16)
            }
            return out
        }
        val halves = body.split("::")
        val need = 8 - tail.size
        if (halves.size == 1) {
            val all = groups(body) ?: return null
            return if (all.size == need) all + tail else null
        }
        if (halves.size != 2) return null
        val head = groups(halves[0]) ?: return null
        val rest = groups(halves[1]) ?: return null
        if (head.size + rest.size >= need) return null
        return head + IntArray(need - head.size - rest.size) + rest + tail
    }
}
