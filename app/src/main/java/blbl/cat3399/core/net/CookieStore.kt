package blbl.cat3399.core.net

import android.content.Context
import android.content.SharedPreferences
import blbl.cat3399.core.log.AppLog
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

class CookieStore(
    context: Context,
) : CookieJar {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("blbl_cookie_store", Context.MODE_PRIVATE)

    private val lock = Any()
    private val store: ConcurrentHashMap<String, MutableList<Cookie>> = ConcurrentHashMap()

    init {
        loadFromDisk()
    }

    override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(lock) {
            for (cookie in cookies) {
                upsertLocked(cookie)
            }
            persistToDiskLocked()
        }
        AppLog.d("CookieStore", "saveFromResponse host=${url.host} +${cookies.size}")
    }

    override fun loadForRequest(url: HttpUrl): List<Cookie> {
        val list =
            synchronized(lock) {
                val now = System.currentTimeMillis()
                store.values.flatten().filter { it.expiresAt >= now && it.matches(url) }
            }
        if (list.isNotEmpty()) AppLog.v("CookieStore", "loadForRequest host=${url.host} cookies=${list.size}")
        return list
    }

    fun cookieHeaderFor(url: String): String? {
        val httpUrl = runCatching { url.toHttpUrl() }.getOrNull() ?: return null
        return cookieHeaderFor(httpUrl)
    }

    fun cookieHeaderFor(url: HttpUrl): String? {
        val cookies = loadForRequest(url).toMutableList()
        if (cookies.isEmpty()) return null
        cookies.sortWith(
            compareByDescending<Cookie> { it.path.length }
                .thenBy { it.name },
        )
        return cookies.joinToString("; ") { "${it.name}=${it.value}" }
    }

    fun hasSessData(): Boolean {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            return store.values.flatten().any { it.name == "SESSDATA" && it.expiresAt >= now }
        }
    }

    fun getCookieValue(name: String): String? {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            return store.values.flatten().firstOrNull { it.name == name && it.expiresAt >= now }?.value
        }
    }

    fun getCookie(name: String): Cookie? {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            return store.values.flatten().firstOrNull { it.name == name && it.expiresAt >= now }
        }
    }

    fun upsert(cookie: Cookie) {
        synchronized(lock) {
            upsertLocked(cookie)
            persistToDiskLocked()
        }
    }

    fun upsertAll(cookies: List<Cookie>) {
        if (cookies.isEmpty()) return
        synchronized(lock) {
            for (cookie in cookies) {
                upsertLocked(cookie)
            }
            persistToDiskLocked()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            store.clear()
            prefs.edit().clear().apply()
        }
    }

    fun clearSessionCookiesKeepNames(keepNames: Set<String>) {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            val preserved =
                store.values
                    .flatten()
                    .filter { it.name in keepNames && it.expiresAt >= now }
            store.clear()
            for (cookie in preserved) {
                upsertLocked(cookie)
            }
            persistToDiskLocked()
        }
    }

    fun exportSnapshotJson(includeExpired: Boolean = false): JSONObject {
        synchronized(lock) {
            return buildJsonRootLocked(includeExpired = includeExpired)
        }
    }

    fun replaceAllFromJson(
        root: JSONObject,
        sync: Boolean = false,
    ) {
        synchronized(lock) {
            val parsed = parseJsonRoot(root)
            store.clear()
            store.putAll(parsed)
            persistToDiskLocked(sync = sync)
        }
    }

    private fun upsertLocked(cookie: Cookie) {
        val key = cookie.domain
        val list = (store[key] ?: mutableListOf()).toMutableList()
        list.removeAll { it.name == cookie.name && it.domain == cookie.domain && it.path == cookie.path }
        list.add(cookie)
        store[key] = list
    }

    private fun persistToDiskLocked(sync: Boolean = false) {
        val editor = prefs.edit().putString("cookies", buildJsonRootLocked(includeExpired = false).toString())
        if (sync) {
            check(editor.commit()) { "保存 Cookie 失败" }
        } else {
            editor.apply()
        }
    }

    private fun loadFromDisk() {
        val raw = prefs.getString("cookies", null) ?: return
        runCatching {
            val root = JSONObject(raw)
            synchronized(lock) {
                store.clear()
                store.putAll(parseJsonRoot(root))
                AppLog.i("CookieStore", "loadFromDisk hosts=${store.size}")
            }
        }.onFailure {
            AppLog.w("CookieStore", "loadFromDisk failed; clearing", it)
            synchronized(lock) {
                store.clear()
                prefs.edit().clear().apply()
            }
        }
    }

    private fun buildJsonRootLocked(includeExpired: Boolean): JSONObject {
        val now = System.currentTimeMillis()
        val root = JSONObject()
        for ((host, cookies) in store.entries) {
            val arr = JSONArray()
            cookies.forEach { cookie ->
                if (!includeExpired && cookie.expiresAt <= now) return@forEach
                val obj = JSONObject()
                obj.put("name", cookie.name)
                obj.put("value", cookie.value)
                obj.put("domain", cookie.domain)
                obj.put("path", cookie.path)
                obj.put("expiresAt", cookie.expiresAt)
                obj.put("secure", cookie.secure)
                obj.put("httpOnly", cookie.httpOnly)
                obj.put("hostOnly", cookie.hostOnly)
                obj.put("persistent", cookie.persistent)
                arr.put(obj)
            }
            if (arr.length() > 0) root.put(host, arr)
        }
        return root
    }

    private fun parseJsonRoot(root: JSONObject): ConcurrentHashMap<String, MutableList<Cookie>> {
        val now = System.currentTimeMillis()
        val parsed = ConcurrentHashMap<String, MutableList<Cookie>>()
        val it = root.keys()
        while (it.hasNext()) {
            val domain = it.next()
            val arr = root.optJSONArray(domain) ?: continue
            val list = mutableListOf<Cookie>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                runCatching {
                    val name = obj.optString("name", "").trim()
                    val value = obj.optString("value", "")
                    if (name.isBlank()) return@runCatching
                    val expiresAt = obj.optLong("expiresAt", 0L)
                    if (expiresAt <= 0L || expiresAt <= now) return@runCatching

                    val builder = Cookie.Builder()
                        .name(name)
                        .value(value)
                        .path(obj.optString("path", "/"))
                        .expiresAt(expiresAt)

                    val cookieDomain = obj.optString("domain", domain)
                    if (obj.optBoolean("hostOnly", false)) builder.hostOnlyDomain(cookieDomain) else builder.domain(cookieDomain)
                    if (obj.optBoolean("secure", false)) builder.secure()
                    if (obj.optBoolean("httpOnly", false)) builder.httpOnly()
                    list.add(builder.build())
                }
            }
            if (list.isNotEmpty()) parsed[domain] = list
        }
        return parsed
    }
}
