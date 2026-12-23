package app.ytprojector.core

import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.SocketException

object LanAddress {
    private val preferred = listOf("wlan", "ap", "swlan", "eth", "en")
    private val ignored = listOf("rmnet", "tun", "ppp", "ccmni", "dummy", "p2p")

    /** The IPv4 address other devices on the home network can reach, if any. */
    fun find(): String? = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { nic -> nic.isUp && !nic.isLoopback && ignored.none { nic.name.startsWith(it) } }
            .sortedBy { nic -> preferred.indexOfFirst { nic.name.startsWith(it) }.let { if (it < 0) preferred.size else it } }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: SocketException) {
        null
    }
}
