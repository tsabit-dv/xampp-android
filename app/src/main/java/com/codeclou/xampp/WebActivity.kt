package com.codeclou.xampp

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.codeclou.xampp.databinding.ActivityWebBinding

/**
 * Browser embedded in the app. Keeping the app in the foreground is what keeps Apache and
 * MariaDB alive on devices whose power manager freezes background apps (Transsion Hiber).
 */
class WebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityWebBinding
    private val handler = Handler(Looper.getMainLooper())
    private var startUrl = DEFAULT_URL
    private var serviceRequested = false
    private var pageShown = false
    private var lastLoadFailed = false
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val chooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        fileCallback?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(r.resultCode, r.data))
        fileCallback = null
    }

    private val waitForServers = object : Runnable {
        override fun run() {
            if (Stack.apache == State.RUNNING && Stack.database == State.RUNNING) {
                binding.status.visibility = View.GONE
                binding.web.visibility = View.VISIBLE
                pageShown = true
                binding.web.loadUrl(startUrl)
                return
            }
            if (!serviceRequested && !Stack.busy) {
                serviceRequested = true
                StackService.start(this@WebActivity)
            }
            binding.status.text = buildString {
                append("Starting servers…\n\nApache: ${Stack.apache.name.lowercase()}\nMariaDB: ${Stack.database.name.lowercase()}")
                if (Stack.installing) append("\n\nUnpacking runtime: ${Stack.installProgress}%")
                if (Stack.message.isNotBlank()) append("\n\n${Stack.message}")
            }
            handler.postDelayed(this, 500)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // Clean, chrome-free page: no action bar, light system bars, one floating menu button.
        window.statusBarColor = Color.WHITE
        window.navigationBarColor = Color.WHITE
        window.decorView.systemUiVisibility = window.decorView.systemUiVisibility or
            View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setupFloatingMenu()
        // A frozen app cannot serve requests, and a screen-off freeze would interrupt long imports.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        startUrl = intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL
        WebView.setWebContentsDebuggingEnabled(true)

        binding.web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
        }
        CookieManager.getInstance().setAcceptCookie(true)

        binding.web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val host = request.url.host
                if (host == "localhost" || host == "127.0.0.1") return false
                startActivity(Intent(Intent.ACTION_VIEW, request.url))
                return true
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                lastLoadFailed = false
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) {
                    lastLoadFailed = true
                    Toast.makeText(this@WebActivity, "Server not reachable: ${error.description}. Pull the menu > Reload.", Toast.LENGTH_LONG).show()
                }
            }
        }

        binding.web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                binding.pageProgress.visibility = if (newProgress in 1..99) View.VISIBLE else View.INVISIBLE
                binding.pageProgress.progress = newProgress
            }

            override fun onShowFileChooser(
                webView: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams,
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                return try {
                    chooser.launch(params.createIntent())
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@WebActivity).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                AlertDialog.Builder(this@WebActivity).setMessage(message)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }

            override fun onJsPrompt(
                view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult,
            ): Boolean {
                val input = EditText(this@WebActivity).apply { setText(defaultValue) }
                AlertDialog.Builder(this@WebActivity).setMessage(message).setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }.show()
                return true
            }
        }

        // GET downloads only: phpMyAdmin's export form is a POST, which DownloadManager cannot replay.
        binding.web.setDownloadListener { url, userAgent, contentDisposition, mime, _ ->
            try {
                val name = URLUtil.guessFileName(url, contentDisposition, mime)
                val req = DownloadManager.Request(Uri.parse(url))
                    .addRequestHeader("Cookie", CookieManager.getInstance().getCookie(url).orEmpty())
                    .addRequestHeader("User-Agent", userAgent)
                    .setMimeType(mime)
                    .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                    .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                (getSystemService(DOWNLOAD_SERVICE) as DownloadManager).enqueue(req)
                Toast.makeText(this, "Downloading $name to Download", Toast.LENGTH_LONG).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Download failed: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        handler.post(waitForServers)
    }

    override fun onResume() {
        super.onResume()
        Stack.event("web activity resumed")
        if (pageShown && lastLoadFailed) binding.web.reload()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        fileCallback?.onReceiveValue(null)
        binding.web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (pageShown && binding.web.canGoBack()) binding.web.goBack() else super.onBackPressed()
    }

    // ---- floating menu button ----------------------------------------------------------

    private fun showMenu() {
        PopupMenu(this, binding.fab).apply {
            menu.add(0, ID_RELOAD, 0, "Reload")
            menu.add(0, ID_PMA, 1, "phpMyAdmin")
            menu.add(0, ID_HOME, 2, "localhost:8080")
            menu.add(0, ID_BROWSER, 3, "Open in browser")
            menu.add(0, ID_CLOSE, 4, "Back to dashboard")
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    ID_RELOAD -> if (pageShown) binding.web.reload()
                    ID_PMA -> if (pageShown) binding.web.loadUrl(DEFAULT_URL)
                    ID_HOME -> if (pageShown) binding.web.loadUrl("http://localhost:${Paths.HTTP_PORT}/")
                    ID_BROWSER -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(binding.web.url ?: DEFAULT_URL)))
                    ID_CLOSE -> finish()
                }
                true
            }
        }.show()
    }

    /**
     * The 3-dot button floats over the page. It can be dragged (so it never hides a phpMyAdmin
     * control for good), snaps to the nearest side and remembers where it was left.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupFloatingMenu() {
        val fab = binding.fab
        val prefs = getSharedPreferences("ui", MODE_PRIVATE)
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        val margin = 12 * resources.displayMetrics.density
        var downX = 0f; var downY = 0f; var startX = 0f; var startY = 0f; var dragging = false

        fab.setOnClickListener { showMenu() }
        fab.setOnTouchListener { v, e ->
            val parent = v.parent as View
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = v.x; startY = v.y; dragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = e.rawX - downX
                    val dy = e.rawY - downY
                    if (!dragging && Math.hypot(dx.toDouble(), dy.toDouble()) > slop) dragging = true
                    if (dragging) {
                        v.x = (startX + dx).coerceIn(0f, (parent.width - v.width).toFloat())
                        v.y = (startY + dy).coerceIn(0f, (parent.height - v.height).toFloat())
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        val right = v.x + v.width / 2f > parent.width / 2f
                        val targetX = if (right) parent.width - v.width - margin else margin
                        v.animate().x(targetX).setDuration(150).start()
                        prefs.edit().putBoolean("fab_right", right)
                            .putFloat("fab_y", v.y / (parent.height - v.height).coerceAtLeast(1)).apply()
                    } else {
                        v.performClick()
                    }
                    true
                }
                else -> false
            }
        }
        fab.post {
            if (!prefs.contains("fab_y")) return@post
            val parent = fab.parent as View
            val right = prefs.getBoolean("fab_right", true)
            fab.x = if (right) parent.width - fab.width - margin else margin
            fab.y = prefs.getFloat("fab_y", 0f).coerceIn(0f, 1f) * (parent.height - fab.height)
        }
    }

    companion object {
        const val EXTRA_URL = "url"
        const val DEFAULT_URL = "http://localhost:${Paths.HTTP_PORT}/phpmyadmin/"
        private const val ID_RELOAD = 1
        private const val ID_PMA = 2
        private const val ID_HOME = 3
        private const val ID_BROWSER = 4
        private const val ID_CLOSE = 5
    }
}
