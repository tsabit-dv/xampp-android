package com.codeclou.xampp

import android.content.Context
import android.os.Build
import android.system.Os
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.zip.GZIPInputStream

/**
 * Unpacks assets/rootfs-<abi>.bin (gzip tar) (a tarball whose top entry is `usr/`) into
 * [Paths.FILES]. Uses its own small tar reader so the app has no extra dependencies;
 * it understands ustar, GNU long names (L/K) and PAX path records (x).
 */
class RootfsInstaller(private val context: Context) {

    private val markerFile = File(Paths.FILES, ".rootfs-version")

    fun assetName(): String? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it == "arm64-v8a" } ?: return null
        return "rootfs-$abi.bin"
    }

    private fun currentVersion(): String {
        @Suppress("DEPRECATION")
        val code = context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        return "${assetName()}:$code"
    }

    fun isInstalled(): Boolean =
        markerFile.isFile && markerFile.readText() == currentVersion() &&
            File(Paths.PREFIX, "bin/httpd").exists()

    /** Blocking. [onProgress] gets 0..100 (or -1 when the size is unknown). */
    @Throws(IOException::class)
    fun install(onProgress: (Int) -> Unit) {
        val asset = assetName()
            ?: throw IOException("Unsupported CPU: this build only contains arm64-v8a binaries")
        val files = File(Paths.FILES)
        if (files.canonicalPath != File("/data/data/${Paths.PACKAGE}/files").canonicalPath) {
            throw IOException("App data dir is ${files.canonicalPath}; the bundled binaries expect ${Paths.FILES} (secondary user profile?)")
        }

        markerFile.delete()
        deleteTree(File(Paths.PREFIX))

        val total = try {
            context.assets.openFd(asset).use { it.length }
        } catch (e: IOException) {
            -1L
        }

        var lastPct = -2
        val counting = CountingInputStream(context.assets.open(asset)) { read ->
            val pct = if (total > 0) (read * 100 / total).toInt().coerceAtMost(99) else -1
            if (pct != lastPct) {
                lastPct = pct
                onProgress(pct)
            }
        }
        GZIPInputStream(counting, 1 shl 16).use { TarExtractor(AndroidFsOps).extract(it, files) }

        markerFile.writeText(currentVersion())
        onProgress(100)
    }

    private class CountingInputStream(
        inp: InputStream,
        private val onRead: (Long) -> Unit,
    ) : FilterInputStream(inp) {
        private var count = 0L
        override fun read(): Int = super.read().also { if (it >= 0) bump(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            super.read(b, off, len).also { if (it > 0) bump(it.toLong()) }

        private fun bump(n: Long) {
            count += n
            onRead(count)
        }
    }

    companion object {
        /** Recursive delete that never follows symlinks. */
        fun deleteTree(root: File) {
            val p = root.toPath()
            if (!Files.exists(p, LinkOption.NOFOLLOW_LINKS)) return
            Files.walk(p).use { s ->
                s.sorted(Comparator.reverseOrder()).forEach { path ->
                    try {
                        Files.deleteIfExists(path)
                    } catch (e: IOException) {
                        // directories made read-only by the archive: relax and retry
                        path.toFile().setWritable(true, false)
                        Files.deleteIfExists(path)
                    }
                }
            }
        }
    }
}

private object AndroidFsOps : FsOps {
    override fun chmod(path: String, mode: Int) = Os.chmod(path, mode)
    override fun symlink(target: String, path: String) = Os.symlink(target, path)
    override fun link(existing: String, path: String) = Os.link(existing, path)
}
