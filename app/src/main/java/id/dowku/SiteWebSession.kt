package id.dowku

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.lang.ref.WeakReference
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

internal object SiteWebSession {
    private val main = Handler(Looper.getMainLooper())
    private val browserLock = ReentrantLock()
    private val chromeVersion = Regex("Chrome/[0-9.]+")
    private val sharePath = Regex("/share/[A-Za-z0-9_-]{1,100}/?")
    private var active: WeakReference<Browser>? = null

    class Result(val page: String, val title: String, val sources: List<MediaSource>)

    enum class Platform(val label: String, private val hosts: Set<String>) {
        THREADS("Threads", setOf("threads.com", "www.threads.com", "threads.net", "www.threads.net")),
        INSTAGRAM("Instagram", setOf("instagram.com", "www.instagram.com", "m.instagram.com"));

        fun allows(url: String): Boolean = SiteCookies.secureHost(url) in hosts &&
            (postId(url) != null || this == THREADS && sharePath.matches(URI(url).path.orEmpty()))

        fun postId(url: String): String? = when (this) {
            THREADS -> SocialGallery.threadsId(url)
            INSTAGRAM -> SocialGallery.instagramId(url)
        }
    }

    fun inspect(context: Context, url: String, platform: Platform): Result? {
        if (!platform.allows(url)) return null
        val session = SiteCookies.session(context, url) ?: return null
        if (session.entries.none { it.name == "sessionid" }) return null
        browserLock.lockInterruptibly()
        val browser = Browser(session, platform)
        try {
            if (!browser.open(context.applicationContext, url).get(6, TimeUnit.SECONDS)) return null
            val deadline = SystemClock.elapsedRealtime() + 13_000
            val expectedId = platform.postId(url)
            while (session.isCurrent && SystemClock.elapsedRealtime() < deadline) {
                val snapshot = browser.snapshot().get(3, TimeUnit.SECONDS)?.let { value ->
                    (JSONTokener(value).nextValue() as? String)?.let(::JSONObject)
                }
                if (snapshot != null) {
                    val page = snapshot.optString("page")
                    val id = if (platform.allows(page)) platform.postId(page) else null
                    if (id != null && (expectedId == null || expectedId == id)) {
                        val title = snapshot.optString("title").trim().take(46).ifBlank { "${platform.label} $id" }
                        val states = snapshot.optJSONArray("states")
                        val sources = SocialGallery.readWebState(page, title, states, id, platform.label)
                        if (sources.isNotEmpty() && session.isCurrent) return Result(page, title, sources)
                    }
                }
                Thread.sleep(500)
            }
            return null
        } finally {
            main.post { browser.close() }
            browserLock.unlock()
        }
    }

    fun sessionChanged() {
        main.post { active?.get()?.takeUnless { it.session.isCurrent }?.close() }
    }

    private class Browser(val session: SiteCookies.Session, private val platform: Platform) {
        private var view: WebView? = null
        private var closed = false

        @SuppressLint("SetJavaScriptEnabled")
        fun open(context: Context, url: String): CompletableFuture<Boolean> {
            val ready = CompletableFuture<Boolean>()
            main.post {
                if (!session.isCurrent) {
                    ready.complete(false)
                    return@post
                }
                runCatching {
                    val browser = WebView(context)
                    active = WeakReference(this)
                    view = browser
                    browser.settings.apply {
                        javaScriptEnabled = true
                        domStorageEnabled = true
                        allowFileAccess = false
                        allowContentAccess = false
                        cacheMode = WebSettings.LOAD_NO_CACHE
                        mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        useWideViewPort = true
                        chromeVersion.find(userAgentString)?.value?.let { engine ->
                            userAgentString = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 " +
                                "(KHTML, like Gecko) $engine Safari/537.36"
                        }
                    }
                    browser.webViewClient = object : WebViewClient() {
                        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                            request.isForMainFrame && !platform.allows(request.url.toString())

                        override fun shouldInterceptRequest(
                            view: WebView, request: WebResourceRequest
                        ): WebResourceResponse? {
                            if (request.url.scheme == "https" &&
                                (!request.isForMainFrame || platform.allows(request.url.toString()))) return null
                            return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(byteArrayOf()))
                        }

                        override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                            close()
                            ready.complete(false)
                            return true
                        }
                    }
                    val cookies = CookieManager.getInstance()
                    cookies.setAcceptThirdPartyCookies(browser, false)
                    cookies.removeAllCookies {
                        if (closed || !session.isCurrent) {
                            ready.complete(false)
                            return@removeAllCookies
                        }
                        var pending = session.entries.size
                        var hasSession = false
                        for (entry in session.entries) {
                            cookies.setCookie(entry.origin, entry.browserCookie()) { accepted ->
                                if (accepted && entry.name == "sessionid") hasSession = true
                                if (--pending == 0) {
                                    val proceed = hasSession && !closed && session.isCurrent
                                    if (proceed) browser.loadUrl(url)
                                    ready.complete(proceed)
                                }
                            }
                        }
                    }
                }.onFailure { ready.complete(false) }
            }
            return ready
        }

        fun snapshot(): CompletableFuture<String?> {
            val result = CompletableFuture<String?>()
            main.post {
                val browser = view
                if (browser == null || !session.isCurrent ||
                    !platform.allows(browser.url.orEmpty()) || platform.postId(browser.url.orEmpty()) == null) {
                    result.complete(null)
                    return@post
                }
                browser.evaluateJavascript(snapshotScript) { result.complete(it) }
            }
            return result
        }

        fun close() {
            if (closed) return
            closed = true
            if (active?.get() === this) {
                active = null
                view?.apply {
                    stopLoading()
                    clearCache(true)
                    destroy()
                }
                view = null
                CookieManager.getInstance().removeAllCookies(null)
                WebStorage.getInstance().deleteAllData()
            }
        }
    }

    private val snapshotScript = """
        (() => {
            if (location.protocol !== 'https:') return null;
            const states = [];
            let remaining = 4 * 1024 * 1024;
            for (const script of document.querySelectorAll('script[type="application/json"], script[data-sjs]')) {
                const data = script.textContent;
                if (data.length > remaining || !/image_versions2|video_versions|carousel_media|display_url|video_url/.test(data)) continue;
                states.push(data);
                remaining -= data.length;
            }
            return JSON.stringify({page: location.href, title: document.title, states});
        })()
    """.trimIndent()
}
