package com.lrizio.reflectoractivity

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.ByteArrayInputStream
import java.util.concurrent.Executors

/** Shows the same page as the PC app. The page's /api/... requests are answered here, in-process; there is no server. */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private lateinit var collector: Collector
    private lateinit var api: Api
    private val lifecycle = Executors.newSingleThreadExecutor() // start/stop do network work, which can't run on the main thread

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        collector = Collector(applicationContext, Db(applicationContext))
        api = Api(collector)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.addJavascriptInterface(Bridge(), "Android")
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, req: WebResourceRequest): WebResourceResponse? {
                if (req.url.host != HOST) return null
                return try {
                    when (req.url.path) {
                        "/api/modes" -> json(api.modes())
                        "/api/reflectors" -> json(api.reflectors(req.url.getQueryParameter("mode") ?: "dstar", req.url.getQueryParameter("window")?.toIntOrNull()))
                        "/guide", "/guide.html" -> asset("guide.html")
                        "/", "/index.html" -> asset("index.html")
                        else -> WebResourceResponse("text/plain", "utf-8", 404, "Not found", mapOf(), ByteArrayInputStream(ByteArray(0)))
                    }
                } catch (e: Exception) {
                    WebResourceResponse("application/json", "utf-8", 500, "Error", mapOf(), ByteArrayInputStream("{\"error\":\"${e.message}\"}".toByteArray()))
                }
            }
            override fun shouldOverrideUrlLoading(view: WebView, req: WebResourceRequest): Boolean {
                if (req.url.host == HOST) return false
                startActivity(Intent(Intent.ACTION_VIEW, req.url)) // reflector dashboards open in the phone's browser
                return true
            }
        }
        web.loadUrl("https://$HOST/")
    }

    private fun json(s: String) = WebResourceResponse("application/json", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(s.toByteArray()))
    private fun asset(name: String) = WebResourceResponse("text/html", "utf-8", 200, "OK", mapOf("Cache-Control" to "no-store"), assets.open(name))

    override fun onStart() { super.onStart(); lifecycle.execute { collector.start() } }
    override fun onStop() { super.onStop(); lifecycle.execute { collector.stop() } } // collection only runs while the app is open
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { if (web.canGoBack()) web.goBack() else @Suppress("DEPRECATION") super.onBackPressed() }

    private fun settingsDialog() {
        val p = collector.prefs
        fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply { setHint(hint); setText(value); inputType = type; setSingleLine() }
        val call = field("Your callsign (leave empty to turn the YSF listener off)", p.getString("callsign", "") ?: "", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)
        val top = field("Reflectors to listen to (0-200)", p.getInt("listenTop", 50).toString(), InputType.TYPE_CLASS_NUMBER)
        val skip = field("Never contact (e.g. XLX123, REF045)", p.getString("skip", "") ?: "")
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(48, 24, 48, 0)
            addView(TextView(context).apply { text = "The callsign is only sent to the YSF reflectors the listener joins (listen-only; it never transmits). Use your own. Changes apply when you save." })
            addView(call); addView(top); addView(skip)
        }
        AlertDialog.Builder(this).setTitle("Settings").setView(box)
            .setPositiveButton("Save") { _, _ ->
                p.edit().putString("callsign", call.text.toString().trim()).putInt("listenTop", top.text.toString().toIntOrNull()?.coerceIn(0, 200) ?: 50)
                    .putString("skip", skip.text.toString().trim()).apply()
                lifecycle.execute { collector.stop(); collector.start() }
            }.setNegativeButton("Cancel", null).show()
    }

    inner class Bridge { @JavascriptInterface fun openSettings() { runOnUiThread { settingsDialog() } } }

    companion object { const val HOST = "app.local" }
}
