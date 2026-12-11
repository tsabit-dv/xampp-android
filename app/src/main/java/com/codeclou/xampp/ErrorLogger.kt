package com.codeclou.xampp

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Builds a self-contained diagnostic report and writes it to the public Download folder so it
 * can be read and shared without adb. Android 10+ goes through MediaStore (no permission
 * needed); Android 8/9 needs WRITE_EXTERNAL_STORAGE, otherwise the report only lands in the
 * app's private logs dir and external files dir.
 */
object ErrorLogger {

    /** Where the last report went, shown in the UI. Empty until something was saved. */
    @Volatile var lastSaved: String = ""

    /** Returns a human-readable location of the saved report. Never throws. */
    fun save(context: Context, reason: String, error: Throwable? = null): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val name = "xampp-log-$stamp.txt"
        val report = try {
            buildReport(context, reason, error)
        } catch (t: Throwable) {
            "Report generation failed: ${t.stackTraceToString()}\n\nReason: $reason\n${error?.stackTraceToString().orEmpty()}"
        }

        val places = mutableListOf<String>()
        try {
            File(Paths.LOGS).mkdirs()
            File(Paths.LOGS, name).writeText(report)
        } catch (_: Throwable) {
        }
        try {
            places += writeToDownloads(context, name, report)
        } catch (t: Throwable) {
            try {
                val dir = context.getExternalFilesDir(null)
                if (dir != null) {
                    File(dir, name).writeText(report)
                    places += "${dir.path}/$name (Download failed: ${t.message})"
                }
            } catch (_: Throwable) {
            }
        }
        val where = places.firstOrNull() ?: "${Paths.LOGS}/$name (private; could not write to Download)"
        lastSaved = where
        return where
    }

    private fun writeToDownloads(context: Context, name: String, text: String): String {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore insert returned null")
            resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                ?: throw IllegalStateException("cannot open $uri")
            return "Download/$name"
        }
        val granted = ContextCompat.checkSelfPermission(
            context, android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) throw SecurityException("storage permission not granted")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        File(dir, name).writeText(text)
        return "${dir.path}/$name"
    }

    // ---- report ----------------------------------------------------------------------

    private fun buildReport(context: Context, reason: String, error: Throwable?): String {
        val sb = StringBuilder()
        fun section(title: String, body: String) {
            sb.append("\n===== ").append(title).append(" =====\n").append(body.trimEnd()).append('\n')
        }

        @Suppress("DEPRECATION")
        val ver = try {
            context.packageManager.getPackageInfo(context.packageName, 0).let { "${it.versionName} (${it.versionCode})" }
        } catch (_: Exception) {
            "?"
        }
        section(
            "Summary",
            """
time: ${Date()}
app: ${Paths.PACKAGE} $ver
reason: $reason
apache: ${Stack.apache}   mariadb: ${Stack.database}
last message: ${Stack.message}
""".trimIndent()
        )
        if (error != null) section("Exception", error.stackTraceToString())

        section(
            "Device",
            """
model: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})
android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), patch ${Build.VERSION.SECURITY_PATCH}
abis: ${Build.SUPPORTED_ABIS.joinToString()}
build: ${Build.DISPLAY}
selinux domain: ${readFile("/proc/self/attr/current")}
uid: ${android.os.Process.myUid()}
files dir: ${context.filesDir.canonicalPath} (expected ${Paths.FILES})
free space in files dir: ${File(Paths.FILES).usableSpace / 1_000_000} MB
""".trimIndent()
        )

        val bins = listOf("httpd", "mariadbd", "mariadb-install-db", "php", "sh").joinToString("\n") { b ->
            val f = File(Paths.PREFIX, "bin/$b")
            val resolved = try { f.canonicalFile } catch (_: Exception) { f }
            "$b: exists=${f.exists()} size=${resolved.length()} exec=${f.canExecute()} elf=${isElf(resolved)}"
        }
        section(
            "Runtime files",
            bins + "\nmysql datadir initialised: ${File(Paths.MYSQL_DATA, "mysql").isDirectory}\n" +
                "rootfs marker: ${readFile("${Paths.FILES}/.rootfs-version")}"
        )

        if (File(Paths.PREFIX, "bin/httpd").exists()) {
            section("httpd -v", run(listOf("${Paths.PREFIX}/bin/httpd", "-v")))
            section("httpd -t", run(listOf("${Paths.PREFIX}/bin/httpd", "-t", "-f", Paths.HTTPD_CONF)))
            section("mariadbd --version", run(listOf("${Paths.PREFIX}/bin/mariadbd", "--version")))
            section("php -v", run(listOf("${Paths.PREFIX}/bin/php", "-v")))
        }

        listOf(
            "app.log" to Paths.APP_LOG,
            "install-db.out" to "${Paths.LOGS}/install-db.out",
            "mariadbd.out" to "${Paths.LOGS}/mariadbd.out",
            "mariadb-error.log" to Paths.DB_ERROR_LOG,
            "httpd.out" to "${Paths.LOGS}/httpd.out",
            "apache error_log" to Paths.APACHE_ERROR_LOG,
            "apache access_log" to "${Paths.PREFIX}/var/log/apache2/access_log",
            "php_errors.log" to "${Paths.LOGS}/php_errors.log",
        ).forEach { (title, path) -> section("$title (last 80 lines)", tail(path, 80)) }

        section("httpd.conf", readFile(Paths.HTTPD_CONF))
        section("my.cnf", readFile(Paths.MY_CNF))
        return sb.toString()
    }

    private fun readFile(path: String): String = try {
        File(path).takeIf { it.isFile }?.readText()?.trim() ?: "(missing)"
    } catch (e: Exception) {
        "(unreadable: ${e.message})"
    }

    private fun tail(path: String, n: Int): String {
        val f = File(path)
        if (!f.isFile) return "(missing)"
        return try {
            // Cap by size first so a runaway log cannot blow up the report.
            val text = if (f.length() > 200_000) f.readText().takeLast(200_000) else f.readText()
            text.lines().takeLast(n).joinToString("\n").ifBlank { "(empty)" }
        } catch (e: Exception) {
            "(unreadable: ${e.message})"
        }
    }

    private fun isElf(f: File): Boolean = try {
        f.inputStream().use { s -> ByteArray(4).also { s.read(it) }.contentEquals(byteArrayOf(0x7f, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte())) }
    } catch (_: Exception) {
        false
    }

    /** Runs a short diagnostic command; output capped, hard 10 s timeout. */
    private fun run(cmd: List<String>): String = try {
        val pb = ProcessBuilder(cmd).directory(File(Paths.HOME)).redirectErrorStream(true)
        pb.environment().putAll(Paths.env())
        val p = pb.start()
        if (!p.waitFor(10, TimeUnit.SECONDS)) p.destroyForcibly()
        p.inputStream.readBytes().toString(Charsets.UTF_8).take(4000).ifBlank { "(no output, exit ${if (p.isAlive) "?" else p.exitValue()})" }
    } catch (e: Exception) {
        "FAILED to run ${cmd.first()}: ${e.javaClass.simpleName}: ${e.message}"
    }
}
