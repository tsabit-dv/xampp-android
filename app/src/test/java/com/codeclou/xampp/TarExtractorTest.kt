package com.codeclou.xampp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.PosixFilePermission
import java.util.zip.GZIPInputStream

/**
 * Extracts the real arm64 rootfs on the JVM and checks every entry against a manifest dumped by
 * Python's tarfile (work/rootfs-manifest.tsv). Skipped when the artifacts are not present.
 */
class TarExtractorTest {

    private val nioFs = object : FsOps {
        override fun chmod(path: String, mode: Int) {
            val perms = mutableSetOf<PosixFilePermission>()
            val all = PosixFilePermission.values() // OWNER_READ .. OTHERS_EXECUTE, in bit order 8..0
            for (i in all.indices) if (mode and (1 shl (8 - i)) != 0) perms += all[i]
            Files.setPosixFilePermissions(File(path).toPath(), perms)
        }
        override fun symlink(target: String, path: String) {
            Files.createSymbolicLink(File(path).toPath(), File(target).toPath())
        }
        override fun link(existing: String, path: String) {
            Files.createLink(File(path).toPath(), File(existing).toPath())
        }
    }

    @Test
    fun extractsRealRootfsExactly() {
        val tarball = File("../work/rootfs-arm64-v8a.tar.gz")
        val manifest = File("../work/rootfs-manifest.tsv")
        assumeTrue(tarball.isFile && manifest.isFile)

        val dest = Files.createTempDirectory("rootfs-test").toFile()
        try {
            GZIPInputStream(tarball.inputStream().buffered()).use { TarExtractor(nioFs).extract(it, dest) }

            var checked = 0
            manifest.forEachLine { line ->
                val (type, mode, size, name, link) = line.split("\t").let { it + List(5 - it.size) { "" } }
                val p = File(dest, name).toPath()
                when (type) {
                    "d" -> assertTrue("dir missing: $name", Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS))
                    "l" -> {
                        assertTrue("symlink missing: $name", Files.isSymbolicLink(p))
                        assertEquals("symlink target: $name", link, Files.readSymbolicLink(p).toString())
                    }
                    else -> {
                        assertTrue("file missing: $name", Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                        assertEquals("size: $name", size.toLong(), Files.size(p))
                        val exec = mode.toInt(8) and 0b001_001_001 != 0
                        assertEquals("exec bit: $name", exec, Files.isExecutable(p))
                    }
                }
                checked++
            }
            assertTrue("manifest was empty", checked > 7000)
            assertTrue(File(dest, "usr/bin/httpd").isFile)
            assertTrue(File(dest, "usr/bin/sh").exists())
        } finally {
            RootfsInstaller.deleteTree(dest)
        }
    }

    private operator fun <T> List<T>.component4() = this[3]
    private operator fun <T> List<T>.component5() = this[4]
}
