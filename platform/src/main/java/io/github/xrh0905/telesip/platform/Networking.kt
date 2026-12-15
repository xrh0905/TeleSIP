package io.github.xrh0905.telesip.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.util.Base64
import java.io.File
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Do not cache trust across process starts, in case the OS trust store changed. */
class TrustRoots(private val context: Context) {
    val pem: String by lazy {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        val roots = factory.trustManagers.filterIsInstance<X509TrustManager>().flatMap { it.acceptedIssuers.toList() }
        check(roots.isNotEmpty())
        val out = File(context.noBackupFilesDir, "trust.pem")
        out.bufferedWriter(Charsets.US_ASCII).use { writer ->
            for (cert in roots) {
                writer.appendLine("-----BEGIN CERTIFICATE-----")
                val data = Base64.encodeToString(cert.encoded, Base64.NO_WRAP)
                data.chunked(64).forEach { writer.appendLine(it) }
                writer.appendLine("-----END CERTIFICATE-----")
            }
        }
        out.absolutePath
    }
}

// Android can replace a Network without changing its IP, DNS or interface name.
// Keep its opaque handle in memory only, separate from the native link descriptor.
data class NetworkLink(val handle: Long = 0, val description: String = "")

fun watchNetwork(context: Context, handler: Handler, update: (NetworkLink) -> Unit) {
    val manager = checkNotNull(context.getSystemService(ConnectivityManager::class.java))
    fun describe(link: LinkProperties?): String {
        val name = link?.interfaceName ?: return ""
        fun host(address: java.net.InetAddress) = address.hostAddress.orEmpty().substringBefore('%')
        val addresses = link.linkAddresses.map { it.address }.filterNot {
            it.isLinkLocalAddress || it.isLoopbackAddress || it.isAnyLocalAddress
        }
        if (addresses.isEmpty()) return ""
        return name + "|" + addresses.joinToString(",") { host(it) } + "|" +
            link.dnsServers.joinToString(",") { host(it) }
    }
    fun snapshot(network: Network?, properties: LinkProperties?): NetworkLink {
        val description = describe(properties)
        return if (network == null || description.isEmpty()) NetworkLink()
        else NetworkLink(network.networkHandle, description)
    }
    var current: Network? = manager.activeNetwork
    update(snapshot(current, manager.getLinkProperties(current)))
    manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { current = network }
        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) {
            if (network == current) update(snapshot(network, linkProperties))
        }
        override fun onLost(network: Network) {
            if (network == current) { current = null; update(NetworkLink()) }
        }
    }, handler)
}
