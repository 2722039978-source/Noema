package dev.noema.linux

import java.net.Inet6Address
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class QemuGuestDnsTest {
    private val scopedIpv6 = Inet6Address.getByAddress(null, InetAddress.getByName("fe80::1").address, 7)

    @Test fun ipv6EntriesDoNotUseTheIpv4ResolverBudget() {
        val ipv4 = (1..9).map { InetAddress.getByName("192.0.2.$it") }
        val addresses = List(8) { scopedIpv6 } + InetAddress.getByName("0.0.0.0") + ipv4.first() + ipv4
        assertEquals((1..8).joinToString("") { "nameserver 192.0.2.$it\n" }, guestDnsAddresses(addresses).joinToString("") { "nameserver "+it.hostAddress+"\n" })
    }

    @Test fun routableIpv6UpstreamsWorkWithoutIpv4() {
        val dns = InetAddress.getByName("2001:db8::53")
        assertEquals(listOf(dns), guestDnsAddresses(listOf(scopedIpv6, dns, dns)))
    }

    @Test fun linkLocalOnlyNetworkReportsUnavailableDns() {
        val exception = assertThrows(LinuxTransportException::class.java) { guestDnsAddresses(listOf(scopedIpv6)) }
        assertEquals(LinuxTransportFailure.NoIpv4Dns, exception.failure)
    }
}
