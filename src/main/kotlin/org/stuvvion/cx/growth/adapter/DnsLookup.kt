package org.stuvvion.cx.growth.adapter

import java.util.Hashtable
import javax.naming.Context
import javax.naming.NameNotFoundException
import javax.naming.NamingException
import javax.naming.directory.InitialDirContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import org.stuvvion.cx.growth.application.DnsRecords
import org.stuvvion.cx.growth.application.DnsUnavailableException

/** Pregunta al DNS con lo que trae Java. [server] vacío = el del sistema. */
@Component
class DnsLookup(@Value("\${cx.growth.dns-server:}") private val server: String) : DnsRecords {
    override suspend fun texts(name: String): List<String> = withContext(Dispatchers.IO) {
        val settings = Hashtable<String, String>()
        settings[Context.INITIAL_CONTEXT_FACTORY] = "com.sun.jndi.dns.DnsContextFactory"
        settings[Context.PROVIDER_URL] = if (server.isBlank()) "dns:" else "dns://$server/"
        settings["com.sun.jndi.dns.timeout.initial"] = "2000"
        settings["com.sun.jndi.dns.timeout.retries"] = "2"
        try {
            val context = InitialDirContext(settings)
            try {
                val record = context.getAttributes(name, arrayOf("TXT")).get("TXT") ?: return@withContext emptyList()
                // Un texto con espacios llega entre comillas.
                List(record.size()) { record.get(it).toString().trim('"') }
            } finally { context.close() }
        } catch (e: NameNotFoundException) { emptyList() } catch (e: NamingException) { throw DnsUnavailableException() }
    }
}
