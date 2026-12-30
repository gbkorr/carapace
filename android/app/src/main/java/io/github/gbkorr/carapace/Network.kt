package io.github.gbkorr.carapace

import android.content.Context
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

object Network {
    /** The phone's site-local IPv4 addresses (Wi-Fi first as Android lists them). */
    fun lanAddresses(): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .filter { it is Inet4Address && it.isSiteLocalAddress }
    } catch (e: Exception) { emptyList() }

    /** The server's LAN URL, from the first site-local IPv4 address (Wi-Fi), or null. */
    @Suppress("UNUSED_PARAMETER")
    fun url(context: Context, https: Boolean): String? {
        val addr = lanAddresses().firstOrNull() ?: return null
        return "${if (https) "https" else "http"}://${addr.hostAddress}:${ServerService.PORT}/"
    }
}
