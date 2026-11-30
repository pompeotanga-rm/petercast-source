package dev.petercast.receiver.util

import java.net.Inet4Address
import java.net.NetworkInterface

object NetUtils {
    /** IPv4 LAN locali (wlan0 / eth0), escluso loopback. */
    fun localIpv4(): List<String> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isVirtual }
            .flatMap { nif -> nif.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${nif.name}:${it.hostAddress}" } }
    } catch (_: Exception) {
        emptyList()
    }

    fun primaryIpv4(): String? = localIpv4()
        .sortedBy { if (it.startsWith("wlan")) 0 else if (it.startsWith("eth")) 1 else 2 }
        .firstOrNull()?.substringAfter(':')
}
