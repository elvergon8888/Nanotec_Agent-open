package com.nanotec.core.security

import okhttp3.Dns
import okhttp3.OkHttpClient
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.UnknownHostException

/** DNS que entrega a OkHttp únicamente direcciones ya comprobadas. Cada lookup vuelve a validarse. */
class PinnedPublicDns(
    private val delegate: Dns = Dns.SYSTEM
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = delegate.lookup(hostname)
        if (resolved.isEmpty()) throw UnknownHostException("Sin direcciones públicas")
        if (resolved.any { isForbidden(it) }) {
            throw SecurityException("Destino privado, local o no enrutable bloqueado")
        }
        return resolved
    }

    private fun isForbidden(address: InetAddress): Boolean {
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
            address.isSiteLocalAddress || address.isMulticastAddress
        ) return true

        return when (address) {
            is Inet4Address -> {
                val bytes = address.address
                val b0 = bytes[0].toInt() and 0xff
                val b1 = bytes[1].toInt() and 0xff
                b0 == 0 || b0 == 10 || b0 == 127 ||
                    (b0 == 100 && b1 in 64..127) ||
                    (b0 == 169 && b1 == 254) ||
                    (b0 == 172 && b1 in 16..31) ||
                    (b0 == 192 && b1 == 168) || b0 >= 224
            }
            is Inet6Address -> {
                val first = address.address[0].toInt() and 0xff
                (first and 0xfe) == 0xfc // fc00::/7, IPv6 unique-local
            }
            else -> true
        }
    }
}

object SecureNetworkDefaults {
    /** No ejecuta redirects automáticos: cada salto debe pasar por una nueva autorización. */
    fun publicClient(base: OkHttpClient = OkHttpClient()): OkHttpClient =
        base.newBuilder()
            .dns(PinnedPublicDns())
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
}
