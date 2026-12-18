package com.skullcane.hlslab

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Opens the page the video comes from and records every video request together with the exact
 * headers the browser sent. Picking one hands the Lab the link, the Referer, the user agent,
 * the cookies and those headers, so a download can ask for the file exactly the way the page did.
 */
class BrowserActivity : AppCompatActivity() {

    private class Hit(val url: String, val page: String?, val headers: Map<String, String>, val time: Long)

    /** Headers the page's own scripts set (read by a small hook): this is where tokens such as x-mb-token show up. */
    private val hook = HashMap<String, Map<String, String>>()

    @Volatile
    private var lastCustom: Map<String, String> = emptyMap()
    private var segLogged = 0
    private var keyLogged = 0
    private var hooked = false

    inner class Bridge {
        @JavascriptInterface
        fun seen(url: String?, json: String?) {
            if (url == null || json == null) return
            val map = HashMap<String, String>()
            try {
                val o = JSONObject(json)
                for (k in o.keys()) map[k] = o.optString(k)
            } catch (e: Exception) {
                return
            }
            if (map.isEmpty()) return
            synchronized(hook) { hook[url] = map }
            val custom = map.filterKeys { it.lowercase(Locale.ROOT).startsWith("x-") }
            if (custom.isNotEmpty()) lastCustom = custom
            val path = url.substringBefore('?').lowercase(Locale.ROOT)
            if (MEDIA_EXT.any { path.endsWith(it) }) {
                LabLog.add("The page's script set these headers for $url: " + describe(map))
            }
        }
    }

    private lateinit var web: WebView
    private lateinit var addr: EditText
    private lateinit var capBtn: Button
    private val hits = ArrayList<Hit>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var currentPage: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF07080D.toInt())
        }
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        addr = EditText(this).apply {
            hint = "Page address (the page that plays the video)"
            setSingleLine()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setTextColor(0xFFE8EAF0.toInt())
            setHintTextColor(0xFF8A8FA3.toInt())
            textSize = 13f
        }
        val go = Button(this).apply { text = "Go" }
        bar.addView(addr, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(go, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        web = WebView(this)
        capBtn = Button(this).apply {
            text = "Captured links (0)"
            isEnabled = false
        }
        root.addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(capBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        setContentView(root)

        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)
        web.addJavascriptInterface(Bridge(), "LabHook")
        try {
            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                WebViewCompat.addDocumentStartJavaScript(web, HOOK_JS, setOf("*"))
                hooked = true
            }
        } catch (e: Exception) {
            hooked = false
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                if (request != null) record(request)
                return null
            }

            override fun onReceivedHttpError(view: WebView?, request: WebResourceRequest?, errorResponse: WebResourceResponse?) {
                val r = request ?: return
                val path = (r.url.path ?: "").lowercase(Locale.ROOT)
                if (MEDIA_EXT.any { path.endsWith(it) } || SEGMENT_EXT.any { path.endsWith(it) } || path.contains("key")) {
                    LabLog.add("The page's own request FAILED: HTTP ${errorResponse?.statusCode} ${r.method} ${r.url}")
                    LabLog.add("  headers it sent: " + describe(r.requestHeaders ?: emptyMap()))
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                currentPage = url
                if (!hooked) view?.evaluateJavascript(HOOK_JS, null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                currentPage = url
                if (url != null) addr.setText(url)
            }
        }

        fun load() {
            var u = addr.text.toString().trim()
            if (u.isEmpty()) return
            if (!u.startsWith("http://") && !u.startsWith("https://")) u = "https://$u"
            web.loadUrl(u)
        }
        go.setOnClickListener { load() }
        addr.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) {
                load()
                true
            } else {
                false
            }
        }
        capBtn.setOnClickListener { showCaptured() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (web.canGoBack()) web.goBack() else finish()
            }
        })

        intent.getStringExtra("page")?.takeIf { it.startsWith("http") }?.let {
            addr.setText(it)
            load()
        }
    }

    private fun describe(headers: Map<String, String>): String =
        headers.entries.joinToString("; ") { it.key + "=" + safeValue(it.key, it.value) }

    /** Ordinary header values are shown; anything custom (tokens) is shown by length only. */
    private fun safeValue(name: String, value: String): String =
        if (name.lowercase(Locale.ROOT) in OPEN_HEADERS) value.take(110) else "<" + value.length + " characters>"

    private fun putCI(map: MutableMap<String, String>, key: String, value: String) {
        map.keys.firstOrNull { it.equals(key, ignoreCase = true) }?.let { map.remove(it) }
        map[key] = value
    }

    private fun record(r: WebResourceRequest) {
        val method = r.method ?: "GET"
        val path = (r.url.path ?: "").lowercase(Locale.ROOT)
        val headers = r.requestHeaders ?: emptyMap()
        val url = r.url.toString()
        val isMedia = MEDIA_EXT.any { path.endsWith(it) }
        val isSegment = SEGMENT_EXT.any { path.endsWith(it) }

        // The browser first asks permission ("preflight") before sending custom headers. That is not the request we want.
        if (method.equals("OPTIONS", ignoreCase = true)) {
            if (isMedia || isSegment) {
                LabLog.add("Preflight (not the real request): $url wants to send: " +
                    (headers["Access-Control-Request-Headers"] ?: "?"))
            }
            return
        }
        if (!isMedia && !isSegment && path.contains("key") && ASSET_EXT.none { path.endsWith(it) }) {
            var logKey = false
            synchronized(hits) {
                if (keyLogged < 3) {
                    keyLogged++
                    logKey = true
                }
            }
            if (logKey) {
                LabLog.add("Key request: $url")
                LabLog.add("  headers: " + describe(headers))
            }
            return
        }
        if (isSegment) {
            var log = false
            synchronized(hits) {
                if (segLogged < 3) {
                    segLogged++
                    log = true
                }
            }
            if (log) {
                LabLog.add("Segment request: $url")
                LabLog.add("  headers: " + describe(headers))
            }
            return
        }
        val ranged = headers.keys.any { it.equals("Range", ignoreCase = true) } && ASSET_EXT.none { path.endsWith(it) }
        if (!isMedia && !ranged) return

        var count = 0
        var isNew = true
        synchronized(hits) {
            val hit = Hit(url, currentPage, HashMap(headers), System.currentTimeMillis())
            val i = hits.indexOfFirst { it.url == url }
            if (i >= 0) {
                hits[i] = hit
                isNew = false
            } else {
                hits.add(hit)
            }
            count = hits.size
        }
        LabLog.add((if (isNew) "Captured" else "Updated") + " ($method): $url")
        LabLog.add("  page: " + (currentPage ?: "?"))
        LabLog.add("  headers the browser sent: " + describe(headers))
        runOnUiThread {
            capBtn.text = "Captured links ($count)"
            capBtn.isEnabled = true
        }
    }

    private fun shorten(url: String): String {
        val u = try { java.net.URL(url) } catch (e: Exception) { return url.take(70) }
        val tail = u.path.takeLast(40)
        return u.host + "/…" + tail
    }

    private fun showCaptured() {
        val list = synchronized(hits) { hits.reversed() }
        if (list.isEmpty()) return
        val labels = list.map { fmt.format(Date(it.time)) + "  " + shorten(it.url) }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Pick the video link (newest first)")
            .setItems(labels) { _, i -> pick(list[i]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pick(h: Hit) {
        val data = Intent()
            .putExtra("url", h.url)
            .putExtra("page", h.page ?: addr.text.toString())
            .putExtra("ua", web.settings.userAgentString)
            .putExtra("cookie", CookieManager.getInstance().getCookie(h.url))
        // Browser headers, plus anything the page's script set for this link, plus custom x-* headers it
        // sent on other requests (tokens are usually the same for the manifest and its segments).
        val merged = HashMap<String, String>()
        h.headers.forEach { (k, v) -> putCI(merged, k, v) }
        synchronized(hook) { hook[h.url] }?.forEach { (k, v) -> putCI(merged, k, v) }
        lastCustom.forEach { (k, v) -> if (merged.keys.none { it.equals(k, ignoreCase = true) }) merged[k] = v }
        LabLog.add("Handing over " + merged.size + " headers: " + merged.keys.joinToString(", "))
        val b = Bundle()
        merged.forEach { (k, v) -> b.putString(k, v) }
        data.putExtra("headers", b)
        setResult(RESULT_OK, data)
        finish()
    }

    override fun onDestroy() {
        // Leaving the page must stop the video: a second connection to the same link can be refused.
        web.stopLoading()
        web.loadUrl("about:blank")
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    companion object {
        private val MEDIA_EXT = listOf(".mp4", ".m4v", ".webm", ".mkv", ".mov", ".mpd", ".m3u8", ".hevc", ".h265")
        private val SEGMENT_EXT = listOf(".m4s", ".ts", ".cmfv", ".cmfa", ".aac", ".m4a")
        private val OPEN_HEADERS = setOf(
            "user-agent", "accept", "accept-language", "accept-encoding", "referer", "origin", "range",
            "sec-fetch-mode", "sec-fetch-site", "sec-fetch-dest", "sec-ch-ua", "sec-ch-ua-mobile",
            "sec-ch-ua-platform", "x-requested-with", "upgrade-insecure-requests", "cache-control", "pragma",
            "access-control-request-method", "access-control-request-headers", "content-type"
        )

        /** Reports the headers a page's own scripts put on their requests (XMLHttpRequest and fetch). */
        private const val HOOK_JS = """
(function () {
  if (window.__labHook) return;
  window.__labHook = true;
  function abs(u) { try { return new URL(u, location.href).href; } catch (e) { return String(u); } }
  function report(u, h) { try { LabHook.seen(abs(u), JSON.stringify(h || {})); } catch (e) {} }
  var xo = XMLHttpRequest.prototype.open;
  var xs = XMLHttpRequest.prototype.setRequestHeader;
  var xe = XMLHttpRequest.prototype.send;
  XMLHttpRequest.prototype.open = function (m, u) { this.__lu = u; this.__lh = {}; return xo.apply(this, arguments); };
  XMLHttpRequest.prototype.setRequestHeader = function (k, v) { try { if (this.__lh) this.__lh[k] = v; } catch (e) {} return xs.apply(this, arguments); };
  XMLHttpRequest.prototype.send = function () { report(this.__lu, this.__lh); return xe.apply(this, arguments); };
  if (window.fetch) {
    var of = window.fetch;
    window.fetch = function (input, init) {
      try {
        var u = (typeof input === 'string') ? input : (input && input.url);
        var h = {};
        var src = (init && init.headers) || (input && input.headers);
        if (src) {
          if (Array.isArray(src)) { src.forEach(function (p) { h[p[0]] = p[1]; }); }
          else if (typeof src.forEach === 'function') { src.forEach(function (v, k) { h[k] = v; }); }
          else { for (var k in src) h[k] = src[k]; }
        }
        report(u, h);
      } catch (e) {}
      return of.apply(this, arguments);
    };
  }
})();
"""
        private val ASSET_EXT = listOf(".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico", ".woff", ".woff2", ".json", ".html")
    }
}
