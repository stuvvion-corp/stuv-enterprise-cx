package org.stuvvion.cx.support

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

/** Servidor DNS mínimo: contesta los registros TXT de [texts] y dice que lo demás no existe. */
object FakeDns {
    val texts = ConcurrentHashMap<String, String>()
    private val socket = DatagramSocket(0, InetAddress.getLoopbackAddress())
    val address = "127.0.0.1:${socket.localPort}"

    init {
        thread(isDaemon = true, name = "fake-dns") {
            val buffer = ByteArray(1500)
            while (true) {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                val reply = answer(buffer.copyOf(packet.length))
                socket.send(DatagramPacket(reply, reply.size, packet.socketAddress))
            }
        }
    }

    private fun answer(query: ByteArray): ByteArray {
        val labels = mutableListOf<String>()
        var at = 12
        while (query[at] != 0.toByte()) { labels += String(query, at + 1, query[at].toInt()); at += query[at] + 1 }
        val question = query.copyOfRange(12, at + 5)
        val text = texts[labels.joinToString(".").lowercase()]
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            write(query, 0, 2)
            writeShort(if (text == null) 0x8583 else 0x8580)
            writeShort(1); writeShort(if (text == null) 0 else 1); writeShort(0); writeShort(0)
            write(question)
            if (text != null) { writeShort(0xC00C); writeShort(16); writeShort(1); writeInt(60); writeShort(text.length + 1); writeByte(text.length); writeBytes(text) }
        }
        return out.toByteArray()
    }
}
