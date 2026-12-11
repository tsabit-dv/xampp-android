package com.codeclou.xampp

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

enum class State { STOPPED, STARTING, RUNNING, STOPPING, ERROR }

/**
 * Process supervisor for the Apache and MariaDB daemons. All mutating work runs on a single
 * background thread so start/stop requests from the UI and the service never interleave.
 */
object Stack {
    @Volatile var installing = false
    @Volatile var installProgress = -1
    @Volatile var apache = State.STOPPED
    @Volatile var database = State.STOPPED
    @Volatile var message = ""

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "stack-worker") }
    private var apacheProc: Process? = null
    private var dbProc: Process? = null
    @Volatile private var appContext: Context? = null

    val busy get() = installing || apache == State.STARTING || database == State.STARTING ||
        apache == State.STOPPING || database == State.STOPPING
    val anyRunning get() = apache == State.RUNNING || database == State.RUNNING

    fun startAll(context: Context) {
        val app = context.applicationContext
        appContext = app
        worker.execute {
            try {
                ensureReady(app)
                startDatabase()
                startApache()
                message = if (apache == State.RUNNING && database == State.RUNNING) "Ready" else message
            } catch (e: Exception) {
                fail("Start failed: ${e.message}", e)
            }
        }
    }

    fun stopAll(onDone: () -> Unit = {}) {
        worker.execute {
            try {
                stopApache()
                stopDatabase()
                message = "Stopped"
            } catch (e: Exception) {
                fail("Stop failed: ${e.message}", e)
            } finally {
                onDone()
            }
        }
    }

    // ---- install ---------------------------------------------------------------------

    private fun ensureReady(context: Context) {
        val installer = RootfsInstaller(context)
        if (!installer.isInstalled()) {
            installing = true
            installProgress = 0
            message = "Unpacking runtime (first start only)…"
            try {
                installer.install { installProgress = it }
            } finally {
                installing = false
            }
        }
        ConfigWriter.writeAll()
    }

    // ---- MariaDB ---------------------------------------------------------------------

    private fun startDatabase() {
        if (database == State.RUNNING || isPortOpen(Paths.DB_PORT)) {
            database = State.RUNNING
            return
        }
        database = State.STARTING
        if (!File(Paths.MYSQL_DATA, "mysql").isDirectory) initDatabase()

        message = "Starting MariaDB…"
        val proc = spawn("mariadbd", listOf("${Paths.PREFIX}/bin/mariadbd", "--defaults-file=${Paths.MY_CNF}"))
        dbProc = proc
        val ok = waitFor(90_000, proc) { File(Paths.SOCKET).exists() && isPortOpen(Paths.DB_PORT) }
        if (ok) {
            database = State.RUNNING
            watch("MariaDB", proc, { database == State.RUNNING && dbProc === proc }) { database = State.ERROR }
        } else {
            database = State.ERROR
            message = "MariaDB did not start. " + lastLines(Paths.DB_ERROR_LOG, 6)
            proc.destroyForcibly()
            reportError(message)
        }
    }

    private fun initDatabase() {
        message = "Initialising database (first start only)…"
        val cmd = listOf(
            "${Paths.PREFIX}/bin/mariadb-install-db",
            "--defaults-file=${Paths.MY_CNF}",
            // No --basedir: the Termux-patched script glues it in front of an absolute mysqld
            // path ("$basedir//data/data/..."); without it the script uses its baked-in paths.
            "--datadir=${Paths.MYSQL_DATA}",
            "--auth-root-authentication-method=normal",
            "--skip-test-db",
        )
        val proc = spawn("install-db", cmd)
        if (!proc.waitFor(10, TimeUnit.MINUTES)) {
            proc.destroyForcibly()
            throw IllegalStateException("mariadb-install-db timed out")
        }
        if (proc.exitValue() != 0) {
            // A half-initialised datadir would make the next start skip this step.
            RootfsInstaller.deleteTree(File(Paths.MYSQL_DATA))
            throw IllegalStateException("mariadb-install-db failed: " + lastLines("${Paths.LOGS}/install-db.out", 8))
        }
    }

    private fun stopDatabase() {
        if (database == State.STOPPED) return
        database = State.STOPPING
        terminate(dbProc, Paths.mariadbPid, 30)
        dbProc = null
        database = State.STOPPED
    }

    // ---- Apache ----------------------------------------------------------------------

    private fun startApache() {
        if (apache == State.RUNNING || isPortOpen(Paths.HTTP_PORT)) {
            apache = State.RUNNING
            return
        }
        apache = State.STARTING
        message = "Starting Apache…"
        val proc = spawn("httpd", listOf("${Paths.PREFIX}/bin/httpd", "-f", Paths.HTTPD_CONF, "-D", "FOREGROUND"))
        apacheProc = proc
        if (waitFor(20_000, proc) { isPortOpen(Paths.HTTP_PORT) }) {
            apache = State.RUNNING
            watch("Apache", proc, { apache == State.RUNNING && apacheProc === proc }) { apache = State.ERROR }
        } else {
            apache = State.ERROR
            message = "Apache did not start. " + lastLines(Paths.APACHE_ERROR_LOG, 6)
            proc.destroyForcibly()
            reportError(message)
        }
    }

    private fun stopApache() {
        if (apache == State.STOPPED) return
        apache = State.STOPPING
        terminate(apacheProc, Paths.httpdPid, 15)
        apacheProc = null
        apache = State.STOPPED
    }

    // ---- helpers ---------------------------------------------------------------------

    private fun spawn(name: String, cmd: List<String>): Process {
        val pb = ProcessBuilder(cmd)
            .directory(File(Paths.HOME))
            .redirectErrorStream(true)
            .redirectOutput(File(Paths.LOGS, "$name.out"))
        pb.environment().putAll(Paths.env())
        return pb.start()
    }

    /** Polls [ready] until true, the process dies, or [timeoutMs] passes. */
    private fun waitFor(timeoutMs: Long, proc: Process, ready: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!proc.isAlive) return false
            if (ready()) return true
            Thread.sleep(300)
        }
        return false
    }

    private fun terminate(proc: Process?, pidFile: File, graceSeconds: Long) {
        if (proc != null && proc.isAlive) {
            proc.destroy() // SIGTERM
            if (!proc.waitFor(graceSeconds, TimeUnit.SECONDS)) proc.destroyForcibly()
            return
        }
        // Daemon left over from a previous app process: stop it via its pid file.
        val pid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return
        try {
            Os.kill(pid, OsConstants.SIGTERM)
        } catch (_: Exception) {
        }
        val deadline = System.currentTimeMillis() + graceSeconds * 1000
        while (System.currentTimeMillis() < deadline && pidFile.exists()) Thread.sleep(200)
    }

    private fun isPortOpen(port: Int): Boolean = try {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", port), 300); true }
    } catch (_: Exception) {
        false
    }

    private fun fail(msg: String, e: Exception) {
        message = msg
        if (apache == State.STARTING) apache = State.ERROR
        if (database == State.STARTING) database = State.ERROR
        try {
            File(Paths.APP_LOG).appendText("${java.util.Date()} $msg\n${e.stackTraceToString()}\n")
        } catch (_: Exception) {
        }
        reportError(msg, e)
    }

    /** Writes a diagnostic report to Download and appends its location to [message]. */
    private fun reportError(reason: String, e: Throwable? = null) {
        val ctx = appContext ?: return
        val where = ErrorLogger.save(ctx, reason.lineSequence().first(), e)
        message = "$reason\nLog saved: $where"
    }

    /** Flags an unexpected daemon exit: only fires while the daemon is still supposed to run. */
    private fun watch(name: String, proc: Process, stillExpected: () -> Boolean, markDead: () -> Unit) {
        Thread {
            val code = proc.waitFor()
            if (stillExpected()) {
                markDead()
                reportError("$name stopped unexpectedly (exit code $code)")
            }
        }.apply { isDaemon = true; this.name = "watch-$name" }.start()
    }

    fun lastLines(path: String, n: Int): String {
        val f = File(path)
        if (!f.isFile) return ""
        return try {
            f.readLines().takeLast(n).joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }
}
