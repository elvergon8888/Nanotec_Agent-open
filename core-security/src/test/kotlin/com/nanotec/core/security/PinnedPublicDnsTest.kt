package com.nanotec.core.security

import okhttp3.Dns
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.net.InetAddress

class PinnedPublicDnsTest {
    private fun dnsFor(address: InetAddress): PinnedPublicDns = PinnedPublicDns(
        object : Dns {
            override fun lookup(hostname: String): List<InetAddress> = listOf(address)
        }
    )

    private fun ipv4(vararg parts: Int): InetAddress =
        InetAddress.getByAddress(ByteArray(4) { parts[it].toByte() })

    @Test
    fun `public address is returned unchanged`() {
        val public = ipv4(93, 184, 216, 34)
        assertEquals(listOf(public), dnsFor(public).lookup("example.test"))
    }

    @Test
    fun `private local metadata and carrier grade addresses are blocked`() {
        val blocked = listOf(
            ipv4(127, 0, 0, 1), ipv4(10, 2, 3, 4), ipv4(172, 16, 0, 1),
            ipv4(192, 168, 1, 4), ipv4(169, 254, 169, 254), ipv4(100, 64, 0, 1)
        )
        blocked.forEach { address ->
            assertThrows(SecurityException::class.java) { dnsFor(address).lookup("blocked.test") }
        }
    }

    @Test
    fun `ipv6 unique local address is blocked`() {
        val bytes = ByteArray(16)
        bytes[0] = 0xfd.toByte()
        val ula = InetAddress.getByAddress(bytes)
        assertThrows(SecurityException::class.java) { dnsFor(ula).lookup("blocked.test") }
    }
}
