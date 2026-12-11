package com.codeclou.xampp

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.codeclou.xampp.databinding.ActivityMainBinding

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
        binding.tvInfo.text = "App $ver\nDocument root: ${Paths.HTDOCS}\nApache: http://localhost:${Paths.HTTP_PORT}  (loopback only)\n" +
            "MariaDB: 127.0.0.1:${Paths.DB_PORT}, user root, empty password\n\n" +
            "If the servers keep dying: Settings > Developer options > \"Disable child process restrictions\" (Android 14+), " +
            "and set this app's battery usage to Unrestricted."

        binding.btnToggle.setOnClickListener {
            if (Stack.anyRunning || Stack.busy) StackService.stop(this) else StackService.start(this)
        }
        binding.btnPhpMyAdmin.setOnClickListener { open("http://localhost:${Paths.HTTP_PORT}/phpmyadmin/") }
        binding.btnLocalhost.setOnClickListener { open("http://localhost:${Paths.HTTP_PORT}/") }
        binding.btnSaveLog.setOnClickListener {
            Thread {
                val where = ErrorLogger.save(applicationContext, "Manual report (user pressed Save log)")
                runOnUiThread { Toast.makeText(this, "Saved: $where", Toast.LENGTH_LONG).show() }
            }.start()
        }
        // Android 8/9 cannot write to Download without this; Android 10+ does not need it.
        if (Build.VERSION.SDK_INT < 29 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 1)
        }
        binding.btnBattery.setOnClickListener {
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(
                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        Stack.event("activity resumed")
        handler.post(ticker)
    }

    override fun onPause() {
        Stack.event("activity paused")
        handler.removeCallbacks(ticker)
        super.onPause()
    }

    private fun open(url: String) {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
    }

    private fun label(name: String, s: State) = "$name: ${s.name.lowercase()}"

    private fun refresh() {
        binding.tvApache.text = label("Apache", Stack.apache)
        binding.tvDb.text = label("MariaDB", Stack.database)
        binding.tvMessage.text = Stack.message
        binding.tvSaved.text = ErrorLogger.lastSaved.let { if (it.isEmpty()) "" else "Last log: $it" }

        binding.progress.visibility = if (Stack.installing) View.VISIBLE else View.GONE
        binding.progress.isIndeterminate = Stack.installProgress < 0
        binding.progress.progress = Stack.installProgress.coerceAtLeast(0)

        val running = Stack.anyRunning || Stack.busy
        binding.btnToggle.text = if (running) "Stop" else "Start"
        binding.btnPhpMyAdmin.isEnabled = Stack.apache == State.RUNNING
        binding.btnLocalhost.isEnabled = Stack.apache == State.RUNNING

        binding.tvLog.text = listOf(
            "— apache error_log —" to Paths.APACHE_ERROR_LOG,
            "— mariadb —" to Paths.DB_ERROR_LOG,
        ).joinToString("\n\n") { (title, path) -> "$title\n${Stack.lastLines(path, 8)}" }
    }
}
