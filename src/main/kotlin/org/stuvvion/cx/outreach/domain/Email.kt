package org.stuvvion.cx.outreach.domain

import kotlin.math.pow

/** Un correo listo para enviar: el diseño y su versión en texto. */
class Letter(val subject: String, val html: String, val text: String)

private fun String.html() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&#39;")
private fun String.lines(convert: (String) -> String) = convert(this).replace("\n", "<br>")

/**
 * Tablas y estilos en línea: es lo que entienden los programas de correo. Todo lo escrito pasa por [html].
 * [link] da la dirección de cada destino por su número. [unsubscribe] null = no lleva baja (mensajes de servicio).
 */
fun letter(content: Content, values: Map<String, String>, company: String, unsubscribe: String?, link: (Int, String) -> String): Letter {
    var number = 0
    val text = StringBuilder()
    val body = content.blocks.joinToString("") { b ->
        val words = b.text?.let { fill(it, values) }.orEmpty()
        val target = b.target?.let { link(number++, it) }
        when (b.type) {
            BlockType.HEADING -> { text.append(words.uppercase()).append("\n\n"); """<h1 style="margin:0 0 16px;font-size:26px;line-height:1.25;color:#1c2330">${words.html()}</h1>""" }
            BlockType.TEXT -> { text.append(words).append("\n\n"); words.split(Regex("\n\\s*\n")).joinToString("") { p -> """<p style="margin:0 0 16px;font-size:16px;line-height:1.55;color:#1c2330">${p.lines { it.html() }}</p>""" } }
            BlockType.IMAGE -> {
                if (target != null) text.append("${b.alt}: $target\n\n")
                val image = """<img src="${b.url!!.html()}" alt="${b.alt.orEmpty().html()}" width="536" style="display:block;width:100%;height:auto;border:0;margin:0 0 16px">"""
                if (target == null) image else """<a href="${target.html()}">$image</a>"""
            }
            BlockType.BUTTON -> { text.append("$words: $target\n\n"); """<p style="margin:8px 0 24px"><a href="${target!!.html()}" style="display:inline-block;padding:13px 24px;border-radius:6px;background:${content.color};color:${ink(content.color)};font-size:16px;font-weight:600;text-decoration:none">${words.html()}</a></p>""" }
            BlockType.DIVIDER -> { text.append("----\n\n"); """<hr style="border:0;border-top:1px solid #d6dae2;margin:8px 0 24px">""" }
        }
    }
    val footer = "Te escribe $company." + if (unsubscribe == null) "" else " Recibes este correo porque aceptaste recibir información."
    text.append("----\n").append(footer).append(unsubscribe?.let { "\nPara no recibir más: $it" }.orEmpty())
    val subject = fill(content.subject.orEmpty(), values)
    return Letter(subject, page(subject, content.preheader?.let { fill(it, values) }, body, footer, unsubscribe), text.toString())
}

/** Correo de un mensaje sin diseño, como el de una plantilla. */
fun plainLetter(subject: String, text: String, company: String, unsubscribe: String?): Letter {
    val content = Content(subject, blocks = listOf(Block(BlockType.TEXT, text)))
    return letter(content, emptyMap(), company, unsubscribe) { _, url -> url }
}

private fun page(title: String, preheader: String?, body: String, footer: String, unsubscribe: String?) = """<!DOCTYPE html><html lang="es"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>${title.html()}</title></head>
<body style="margin:0;background:#f4f5f7;font-family:-apple-system,Segoe UI,Roboto,Helvetica,Arial,sans-serif">${preheader?.let { """<div style="display:none;max-height:0;overflow:hidden">${it.html()}</div>""" }.orEmpty()}
<table role="presentation" width="100%" cellpadding="0" cellspacing="0"><tr><td align="center" style="padding:24px 12px"><table role="presentation" width="600" cellpadding="0" cellspacing="0" style="width:100%;max-width:600px;background:#ffffff;border-radius:8px"><tr><td style="padding:32px">$body</td></tr></table>
<p style="max-width:536px;margin:16px auto;font-size:13px;line-height:1.5;color:#56606d">${footer.html()}${unsubscribe?.let { """<br><a href="${it.html()}" style="color:#56606d">No quiero recibir más</a>""" }.orEmpty()}</p></td></tr></table></body></html>"""

/** Blanco o negro, lo que mejor se lea sobre [color]. */
private fun ink(color: String): String {
    fun part(at: Int) = (color.substring(at, at + 2).toInt(16) / 255.0).let { if (it <= 0.03928) it / 12.92 else ((it + 0.055) / 1.055).pow(2.4) }
    val light = 0.2126 * part(1) + 0.7152 * part(3) + 0.0722 * part(5)
    return if (1.05 / (light + 0.05) >= (light + 0.05) / 0.05) "#ffffff" else "#000000"
}
