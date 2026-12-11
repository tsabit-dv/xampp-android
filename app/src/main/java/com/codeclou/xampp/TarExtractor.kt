package com.codeclou.xampp

import java.io.File
import java.io.IOException
import java.io.InputStream

/** File operations the extractor needs beyond java.io; swapped for NIO in JVM unit tests. */
interface FsOps {
    fun chmod(path: String, mode: Int)
    fun symlink(target: String, path: String)
    fun link(existing: String, path: String)
}

/** Minimal tar reader: ustar, GNU long names (L/K) and PAX path records (x). */
class TarExtractor(private val fs: FsOps) {

    fun extract(inp: InputStream, dest: File) {
        val header = ByteArray(512)
        var longName: String? = null
        var longLink: String? = null
        var pax: Map<String, String> = emptyMap()
        val destRoot = dest.canonicalPath

        while (true) {
            if (!readFully(inp, header, 512)) return
            if (header.all { it == 0.toByte() }) return

            val size = parseOctal(header, 124, 12)
            val type = header[156].toInt().toChar()
            val mode = parseOctal(header, 100, 8).toInt() and 0xFFF
            var name = cString(header, 0, 100)
            val magic = String(header, 257, 6, Charsets.ISO_8859_1)
            if (magic == "ustar\u0000") {
                val prefix = cString(header, 345, 155)
                if (prefix.isNotEmpty()) name = "$prefix/$name"
            }
            var link = cString(header, 157, 100)

            when (type) {
                'L' -> { longName = readString(inp, size); continue }
                'K' -> { longLink = readString(inp, size); continue }
                'x' -> { pax = parsePax(readBytes(inp, size)); continue }
                'g' -> { skip(inp, padded(size)); continue }
            }

            pax["path"]?.let { name = it }
            pax["linkpath"]?.let { link = it }
            longName?.let { name = it }
            longLink?.let { link = it }
            longName = null; longLink = null; pax = emptyMap()

            name = name.removePrefix("./").trimEnd('/')
            if (name.isEmpty()) { skip(inp, padded(size)); continue }
            if (name.split('/').any { it == ".." }) throw IOException("unsafe path in archive: $name")

            val out = File(dest, name)
            if (!out.canonicalFile.path.startsWith(destRoot)) throw IOException("path escapes dest: $name")

            when (type) {
                '5' -> {
                    out.mkdirs()
                    fs.chmod(out.path, mode or 0b111_000_000)
                }
                '2' -> {
                    out.parentFile?.mkdirs()
                    RootfsInstaller.deleteTree(out)
                    fs.symlink(link, out.path)
                }
                '1' -> {
                    out.parentFile?.mkdirs()
                    RootfsInstaller.deleteTree(out)
                    fs.link(File(dest, link.removePrefix("./")).path, out.path)
                }
                '0', '\u0000', '7' -> {
                    out.parentFile?.mkdirs()
                    RootfsInstaller.deleteTree(out)
                    out.outputStream().buffered(1 shl 16).use { copyExactly(inp, it, size) }
                    skip(inp, padded(size) - size)
                    fs.chmod(out.path, mode)
                }
                else -> skip(inp, padded(size)) // devices, fifos: not expected in a rootfs
            }
        }
    }

    // ---- tar helpers -------------------------------------------------------------------

    private fun padded(size: Long) = (size + 511) / 512 * 512

    private fun readFully(inp: InputStream, buf: ByteArray, len: Int): Boolean {
        var off = 0
        while (off < len) {
            val n = inp.read(buf, off, len - off)
            if (n < 0) return if (off == 0) false else throw IOException("truncated tar header")
            off += n
        }
        return true
    }

    private fun skip(inp: InputStream, n: Long) {
        var left = n
        val sink = ByteArray(8192)
        while (left > 0) {
            val r = inp.read(sink, 0, minOf(left, sink.size.toLong()).toInt())
            if (r < 0) throw IOException("truncated tar body")
            left -= r
        }
    }

    private fun copyExactly(inp: InputStream, out: java.io.OutputStream, size: Long) {
        var left = size
        val buf = ByteArray(1 shl 16)
        while (left > 0) {
            val r = inp.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (r < 0) throw IOException("truncated tar body")
            out.write(buf, 0, r)
            left -= r
        }
    }

    private fun readBytes(inp: InputStream, size: Long): ByteArray {
        val data = ByteArray(size.toInt())
        var off = 0
        while (off < data.size) {
            val r = inp.read(data, off, data.size - off)
            if (r < 0) throw IOException("truncated tar record")
            off += r
        }
        skip(inp, padded(size) - size)
        return data
    }

    private fun readString(inp: InputStream, size: Long): String =
        String(readBytes(inp, size), Charsets.UTF_8).trimEnd('\u0000', '\n')

    private fun cString(buf: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && buf[end] != 0.toByte()) end++
        return String(buf, off, end - off, Charsets.UTF_8)
    }

    private fun parseOctal(buf: ByteArray, off: Int, len: Int): Long {
        if (buf[off].toInt() and 0x80 != 0) { // GNU base-256 for very large values
            var v = (buf[off].toInt() and 0x7F).toLong()
            for (i in 1 until len) v = (v shl 8) or (buf[off + i].toLong() and 0xFF)
            return v
        }
        var i = off
        val end = off + len
        while (i < end && (buf[i] == ' '.code.toByte() || buf[i] == 0.toByte())) i++
        var v = 0L
        while (i < end && buf[i] in '0'.code.toByte()..'7'.code.toByte()) {
            v = v * 8 + (buf[i] - '0'.code.toByte())
            i++
        }
        return v
    }

    private fun parsePax(data: ByteArray): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < data.size) {
            var sp = i
            while (sp < data.size && data[sp] != ' '.code.toByte()) sp++
            val len = String(data, i, sp - i, Charsets.US_ASCII).toIntOrNull() ?: break
            val rec = String(data, sp + 1, len - (sp + 1 - i) - 1, Charsets.UTF_8)
            val eq = rec.indexOf('=')
            if (eq > 0) out[rec.substring(0, eq)] = rec.substring(eq + 1)
            i += len
        }
        return out
    }
}
