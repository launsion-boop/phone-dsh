// SPDX-License-Identifier: MIT
// gateway-security.md §5 (PC-20261216-private-lan-egress). Same boundary list
// as Swift PrivateLANEgressGoldenTests.testLiteralClassBoundaries.
package com.phonedsh.gateway

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateNetworkAddressTest {
    @Test
    fun literalClassBoundaries() {
        val yes = listOf("10.0.0.1", "172.16.0.1", "172.31.255.255", "192.168.0.1", "169.254.1.1",
            "100.64.0.1", "100.127.255.255", "fd00::1", "[fd12:3456::1]", "fe80::1",
            "::ffff:192.168.1.2", "::ffff:c0a8:0102")
        val no = listOf("127.0.0.1", "::1", "localhost", "0.0.0.0", "::", "8.8.8.8", "172.32.0.1",
            "172.15.255.255", "100.128.0.1", "192.169.0.1", "010.0.0.1", "10.1", "0x0a.0.0.1",
            "10.0.0.256", "10.0.0.1.example.invalid", "printer.local", "fe80::1%en0",
            "::ffff:127.0.0.1", "ff02::1", "fec0::1", "1:2:3:4:5:6:7:8:9", "fd00:::1")
        for (h in yes) assertTrue(h, PrivateNetworkAddress.isPrivateLanLiteral(h))
        for (h in no) assertFalse(h, PrivateNetworkAddress.isPrivateLanLiteral(h))
    }

    @Test
    fun emptyAllowListStillAdmitsPrivateLanButNotLoopback() {
        val policy = AllowListEgressPolicy(emptyList())
        assertTrue(policy.permits(GatewayUrls.parse("http://172.19.5.164:8767/mcp")!!))
        assertFalse(policy.permits(GatewayUrls.parse("http://127.0.0.1:8767/mcp")!!))
        assertFalse(policy.permits(GatewayUrls.parse("https://8.8.8.8/")!!))
    }
}
