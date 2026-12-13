// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkAddress
import android.net.LinkProperties
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.Network
import android.net.NetworkCapabilities
import android.net.RouteInfo
import android.os.Process
import android.util.Log
import java.io.BufferedInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.concurrent.Executors

class NetworkLink private constructor(private val cm: ConnectivityManager, home: File) :
    ConnectivityManager.NetworkCallback() {
    private val file = File(home, "network-v4")
    private val dnsFile = File(home, "dns-v4")
    private var active: Network? = null
    @Volatile
    private var activeDns: List<InetAddress> = emptyList()

    private fun refreshNow() {
        val net = cm.activeNetwork
        active = net
        write(net?.let { cm.getLinkProperties(it) })
    }

    override fun onAvailable(network: Network) {
        synchronized(NetworkLink::class.java) {
            if (current != this) return
            active = network
            try {
                write(cm.getLinkProperties(network))
            } catch (_: RuntimeException) {
            }
        }
    }

    override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
        synchronized(NetworkLink::class.java) {
            if (current != this) return
            if (active == null || active == network) {
                active = network
                try {
                    write(cm.getLinkProperties(network))
                } catch (_: RuntimeException) {
                }
            }
        }
    }

    override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
        synchronized(NetworkLink::class.java) {
            if (current != this) return
            active = network
            write(properties)
        }
    }

    override fun onLost(network: Network) {
        synchronized(NetworkLink::class.java) {
            if (current != this || network != active) return
            val fallback = cm.activeNetwork
            if (fallback != null && fallback != network) {
                active = fallback
                write(cm.getLinkProperties(fallback))
            } else {
                active = null
                write(null)
            }
        }
    }

    private fun write(properties: LinkProperties?) {
        val tmp = File(file.parentFile, "network-v4.tmp")
        try {
            DataOutputStream(FileOutputStream(tmp)).use { out ->
                if (properties != null) {
                    var gateway = ByteArray(4)
                    var hasDefault = false
                    var hasGateway = false
                    for (r in collectRoutes(properties)) {
                        if (r.isDefaultRoute) {
                            hasDefault = true
                            val gw = r.gateway
                            if (r.destination.address is Inet4Address && gw is Inet4Address) {
                                gateway = gw.address
                                hasGateway = true
                                break
                            }
                        }
                    }
                    var count = 0
                    for (a in collectLinkAddresses(properties)) {
                        val addr = a.address
                        if (addr !is Inet4Address) continue
                        out.write(addr.address)
                        val prefix = a.prefixLength
                        out.writeInt(if (prefix == 0) 0 else -1 shl (32 - prefix))
                        out.write(gateway)
                        out.writeInt(if (hasDefault) 1 else 0)
                        count++
                    }
                    if (count == 0 && (hasDefault || hasGateway)) {
                        try {
                            val ifaces = NetworkInterface.getNetworkInterfaces()
                            while (ifaces != null && ifaces.hasMoreElements()) {
                                val ni = ifaces.nextElement()
                                if (!ni.isUp || ni.isLoopback) continue
                                for (ia in ni.interfaceAddresses) {
                                    val addr = ia.address
                                    if (addr !is Inet4Address) continue
                                    out.write(addr.address)
                                    val prefix = ia.networkPrefixLength.toInt()
                                    out.writeInt(if (prefix <= 0) 0 else -1 shl (32 - prefix))
                                    out.write(gateway)
                                    out.writeInt(1)
                                }
                            }
                        } catch (_: IOException) {
                        }
                    }
                }
            }
            if (!tmp.renameTo(file)) throw IOException("Cannot publish IPv4 routes")
        } catch (e: IOException) {
            tmp.delete()
            file.delete()
            Log.w(TAG, "Cannot update network-v4", e)
        }

        val dns = properties?.dnsServers ?: emptyList()
        activeDns = ArrayList(dns)
        writeDns(dns)
    }

    private fun writeDns(servers: List<InetAddress>) {
        val tmp = File(dnsFile.parentFile, "dns-v4.tmp")
        if (servers.isEmpty()) {
            tmp.delete()
            dnsFile.delete()
            return
        }
        try {
            FileOutputStream(tmp).use { out ->
                val sb = StringBuilder()
                for (a in servers) {
                    val host = a.hostAddress
                    if (!host.isNullOrEmpty()) sb.append("nameserver ").append(host).append('\n')
                }
                if (sb.isEmpty()) {
                    tmp.delete()
                    dnsFile.delete()
                    return
                }
                out.write(sb.toString().toByteArray(StandardCharsets.UTF_8))
            }
            if (!tmp.renameTo(dnsFile)) throw IOException("Cannot publish dns-v4")
        } catch (e: IOException) {
            tmp.delete()
            Log.w(TAG, "Cannot update dns-v4", e)
        }
    }

    private class DnsBridge {
        private val pool = Executors.newCachedThreadPool()
        private val random = SecureRandom()
        private var server: LocalServerSocket? = null

        fun start() {
            val name = "dev.idroid.panel.dns.${Process.myUid()}"
            val srv = try {
                LocalServerSocket(name)
            } catch (e: IOException) {
                Log.w(TAG, "Cannot start DNS bridge on $name", e)
                return
            }
            server = srv
            val t = Thread({
                while (!Thread.currentThread().isInterrupted) {
                    try {
                        val client = srv.accept()
                        pool.execute { handle(client) }
                    } catch (_: IOException) {
                        break
                    }
                }
            }, "dns-bridge")
            t.isDaemon = true
            t.start()
        }

        private fun handle(client: LocalSocket) {
            try {
                client.use { s ->
                    s.soTimeout = 4000
                    val input = BufferedInputStream(s.inputStream)
                    val buf = ByteArray(260)
                    var n = 0
                    while (n < buf.size) {
                        val b = input.read()
                        if (b < 0 || b == '\n'.code || b == 0) break
                        buf[n++] = b.toByte()
                    }
                    var host = String(buf, 0, n, StandardCharsets.UTF_8).trim()
                    while (host.endsWith(".")) host = host.dropLast(1)
                    val v4 = resolveV4(host)
                    val out = DataOutputStream(s.outputStream)
                    val count = minOf(v4.size, MAX_RESULTS)
                    out.writeInt(count)
                    for (i in 0 until count) out.write(v4[i])
                    out.flush()
                }
            } catch (_: IOException) {
            }
        }

        private fun resolveV4(host: String): List<ByteArray> {
            val out = mutableListOf<ByteArray>()
            if (host.isEmpty() || host.length > 253) return out
            val net = activeNetwork()
            if (net != null) {
                try {
                    collectV4(net.getAllByName(host), out)
                } catch (_: UnknownHostException) {
                }
            }
            if (out.isEmpty()) {
                try {
                    collectV4(InetAddress.getAllByName(host), out)
                } catch (_: UnknownHostException) {
                }
            }
            if (out.isEmpty()) queryUdpDns(host, net, out)
            return out
        }

        private fun collectV4(addrs: Array<InetAddress>?, out: MutableList<ByteArray>) {
            if (addrs == null) return
            for (a in addrs) {
                if (a is Inet4Address) {
                    out.add(a.address)
                    if (out.size >= MAX_RESULTS) break
                }
            }
        }

        private fun queryUdpDns(host: String, net: Network?, out: MutableList<ByteArray>) {
            val query = buildDnsQuery(host) ?: return
            val servers = ArrayList(activeDnsServers())
            try {
                servers.add(InetAddress.getByName("1.1.1.1"))
                servers.add(InetAddress.getByName("8.8.8.8"))
            } catch (_: UnknownHostException) {
            }
            for (dns in servers) {
                if (dns !is Inet4Address) continue
                try {
                    DatagramSocket().use { ds ->
                        ds.soTimeout = 2000
                        if (net != null) {
                            try {
                                net.bindSocket(ds)
                            } catch (_: IOException) {
                            }
                        }
                        ds.send(DatagramPacket(query, query.size, dns, 53))
                        val resp = ByteArray(512)
                        val packet = DatagramPacket(resp, resp.size)
                        ds.receive(packet)
                        parseDnsAnswers(query, resp, packet.length, out)
                        if (out.isNotEmpty()) return
                    }
                } catch (_: IOException) {
                }
            }
        }

        private fun buildDnsQuery(host: String): ByteArray? {
            val labels = host.split("\\.".toRegex())
            val pkt = ByteArray(512)
            val txid = random.nextInt() and 0xffff
            pkt[0] = (txid ushr 8).toByte()
            pkt[1] = (txid and 0xff).toByte()
            pkt[2] = 0x01
            pkt[5] = 0x01
            var off = 12
            for (label in labels) {
                if (label.isEmpty()) continue
                val bytes = label.toByteArray(StandardCharsets.UTF_8)
                if (bytes.size > 63 || off + 1 + bytes.size + 5 > pkt.size) return null
                pkt[off++] = bytes.size.toByte()
                System.arraycopy(bytes, 0, pkt, off, bytes.size)
                off += bytes.size
            }
            pkt[off++] = 0
            pkt[off++] = 0
            pkt[off++] = 1
            pkt[off++] = 0
            pkt[off++] = 1
            return pkt.copyOf(off)
        }

        private fun parseDnsAnswers(query: ByteArray, resp: ByteArray, len: Int, out: MutableList<ByteArray>) {
            if (len < query.size) return
            if (resp[0] != query[0] || resp[1] != query[1]) return
            if ((resp[2].toInt() and 0x80) == 0 || (resp[3].toInt() and 0x0f) != 0) return
            val an = ((resp[6].toInt() and 0xff) shl 8) or (resp[7].toInt() and 0xff)
            var off = query.size
            var i = 0
            while (i < an && off < len && out.size < MAX_RESULTS) {
                off = skipName(resp, len, off)
                if (off + 10 > len) break
                val rtype = ((resp[off].toInt() and 0xff) shl 8) or (resp[off + 1].toInt() and 0xff)
                val rclass = ((resp[off + 2].toInt() and 0xff) shl 8) or (resp[off + 3].toInt() and 0xff)
                val rdlen = ((resp[off + 8].toInt() and 0xff) shl 8) or (resp[off + 9].toInt() and 0xff)
                off += 10
                if (off + rdlen > len) break
                if (rtype == 1 && rclass == 1 && rdlen == 4) {
                    out.add(resp.copyOfRange(off, off + 4))
                }
                off += rdlen
                i++
            }
        }

        private fun skipName(buf: ByteArray, len: Int, startOff: Int): Int {
            var off = startOff
            var hops = 0
            while (hops < 64 && off < len) {
                val b = buf[off].toInt() and 0xff
                if (b == 0) return off + 1
                if ((b and 0xc0) == 0xc0) return if (off + 2 <= len) off + 2 else len
                off += 1 + b
                hops++
            }
            return len
        }

        companion object {
            private const val MAX_RESULTS = 16
        }
    }

    companion object {
        private const val TAG = "iDroidNet"
        private var current: NetworkLink? = null
        private var dnsBridge: DnsBridge? = null

        @JvmStatic
        @Synchronized
        fun start(context: Context, home: File) {
            if (dnsBridge == null) {
                dnsBridge = DnsBridge().also { it.start() }
            }
            val cm = context.applicationContext.getSystemService(ConnectivityManager::class.java) ?: return
            if (current != null && current!!.file.parentFile == home) {
                current!!.refreshNow()
                return
            }
            try {
                current?.let { cm.unregisterNetworkCallback(it) }
                current = NetworkLink(cm, home).also {
                    it.refreshNow()
                    cm.registerDefaultNetworkCallback(it)
                }
            } catch (e: RuntimeException) {
                current = null
                Log.w(TAG, "Default network unavailable", e)
            }
        }

        @Synchronized
        private fun activeNetwork(): Network? = current?.active

        @Synchronized
        private fun activeDnsServers(): List<InetAddress> = current?.activeDns ?: emptyList()

        @Suppress("UNCHECKED_CAST")
        private fun collectRoutes(properties: LinkProperties): List<RouteInfo> {
            try {
                val v = LinkProperties::class.java.getMethod("getAllRoutes").invoke(properties)
                if (v is List<*>) return v as List<RouteInfo>
            } catch (_: Throwable) {
            }
            return properties.routes
        }

        @Suppress("UNCHECKED_CAST")
        private fun collectLinkAddresses(properties: LinkProperties): List<LinkAddress> {
            try {
                val v = LinkProperties::class.java.getMethod("getAllLinkAddresses").invoke(properties)
                if (v is List<*>) return v as List<LinkAddress>
            } catch (_: Throwable) {
            }
            return properties.linkAddresses
        }
    }
}
