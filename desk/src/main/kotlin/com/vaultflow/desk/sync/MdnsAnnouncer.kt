package com.vaultflow.desk.sync

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface

/**
 * Send-only mDNS announcer for `_vaultflow._tcp` (ARCHITECTURE §9, owner decision 2026-12-26: 6-digit
 * pairing finds the Desk without a QR). Runs ONLY while the "Pair a phone" window is open, from the one
 * LAN interface the listener is bound to (never the wildcard), and never reads the network: it multicasts
 * an unsolicited response (PTR + SRV + TXT + A, RFC 6762 §8.3) every [periodMs] and a goodbye (TTL 0) on
 * [close]. Instance name = "<nodeId> <desk name>" so the phone can list several Desks by name. The
 * phone's identity check never trusts this: pairing is authenticated by the 6 digits, sync by pinned keys.
 */
internal class MdnsAnnouncer private constructor(
    private val socket: MulticastSocket,
    private val packet: ByteArray,
    private val goodbye: ByteArray,
    private val periodMs: Long,
) : AutoCloseable {
    @Volatile private var running = true
    private val thread = Thread({
        var n = 0
        while (running) {
            sendQuietly(packet)
            val wait = if (n++ < 3) 1_000L else periodMs
            try {
                Thread.sleep(wait)
            } catch (_: InterruptedException) {
                break
            }
        }
    }, "vf-mdns-announce").apply {
        isDaemon = true
        start()
    }

    private fun sendQuietly(bytes: ByteArray) {
        runCatching { socket.send(DatagramPacket(bytes, bytes.size, GROUP, PORT)) }
    }

    override fun close() {
        if (!running) return
        running = false
        thread.interrupt()
        sendQuietly(goodbye)
        runCatching { socket.close() }
    }

    companion object {
        private val GROUP: InetAddress = InetAddress.getByAddress(byteArrayOf(224.toByte(), 0, 0, 251.toByte()))
        private const val PORT = 5353
        const val SERVICE = "_vaultflow._tcp.local"
        private const val TTL_S = 120

        /** Null when the address is not a local IPv4 interface or 5353 cannot be shared (the phone then shows an address field). */
        fun start(lanAddress: String, port: Int, nodeId: String, deskName: String, periodMs: Long = 3_000L): MdnsAnnouncer? = runCatching {
            val addr = InetAddress.getByName(lanAddress) as? Inet4Address ?: return null
            if (addr.isAnyLocalAddress || addr.isLoopbackAddress) return null
            val nic = NetworkInterface.getByInetAddress(addr) ?: return null
            // Explicit LAN address (never the wildcard); this constructor sets SO_REUSEADDR before binding so the
            // OS mDNS responder keeps sharing 5353. RFC 6762 §6: responses come from port 5353.
            val socket = MulticastSocket(InetSocketAddress(addr, PORT)).apply {
                networkInterface = nic
                timeToLive = 255
            }
            val instance = instanceName(nodeId, deskName)
            val host = "vf-" + nodeId.replace('_', '-') + ".local"
            MdnsAnnouncer(socket, response(instance, host, addr.address, port, nodeId, TTL_S), response(instance, host, addr.address, port, nodeId, 0), periodMs)
        }.getOrNull()

        /** "<nodeId> <name>" within the 63-byte DNS label limit. */
        fun instanceName(nodeId: String, deskName: String): String {
            val clean = deskName.filter { it.isLetterOrDigit() || it == '-' || it == ' ' }.trim().ifEmpty { "Desk" }
            val full = "$nodeId $clean"
            var out = full
            while (out.encodeToByteArray().size > 63) out = out.dropLast(1)
            return out
        }

        /** One mDNS response packet (id 0, QR|AA, 4 answers). Pure; unit-tested. */
        fun response(instance: String, host: String, ipv4: ByteArray, port: Int, nodeId: String, ttl: Int): ByteArray {
            val out = ByteArrayOutputStream()
            fun u16(v: Int) {
                out.write((v ushr 8) and 0xff)
                out.write(v and 0xff)
            }
            fun u32(v: Int) {
                u16(v ushr 16)
                u16(v and 0xffff)
            }
            fun name(labels: List<String>): ByteArray {
                val b = ByteArrayOutputStream()
                for (l in labels) {
                    val bytes = l.encodeToByteArray()
                    require(bytes.size in 1..63) { "bad DNS label" }
                    b.write(bytes.size)
                    b.write(bytes)
                }
                b.write(0)
                return b.toByteArray()
            }
            val service = name(SERVICE.split('.'))
            val inst = name(listOf(instance) + SERVICE.split('.'))
            val target = name(host.split('.'))
            fun record(owner: ByteArray, type: Int, cacheFlush: Boolean, rdata: ByteArray) {
                out.write(owner)
                u16(type)
                u16(if (cacheFlush) 0x8001 else 0x0001)
                u32(ttl)
                u16(rdata.size)
                out.write(rdata)
            }
            u16(0) // id
            u16(0x8400) // response, authoritative
            u16(0) // questions
            u16(4) // answers
            u16(0)
            u16(0)
            record(service, 12, false, inst) // PTR
            val srv = ByteArrayOutputStream().apply {
                write(0); write(0); write(0); write(0) // priority, weight
                write((port ushr 8) and 0xff); write(port and 0xff)
                write(target)
            }.toByteArray()
            record(inst, 33, true, srv) // SRV
            val txt = "node=$nodeId".encodeToByteArray()
            record(inst, 16, true, byteArrayOf(txt.size.toByte()) + txt) // TXT
            record(target, 1, true, ipv4) // A
            return out.toByteArray()
        }
    }
}
