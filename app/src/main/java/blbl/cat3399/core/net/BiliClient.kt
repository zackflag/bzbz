package blbl.cat3399.core.net

import android.content.Context
import blbl.cat3399.core.account.AccountSessionStore
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.prefs.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

object BiliClient {
    private const val TAG = "BiliClient"
    private const val BASE = "https://api.bilibili.com"
    private const val HDR_SKIP_ORIGIN = "X-Blbl-Skip-Origin"
    private const val LOG_HTTP_REQUESTS = false
    internal const val APP_CDN_USER_AGENT = "Bilibili Freedoooooom/MarkII"

    lateinit var prefs: AppPrefs
        private set
    lateinit var accounts: AccountSessionStore
        private set
    lateinit var cookies: CookieStore
        private set
    lateinit var apiOkHttp: OkHttpClient
        private set

    private lateinit var apiOkHttpNoCookies: OkHttpClient

    lateinit var cdnOkHttp: OkHttpClient
        private set

    private lateinit var cdnOkHttpNoCookies: OkHttpClient

    lateinit var appCdnOkHttp: OkHttpClient
        private set

    lateinit var imageOkHttp: OkHttpClient
        private set

    data class StringResponse(
        val code: Int,
        val message: String,
        val body: String,
    ) {
        val isSuccessful: Boolean
            get() = code in 200..299
    }

    @Volatile
    private var wbiKeys: WbiSigner.Keys? = null
    private val wbiMutex = Mutex()

    fun init(context: Context) {
        prefs = AppPrefs(context.applicationContext)
        accounts = AccountSessionStore(context.applicationContext)
        cookies = CookieStore(context.applicationContext)
        val dns = ipv4OnlyDns { prefs.ipv4OnlyEnabled }
        val baseClient = OkHttpClient.Builder()
            .cookieJar(cookies)
            .dns(dns)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build()

        apiOkHttp = baseClient.newBuilder()
            .addInterceptor { chain ->
                val ua = prefs.userAgent
                val original = chain.request()
                val builder = original.newBuilder()
                if (original.header("User-Agent").isNullOrBlank()) builder.header("User-Agent", ua)
                if (original.header("Referer").isNullOrBlank()) builder.header("Referer", "https://www.bilibili.com/")
                val skipOrigin = original.header(HDR_SKIP_ORIGIN) == "1"
                if (skipOrigin) builder.removeHeader(HDR_SKIP_ORIGIN)
                if (!skipOrigin && original.header("Origin").isNullOrBlank()) builder.header("Origin", "https://www.bilibili.com")
                val req = builder.build()
                val start = System.nanoTime()
                val res = chain.proceed(req)
                val costMs = (System.nanoTime() - start) / 1_000_000
                if (LOG_HTTP_REQUESTS) {
                    AppLog.d(TAG, "${req.method} ${req.url.host}${req.url.encodedPath} -> ${res.code} (${costMs}ms)")
                }
                res
            }
            .build()

        apiOkHttpNoCookies = apiOkHttp.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

        val mediaPool = ConnectionPool(12, 5, TimeUnit.MINUTES)
        val mediaDispatcher =
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }

        cdnOkHttp = baseClient.newBuilder()
            .connectionPool(mediaPool)
            .dispatcher(mediaDispatcher)
            .addInterceptor { chain ->
                val ua = prefs.userAgent
                val original = chain.request()
                val builder = original.newBuilder()
                if (original.header("User-Agent").isNullOrBlank()) builder.header("User-Agent", ua)
                if (original.header("Referer").isNullOrBlank()) builder.header("Referer", "https://www.bilibili.com/")
                // CDN/媒体请求通常不需要 Origin；某些 CDN 反而会因 Origin 触发 403。
                val req = builder.build()
                val start = System.nanoTime()
                val res = chain.proceed(req)
                val costMs = (System.nanoTime() - start) / 1_000_000
                if (LOG_HTTP_REQUESTS) {
                    AppLog.d(TAG, "CDN ${req.method} ${req.url.host}${req.url.encodedPath} -> ${res.code} (${costMs}ms)")
                }
                res
            }
            .build()

        cdnOkHttpNoCookies = cdnOkHttp.newBuilder().cookieJar(CookieJar.NO_COOKIES).build()

        // Isolate image/cover/emote/shot traffic on its own Dispatcher, ConnectionPool, and disk Cache
        // so fast TV list scrolling never starves ExoPlayer DASH media streams.
        val imagePool = ConnectionPool(16, 5, TimeUnit.MINUTES)
        val imageDispatcher =
            Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 16
            }
        val imageCacheDir = File(context.applicationContext.cacheDir, "image_http_cache")
        val imageCache = runCatching { Cache(imageCacheDir, 32L * 1024L * 1024L) }.getOrNull()
        imageOkHttp = baseClient.newBuilder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectionPool(imagePool)
            .dispatcher(imageDispatcher)
            .apply { if (imageCache != null) cache(imageCache) }
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .addInterceptor { chain ->
                val ua = prefs.userAgent
                val original = chain.request()
                val builder = original.newBuilder()
                if (original.header("User-Agent").isNullOrBlank()) builder.header("User-Agent", ua)
                if (original.header("Referer").isNullOrBlank()) builder.header("Referer", "https://www.bilibili.com/")
                chain.proceed(builder.build())
            }
            .build()

        appCdnOkHttp = baseClient.newBuilder()
            .connectionPool(mediaPool)
            .dispatcher(mediaDispatcher)
            .cookieJar(CookieJar.NO_COOKIES)
            .protocols(listOf(Protocol.HTTP_1_1))
            .addInterceptor { chain ->
                val original = chain.request()
                val req =
                    original
                        .newBuilder()
                        .header("User-Agent", APP_CDN_USER_AGENT)
                        .header("Accept-Encoding", "identity")
                        .header("Connection", "Keep-Alive")
                        .build()
                val start = System.nanoTime()
                val res = chain.proceed(req)
                val costMs = (System.nanoTime() - start) / 1_000_000
                if (LOG_HTTP_REQUESTS) {
                    AppLog.d(TAG, "APP CDN ${req.method} ${req.url.host}${req.url.encodedPath} -> ${res.code} (${costMs}ms)")
                }
                res
            }
            .build()

        AppLog.i(TAG, "init ua=${prefs.userAgent.take(48)} cookiesSess=${cookies.hasSessData()}")
    }

    fun clearLoginSession() {
        accounts.clearAllAccountsAndCurrentSession(appPrefs = prefs, cookies = cookies)
    }

    fun clearWbiKeys() {
        wbiKeys = null
    }

    private fun isImageCdnHost(host: String): Boolean {
        val normalized = host.lowercase(java.util.Locale.US)
        return normalized == "hdslb.com" ||
            normalized.endsWith(".hdslb.com") ||
            normalized == "biliimg.com" ||
            normalized.endsWith(".biliimg.com")
    }

    private fun isCdnHost(host: String): Boolean {
        val normalized = host.lowercase(java.util.Locale.US)
        return isImageCdnHost(normalized) ||
            normalized == "bilivideo.com" ||
            normalized.endsWith(".bilivideo.com") ||
            normalized == "bilivideo.cn" ||
            normalized.endsWith(".bilivideo.cn")
    }

    private fun clientFor(url: String, noCookies: Boolean = false): OkHttpClient {
        val host = runCatching { url.toHttpUrl().host }.getOrNull().orEmpty()
        return if (isCdnHost(host)) {
            if (noCookies && isImageCdnHost(host)) {
                imageOkHttp
            } else if (noCookies) {
                cdnOkHttpNoCookies
            } else {
                cdnOkHttp
            }
        } else {
            if (noCookies) apiOkHttpNoCookies else apiOkHttp
        }
    }

    suspend fun requestString(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: RequestBody? = null,
        noCookies: Boolean = false,
    ): String {
        val res = requestStringResponse(url = url, method = method, headers = headers, body = body, noCookies = noCookies)
        if (!res.isSuccessful) throw IOException("HTTP ${res.code} ${res.message} body=${res.body.take(200)}")
        return res.body
    }

    suspend fun requestStringResponse(
        url: String,
        method: String = "GET",
        headers: Map<String, String> = emptyMap(),
        body: RequestBody? = null,
        noCookies: Boolean = false,
    ): StringResponse {
        val reqBuilder = Request.Builder().url(url)
        for ((k, v) in headers) reqBuilder.header(k, v)
        when (method.uppercase()) {
            "GET" -> reqBuilder.get()
            "POST" -> reqBuilder.post(body ?: ByteArray(0).toRequestBody(null))
            else -> error("Unsupported method: $method")
        }
        val res = clientFor(url, noCookies = noCookies).newCall(reqBuilder.build()).await()
        res.use { r ->
            val raw = withContext(Dispatchers.IO) { r.body?.string() ?: "" }
            return StringResponse(code = r.code, message = r.message, body = raw)
        }
    }

    suspend fun getJson(url: String, headers: Map<String, String> = emptyMap(), noCookies: Boolean = false): JSONObject {
        val body = requestString(url, method = "GET", headers = headers, noCookies = noCookies)
        return withContext(Dispatchers.Default) { JSONObject(body) }
    }

    suspend fun postFormJson(
        url: String,
        form: Map<String, String>,
        headers: Map<String, String> = emptyMap(),
        noCookies: Boolean = false,
    ): JSONObject {
        val builder = FormBody.Builder()
        for ((k, v) in form) builder.add(k, v)
        val body = requestString(url, method = "POST", headers = headers, body = builder.build(), noCookies = noCookies)
        return withContext(Dispatchers.Default) { JSONObject(body) }
    }

    suspend fun getBytes(url: String, headers: Map<String, String> = emptyMap(), noCookies: Boolean = false): ByteArray {
        val reqBuilder = Request.Builder().url(url)
        for ((k, v) in headers) reqBuilder.header(k, v)
        val res = clientFor(url, noCookies = noCookies).newCall(reqBuilder.build()).await()
        res.use { r ->
            val bytes = withContext(Dispatchers.IO) { r.body?.bytes() ?: ByteArray(0) }
            if (!r.isSuccessful) {
                // Only treat HTTP 304 with non-empty body as usable cache content; reject 4xx/5xx error pages.
                if (r.code == 304 && bytes.isNotEmpty()) return bytes
                throw IOException("HTTP ${r.code} ${r.message}")
            }
            return bytes
        }
    }

    suspend fun getImageBytes(url: String): ByteArray {
        val req = Request.Builder().url(url).get().build()
        val res = imageOkHttp.newCall(req).await()
        res.use { r ->
            val bytes = withContext(Dispatchers.IO) { r.body?.bytes() ?: ByteArray(0) }
            if (!r.isSuccessful) {
                if (r.code == 304 && bytes.isNotEmpty()) return bytes
                throw IOException("HTTP ${r.code} ${r.message}")
            }
            return bytes
        }
    }

    suspend fun ensureWbiKeys(): WbiSigner.Keys {
        val nowSec = System.currentTimeMillis() / 1000
        val cached = wbiKeys
        if (cached != null && nowSec - cached.fetchedAtEpochSec < 12 * 60 * 60) return cached

        return wbiMutex.withLock {
            val innerNowSec = System.currentTimeMillis() / 1000
            val innerCached = wbiKeys
            if (innerCached != null && innerNowSec - innerCached.fetchedAtEpochSec < 12 * 60 * 60) {
                return@withLock innerCached
            }

            val url = "$BASE/x/web-interface/nav"
            val json = getJson(url)
            val data = json.optJSONObject("data") ?: JSONObject()
            val wbi = data.optJSONObject("wbi_img") ?: JSONObject()
            val imgUrl = wbi.optString("img_url", "")
            val subUrl = wbi.optString("sub_url", "")
            val imgKey = imgUrl.substringAfterLast('/').substringBefore('.').trim()
            val subKey = subUrl.substringAfterLast('/').substringBefore('.').trim()
            if (imgKey.isBlank() || subKey.isBlank()) {
                throw IOException("empty wbi keys")
            }
            val keys = WbiSigner.Keys(imgKey = imgKey, subKey = subKey, fetchedAtEpochSec = innerNowSec)
            wbiKeys = keys
            AppLog.i(TAG, "ensureWbiKeys imgKey=${imgKey.take(6)} subKey=${subKey.take(6)} isLogin=${data.optBoolean("isLogin")}")
            keys
        }
    }

    fun withQuery(url: String, params: Map<String, String>): String {
        val httpUrl = url.toHttpUrl().newBuilder()
        for ((k, v) in params) httpUrl.addQueryParameter(k, v)
        return httpUrl.build().toString()
    }

    fun signedWbiUrl(path: String, params: Map<String, String>, keys: WbiSigner.Keys, nowEpochSec: Long = System.currentTimeMillis() / 1000): String {
        val base = "$BASE$path"
        val signed = WbiSigner.signQuery(params, keys, nowEpochSec)
        return withQuery(base, signed)
    }

    fun signedWbiUrlAbsolute(url: String, params: Map<String, String>, keys: WbiSigner.Keys, nowEpochSec: Long = System.currentTimeMillis() / 1000): String {
        val signed = WbiSigner.signQuery(params, keys, nowEpochSec)
        return withQuery(url, signed)
    }
}
