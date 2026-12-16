package com.agentphonebooth.sms

import java.io.ByteArrayOutputStream
import java.util.Base64

/** OMA MMS M-Send.req, WSP multipart/mixed. No remote references or SMIL. */
internal object MmsPdu {
    private const val MAX_FILE = 256 * 1024

    private class Wsp : ByteArrayOutputStream() {
        fun octets(vararg values: Int) = values.forEach { write(it) }
        fun text(value: String) { write(value.toByteArray()); write(0) }
        fun uintvar(value: Int) {
            if (value >= 128) uintvarPrefix(value ushr 7)
            write(value and 127)
        }
        private fun uintvarPrefix(value: Int) {
            if (value >= 128) uintvarPrefix(value ushr 7)
            write(128 or (value and 127))
        }
        fun value(block: Wsp.() -> Unit) {
            val bytes = Wsp().apply(block).toByteArray()
            if (bytes.size < 31) write(bytes.size) else { write(31); uintvar(bytes.size) }
            write(bytes)
        }
        fun part(name: String, mime: String, data: ByteArray, attachment: Boolean) {
            val headers = Wsp().apply {
                value {
                    if (mime == "text/plain") octets(0x83, 0x81, 0xea) // UTF-8 (106)
                    else text(mime)
                    write(0x85); text(name) // Name
                }
                write(0x8e); text(name) // Content-Location
                if (attachment) {
                    write(0xae) // Content-Disposition
                    value { octets(0x81, 0x86); text(name) }
                }
            }.toByteArray()
            uintvar(headers.size); uintvar(data.size)
            write(headers); write(data)
        }
    }

    fun encode(id: String, to: String, intro: String, file: Map<*, *>): ByteArray {
        require(id.matches(Regex("[0-9a-f]{32}")) && to.matches(Regex("\\+?[0-9]{3,15}")))
        require(intro.isNotBlank() && intro.codePointCount(0, intro.length) <= 70 && '\u0000' !in intro)
        require(file.keys == setOf("name", "mime", "base64"))
        val name = file["name"] as String
        require(name.matches(Regex("[A-Za-z0-9_ -]{1,96}\\.(pdf|txt)")))
        val mime = file["mime"] as String
        val encoded = file["base64"] as String
        require(encoded.length <= 4 * ((MAX_FILE + 2) / 3))
        val content = Base64.getDecoder().decode(encoded)
        require(content.size in 1..MAX_FILE)
        if (name.endsWith(".pdf")) {
            val pdf = content.toString(Charsets.ISO_8859_1)
            require(mime == "application/pdf" && pdf.startsWith("%PDF-") && pdf.trimEnd().endsWith("%%EOF"))
        } else {
            val txt = content.decodeToString(throwOnInvalidSequence = true)
            require(mime == "text/plain" && txt.isNotBlank() && '\u0000' !in txt && !txt.startsWith("%PDF-"))
        }
        return Wsp().apply {
            octets(0x8c, 0x80, 0x98); text(id) // type and transaction ID
            octets(0x8d, 0x92, 0x89, 1, 0x81) // MMS 1.2, insert sender
            write(0x97); text("$to/TYPE=PLMN")
            octets(0x86, 0x81, 0x90, 0x81) // no delivery/read reports
            octets(0x84, 0xa3, 2) // application/vnd.wap.multipart.mixed
            part(if (name.equals("intro.txt", true)) "message.txt" else "intro.txt", "text/plain", intro.toByteArray(), false)
            part(name, mime, content, true)
        }.toByteArray()
    }
}
