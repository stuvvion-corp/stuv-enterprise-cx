package org.stuvvion.cx.support

import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Lo justo de SMTP para recibir un mensaje sin cifrar. */
object FakeSmtp {
    class Mail(val to: String, val data: String)

    val received = CopyOnWriteArrayList<Mail>()
    private val server = ServerSocket(0)
    val port: Int get() = server.localPort

    init {
        thread(isDaemon = true) {
            while (true) {
                val socket = server.accept()
                thread(isDaemon = true) {
                    socket.use {
                        val input = it.getInputStream().bufferedReader()
                        val output = it.getOutputStream()
                        fun reply(line: String) { output.write("$line\r\n".toByteArray()); output.flush() }
                        var to = ""
                        reply("220 localhost")
                        while (true) {
                            val line = input.readLine() ?: break
                            when {
                                line.startsWith("RCPT TO:") -> { to = line.substringAfter('<').substringBefore('>'); reply("250 ok") }
                                line == "DATA" -> {
                                    reply("354 go")
                                    val data = generateSequence { input.readLine() }.takeWhile { text -> text != "." }.joinToString("\n")
                                    received.add(Mail(to, data))
                                    reply("250 ok")
                                }
                                line == "QUIT" -> { reply("221 bye"); break }
                                else -> reply("250 ok")
                            }
                        }
                    }
                }
            }
        }
    }
}
