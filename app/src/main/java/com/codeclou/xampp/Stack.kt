package com.codeclou.xampp

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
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
                startMonitor()
                startDatabase()
                startApache()
                message = if (apache == State.RUNNING && database == State.RUNNING) "Ready" else message
            } catch (e: Exception) {
                fail("Start failed: ${e.message}", e)
            }
        }
    }

    fun stopAll(onDone: () -> Unit = {}) {
        event("stopAll requested")
        monitorRunning = false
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

    // ---- per-service control (dashboard buttons) ---------------------------------------

    fun startApacheOnly(context: Context) = runOnWorker(context) {
        ensureReady(it)
        startMonitor()
        startApache()
        if (apache == State.RUNNING) message = ""
    }

    fun startDatabaseOnly(context: Context) = runOnWorker(context) {
        ensureReady(it)
        startMonitor()
        startDatabase()
        if (database == State.RUNNING) message = ""
    }

    /** Picks up a new document root (e.g. right after storage access was granted). */
    fun restartApache(context: Context) = runOnWorker(context) {
        event("restart Apache for document root ${Paths.htdocs()}")
        stopApache()
        ensureReady(it)
        startApache()
    }

    fun stopApacheOnly() {
        event("stop Apache only requested")
        runOnWorker(null) { stopApache(); stopServiceIfIdle() }
    }

    fun stopDatabaseOnly() {
        event("stop MariaDB only requested")
        runOnWorker(null) { stopDatabase(); stopServiceIfIdle() }
    }

    private fun runOnWorker(context: Context?, block: (Context) -> Unit) {
        context?.applicationContext?.let { appContext = it }
        worker.execute {
            try {
                block(appContext ?: return@execute)
            } catch (e: Exception) {
                fail("Operation failed: ${e.message}", e)
            }
        }
    }

    private fun stopServiceIfIdle() {
        if (apache == State.STOPPED && database == State.STOPPED) {
            monitorRunning = false
            message = ""
            appContext?.let { StackService.stop(it) }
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
        event("start MariaDB")
        val proc = spawn("mariadbd", listOf("${Paths.PREFIX}/bin/mariadbd", "--defaults-file=${Paths.MY_CNF}"))
        dbProc = proc
        val ok = waitFor(90_000, proc) { File(Paths.SOCKET).exists() && isPortOpen(Paths.DB_PORT) }
        if (ok) {
            database = State.RUNNING
            event("MariaDB ready")
            logProc("MariaDB", Paths.mariadbPid)
            watch("MariaDB", proc) { database == State.RUNNING && dbProc === proc }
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
        terminate("MariaDB", dbProc, Paths.mariadbPid, 30)
        dbProc = null
        database = State.STOPPED
    }

    // ---- Apache ----------------------------------------------------------------------

    private fun startApache() {
        if (isPortOpen(Paths.HTTP_PORT)) {
            if (parentAlive(Paths.httpdPid, "httpd")) {
                apache = State.RUNNING
                return
            }
            // Workers outlived a killed parent and still hold the listening socket.
            event("port ${Paths.HTTP_PORT} held by orphaned httpd workers, cleaning up")
            killStrayHttpd()
            var i = 0
            while (isPortOpen(Paths.HTTP_PORT) && i++ < 20) Thread.sleep(250)
        } else if (apache == State.RUNNING) {
            return
        }
        apache = State.STARTING
        message = "Starting Apache…"
        event("start Apache")
        val proc = spawn("httpd", listOf("${Paths.PREFIX}/bin/httpd", "-f", Paths.HTTPD_CONF, "-D", "FOREGROUND"))
        apacheProc = proc
        if (waitFor(20_000, proc) { isPortOpen(Paths.HTTP_PORT) }) {
            apache = State.RUNNING
            event("Apache ready")
            logProc("Apache", Paths.httpdPid)
            watch("Apache", proc) { apache == State.RUNNING && apacheProc === proc }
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
        terminate("Apache", apacheProc, Paths.httpdPid, 15)
        killStrayHttpd()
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

    /**
     * Graceful stop. Process.destroy() is SIGKILL on Android (MariaDB then needs crash recovery
     * and Apache's prefork children are orphaned), so signal the pid from the daemon's own pid
     * file with SIGTERM, wait, and only then escalate to SIGKILL.
     */
    private fun terminate(name: String, proc: Process?, pidFile: File, graceSeconds: Long) {
        val pid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
            ?.takeIf { looksLikeDaemon(it, name) }
        event("stop $name requested (pid=$pid, handleAlive=${proc?.isAlive})")
        if (pid != null) {
            try {
                Os.kill(pid, OsConstants.SIGTERM)
            } catch (e: Exception) {
                event("SIGTERM to $pid failed: $e")
            }
        } else if (proc != null && proc.isAlive) {
            proc.destroy()
        }
        val deadline = System.currentTimeMillis() + graceSeconds * 1000
        while (System.currentTimeMillis() < deadline && (proc?.isAlive == true || (pid != null && File("/proc/$pid").exists()))) {
            Thread.sleep(200)
        }
        if (proc?.isAlive == true || (pid != null && File("/proc/$pid").exists())) {
            event("$name did not stop within ${graceSeconds}s, sending SIGKILL")
            try { if (pid != null) Os.kill(pid, OsConstants.SIGKILL) } catch (_: Exception) {}
            proc?.destroyForcibly()
        }
        event("stop $name done")
    }

    /** Guards against a stale pid file pointing at an unrelated process of our own uid. */
    private fun looksLikeDaemon(pid: Int, name: String): Boolean = try {
        val want = if (name == "Apache") "httpd" else "mariadbd"
        File("/proc/$pid/cmdline").readText().contains(want)
    } catch (_: Exception) {
        false
    }

    /** Timestamped lifecycle line in app.log, included in every saved report. */
    fun event(msg: String) {
        try {
            File(Paths.LOGS).mkdirs()
            val t = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            File(Paths.APP_LOG).appendText("$t $msg\n")
        } catch (_: Exception) {
        }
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

    /** Reports when a daemon we started exits while it is still supposed to be running. */
    private fun watch(name: String, proc: Process, stillExpected: () -> Boolean) {
        Thread {
            val code = proc.waitFor()
            val unexpected = stillExpected()
            event("$name process exited code=$code unexpected=$unexpected")
            if (unexpected) onUnexpectedDeath(name, "exit code $code")
        }.apply { isDaemon = true; this.name = "watch-$name" }.start()
    }

    private val restarts = HashMap<String, MutableList<Long>>()

    /** Called from the process watcher and the pid monitor; only the first caller acts. */
    private fun onUnexpectedDeath(name: String, how: String) {
        synchronized(this) {
            val current = if (name == "MariaDB") database else apache
            if (current != State.RUNNING) return
            if (name == "MariaDB") database = State.ERROR else apache = State.ERROR
        }
        event("$name died unexpectedly ($how)")
        reportError("$name stopped unexpectedly ($how)")
        scheduleRestart(name)
    }

    /** The system kills our daemons now and then; bring them back, but not in a tight loop. */
    private fun scheduleRestart(name: String) {
        val now = System.currentTimeMillis()
        val history = restarts.getOrPut(name) { mutableListOf() }
        history.removeAll { now - it > 10 * 60_000 }
        if (history.size >= 3) {
            event("giving up auto-restart of $name (3 deaths in 10 min)")
            message += "\n$name keeps getting killed; auto-restart stopped."
            return
        }
        history += now
        worker.execute {
            event("auto-restart $name")
            try {
                if (name == "MariaDB") {
                    database = State.STOPPED
                    startDatabase()
                } else {
                    killStrayHttpd()
                    apache = State.STOPPED
                    startApache()
                }
                if (apache == State.RUNNING && database == State.RUNNING) message = "Ready (restarted $name)"
            } catch (e: Exception) {
                fail("Restart of $name failed: ${e.message}", e)
            }
        }
    }

    // ---- monitoring --------------------------------------------------------------------

    @Volatile private var monitorRunning = false

    /**
     * Every 5 s: check the daemons' pid files (gives the real time of death even if the app was
     * frozen and the waitFor threads woke late) and log a heartbeat with the app's importance, so
     * a saved report shows what the system was doing around a kill.
     */
    private fun startMonitor() {
        if (monitorRunning) return
        monitorRunning = true
        Thread {
            var last = SystemClock.elapsedRealtime()
            var tick = 0
            while (monitorRunning) {
                Thread.sleep(5_000)
                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - last > 15_000) event("monitor gap ${(nowMs - last) / 1000}s (process was suspended/frozen?)")
                last = nowMs
                if (database == State.RUNNING && !parentAlive(Paths.mariadbPid, "mariadbd") && Paths.mariadbPid.isFile) {
                    onUnexpectedDeath("MariaDB", "pid gone (noticed by monitor)")
                }
                if (apache == State.RUNNING && !parentAlive(Paths.httpdPid, "httpd") && Paths.httpdPid.isFile) {
                    onUnexpectedDeath("Apache", "pid gone (noticed by monitor)")
                }
                if (++tick % 12 == 0) event("heartbeat " + heartbeatInfo())
            }
        }.apply { isDaemon = true; name = "stack-monitor" }.start()
    }

    private fun heartbeatInfo(): String {
        val ctx = appContext ?: return ""
        val importance = try {
            ActivityManager.RunningAppProcessInfo().also { ActivityManager.getMyMemoryState(it) }.importance
        } catch (_: Exception) { -1 }
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return "apache=$apache db=$database importance=$importance interactive=${pm.isInteractive} " +
            "idle=${pm.isDeviceIdleMode} powersave=${pm.isPowerSaveMode}"
    }

    /** oom_score_adj and cgroup of a daemon right after start: explains lmkd/OEM kill order. */
    private fun logProc(name: String, pidFile: File) {
        val pid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return
        fun read(f: String) = try { File("/proc/$pid/$f").readText().trim().lineSequence().firstOrNull().orEmpty() } catch (_: Exception) { "?" }
        event("$name pid=$pid oom_score_adj=${read("oom_score_adj")} cgroup=${read("cgroup")}")
    }

    private fun parentAlive(pidFile: File, cmdName: String): Boolean {
        val pid = pidFile.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull() ?: return false
        return File("/proc/$pid").exists() && looksLikeDaemon(pid, if (cmdName == "httpd") "Apache" else "MariaDB")
    }

    /** SIGKILL every httpd of ours (identified by our config path); used for orphaned workers. */
    private fun killStrayHttpd() {
        val me = android.os.Process.myPid()
        File("/proc").listFiles { f -> f.name.all(Char::isDigit) }.orEmpty().forEach { d ->
            val pid = d.name.toInt()
            if (pid == me) return@forEach
            val cmd = try { File(d, "cmdline").readText() } catch (_: Exception) { return@forEach }
            if (cmd.contains(Paths.HTTPD_CONF)) {
                try { Os.kill(pid, OsConstants.SIGKILL) } catch (_: Exception) {}
            }
        }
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
