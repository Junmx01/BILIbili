package io.github.sodarx.biliplay.core

import java.io.ByteArrayOutputStream

/** Builds a small ID3v2.3 tag (title, artist, source key, optional JPEG cover) to put in front of an MP3. */
object Id3Tag {
    private fun frame(id: String, body: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(id.toByteArray(Charsets.ISO_8859_1))
        val n = body.size
        out.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
        out.write(byteArrayOf(0, 0))
        out.write(body)
        return out.toByteArray()
    }

    private fun text(value: String): ByteArray {
        // Encoding 1 = UTF-16 with BOM, so Chinese titles survive in every player.
        val out = ByteArrayOutputStream()
        out.write(1)
        out.write(byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        out.write(value.toByteArray(Charsets.UTF_16LE))
        return out.toByteArray()
    }

    fun build(title: String, artist: String, key: String, cover: ByteArray? = null): ByteArray {
        val frames = ByteArrayOutputStream()
        if (title.isNotBlank()) frames.write(frame("TIT2", text(title)))
        if (artist.isNotBlank()) frames.write(frame("TPE1", text(artist)))
        if (key.isNotBlank())
            frames.write(
                frame("TXXX", byteArrayOf(0) + "bili".toByteArray() + byteArrayOf(0) + key.toByteArray())
            )
        if (cover != null && cover.isNotEmpty()) {
            val body = ByteArrayOutputStream()
            body.write(0)
            body.write("image/jpeg".toByteArray())
            body.write(0)
            body.write(3) // front cover
            body.write(0) // empty description
            body.write(cover)
            frames.write(frame("APIC", body.toByteArray()))
        }
        val size = frames.size()
        val header =
            byteArrayOf(
                'I'.code.toByte(), 'D'.code.toByte(), '3'.code.toByte(), 3, 0, 0,
                ((size ushr 21) and 0x7F).toByte(),
                ((size ushr 14) and 0x7F).toByte(),
                ((size ushr 7) and 0x7F).toByte(),
                (size and 0x7F).toByte(),
            )
        return header + frames.toByteArray()
    }
}
