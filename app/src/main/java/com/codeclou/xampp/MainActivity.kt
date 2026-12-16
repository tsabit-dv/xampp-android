package com.codeclou.xampp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.codeclou.xampp.databinding.ActivityMainBinding
import com.google.android.material.button.MaterialButton

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        @Suppress("DEPRECATION")
        val ver = packageManager.getPackageInfo(packageName, 0).let { "v${it.versionName} (build ${it.versionCode})" }
        binding.tvVersion.text = "for Android · $ver"

        binding.btnApache.setOnClickListener {
            if (Stack.apache == State.RUNNING) Stack.stopApacheOnly()
            else { StackService.ensure(this); Stack.startApacheOnly(this) }
        }
        binding.btnDb.setOnClickListener {
            if (Stack.database == State.RUNNING) Stack.stopDatabaseOnly()
            else { StackService.ensure(this); Stack.startDatabaseOnly(this) }
        }
        binding.btnAll.setOnClickListener {
            if (Stack.anyRunning || Stack.busy) StackService.stop(this) else StackService.start(this)
        }
        binding.tilePma.setOnClickListener { openInApp(WebActivity.DEFAULT_URL) }
        binding.tileLocal.setOnClickListener { openInApp("http://localhost:${Paths.HTTP_PORT}/") }
        binding.btnSaveLog.setOnClickListener {
            Thread {
                val where = ErrorLogger.save(applicationContext, "Manual report (user pressed Save log)")
                runOnUiThread { Toast.makeText(this, "Saved: $where", Toast.LENGTH_LONG).show() }
            }.start()
        }
        binding.btnBattery.setOnClickListener {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }
        }
        if (!hasStorageAccess()) askStorageAccess()
    }

    override fun onResume() {
        super.onResume()
        Stack.event("activity resumed")
        val htdocs = Paths.htdocs()
        binding.tvInfo.text = "Document root\n$htdocs\n" +
            (if (htdocs == Paths.SHARED_HTDOCS) "Edit it with any file manager (folder \"htdocs\" next to Documents)\n\n"
            else "Internal folder: allow file access to move it to ${Paths.SHARED_HTDOCS}\n\n") +
            "MariaDB user: root, no password\nListening on this device only (loopback)\n\n" +
            "Tip: keep the app open while you use the servers. Some phones pause background apps."
        // Access was just granted while Apache was serving the internal folder.
        if (Stack.apache == State.RUNNING && ConfigWriter.docRoot.isNotEmpty() && ConfigWriter.docRoot != htdocs) {
            Stack.restartApache(this)
        }
        handler.post(ticker)
    }

    private fun hasStorageAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun askStorageAccess() {
        AlertDialog.Builder(this)
            .setTitle("Allow file access")
            .setMessage(
                "Your website files (htdocs) go to ${Paths.SHARED_HTDOCS}, next to Documents and Download, " +
                    "so you can edit them with any file manager.\n\n" +
                    "Without this permission they stay in the app's private folder."
            )
            .setPositiveButton("Allow") { _, _ -> requestStorageAccess() }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun requestStorageAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            val perApp = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName"))
            try {
                startActivity(perApp)
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
                1,
            )
        }
    }

    override fun onPause() {
        Stack.event("activity paused")
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    /** In-app browser: keeps this app in the foreground so the device does not freeze the servers. */
    private fun openInApp(url: String) {
        startActivity(Intent(this, WebActivity::class.java).putExtra(WebActivity.EXTRA_URL, url))
    }

    private fun color(@ColorRes id: Int) = ContextCompat.getColor(this, id)

    private data class Look(val label: String, @ColorRes val fg: Int, @ColorRes val bg: Int)

    private fun look(s: State) = when (s) {
        State.RUNNING -> Look("Running", R.color.ok, R.color.ok_bg)
        State.STARTING -> Look("Starting…", R.color.warn, R.color.warn_bg)
        State.STOPPING -> Look("Stopping…", R.color.warn, R.color.warn_bg)
        State.ERROR -> Look("Error", R.color.err, R.color.err_bg)
        State.STOPPED -> Look("Stopped", R.color.idle, R.color.idle_bg)
    }

    private fun renderService(dot: View, state: TextView, btn: MaterialButton, s: State) {
        val l = look(s)
        dot.backgroundTintList = ColorStateList.valueOf(color(l.fg))
        state.text = l.label
        state.setTextColor(color(l.fg))
        btn.text = when (s) {
            State.RUNNING -> "Stop"
            State.STOPPED, State.ERROR -> "Start"
            else -> "…"
        }
        btn.isEnabled = s == State.RUNNING || s == State.STOPPED || s == State.ERROR
    }

    private fun refresh() {
        val apache = Stack.apache
        val db = Stack.database
        renderService(binding.dotApache, binding.stateApache, binding.btnApache, apache)
        renderService(binding.dotDb, binding.stateDb, binding.btnDb, db)

        val chip = when {
            Stack.busy -> look(State.STARTING).copy(label = "Working…")
            apache == State.ERROR || db == State.ERROR -> look(State.ERROR).copy(label = "Attention")
            apache == State.RUNNING && db == State.RUNNING -> look(State.RUNNING).copy(label = "All running")
            apache == State.RUNNING || db == State.RUNNING -> look(State.STARTING).copy(label = "Partly running")
            else -> look(State.STOPPED)
        }
        binding.chip.text = chip.label
        binding.chip.setTextColor(color(chip.fg))
        binding.chip.backgroundTintList = ColorStateList.valueOf(color(chip.bg))

        val running = Stack.anyRunning || Stack.busy
        binding.btnAll.text = if (running) "Stop all" else "Start all"
        binding.btnAll.backgroundTintList = ColorStateList.valueOf(color(if (running) R.color.text_primary else R.color.brand))

        val hasError = apache == State.ERROR || db == State.ERROR
        val message = Stack.message
        val showBanner = Stack.installing || (message.isNotBlank() && message != "Ready" && message != "Stopped")
        binding.banner.visibility = if (showBanner) View.VISIBLE else View.GONE
        binding.tvMessage.text = if (Stack.installing) "Unpacking runtime (first start only)… ${Stack.installProgress.coerceAtLeast(0)}%" else message
        binding.tvMessage.setTextColor(color(if (hasError) R.color.err else R.color.text_primary))
        binding.progress.visibility = if (Stack.installing) View.VISIBLE else View.GONE
        binding.progress.isIndeterminate = Stack.installProgress < 0
        binding.progress.progress = Stack.installProgress.coerceAtLeast(0)

        binding.tvSaved.text = ErrorLogger.lastSaved.let { if (it.isEmpty()) "" else "Last log: $it" }
        binding.tvLog.text = listOf(
            "Apache" to Paths.APACHE_ERROR_LOG,
            "MariaDB" to Paths.DB_ERROR_LOG,
        ).joinToString("\n\n") { (title, path) ->
            val lines = Stack.lastLines(path, 6).ifBlank { "(no entries yet)" }
            "$title\n$lines"
        }
    }
}
