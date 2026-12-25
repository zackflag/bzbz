package blbl.cat3399.core.emote

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.collection.LruCache
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object EmoteBitmapLoader {
    private const val TAG = "EmoteBitmapLoader"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val lock = Any()

    private val cache =
        object : LruCache<String, Bitmap>(maxCacheBytes()) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }

    private val inFlight: ConcurrentHashMap<String, Job> = ConcurrentHashMap()
    private val waiters: ConcurrentHashMap<String, MutableList<(Bitmap?) -> Unit>> = ConcurrentHashMap()

    fun getCached(url: String): Bitmap? {
        val normalized = normalizeImageUrl(url) ?: return null
        if (normalized.isBlank()) return null
        synchronized(lock) {
            return cache.get(normalized)?.takeIf { !it.isRecycled }
        }
    }

    fun prefetch(url: String?) {
        val normalized = normalizeImageUrl(url) ?: return
        load(normalized) { /* no-op */ }
    }

    fun load(url: String, onResult: (Bitmap?) -> Unit) {
        val normalized = normalizeImageUrl(url)
        if (normalized == null || normalized.isBlank()) {
            onResult(null)
            return
        }

        // Single lock acquisition covers both cache check and waiter registration (no TOCTOU),
        // and invokes callbacks outside the lock.
        val cachedHit: Bitmap?
        synchronized(lock) {
            val cached = cache.get(normalized)?.takeIf { !it.isRecycled }
            if (cached != null) {
                cachedHit = cached
            } else {
                cachedHit = null
                val list = waiters[normalized]
                if (list != null) {
                    list.add(onResult)
                } else {
                    waiters[normalized] = mutableListOf(onResult)
                }

                if (inFlight[normalized]?.isActive != true) {
                    val job =
                        scope.launch {
                            val bmp =
                                try {
                                    val bytes = withContext(Dispatchers.IO) { BiliClient.getImageBytes(normalized) }
                                    withContext(Dispatchers.Default) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (t: Throwable) {
                                    AppLog.w(TAG, "load failed url=$normalized", t)
                                    null
                                }

                            if (bmp != null) {
                                synchronized(lock) {
                                    cache.put(normalized, bmp)
                                }
                            }

                            val callbacks =
                                synchronized(lock) {
                                    val out = waiters.remove(normalized).orEmpty().toList()
                                    inFlight.remove(normalized)
                                    out
                                }
                            callbacks.forEach { cb ->
                                runCatching { cb(bmp) }
                            }
                        }
                    inFlight[normalized] = job
                }
            }
        }
        if (cachedHit != null) {
            onResult(cachedHit)
        }
    }

    private fun normalizeImageUrl(url: String?): String? {
        val raw = url?.trim().takeIf { !it.isNullOrBlank() } ?: return null
        if (raw.startsWith("//")) return "https:$raw"
        if (!raw.startsWith("http://")) return raw

        val host = raw.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        val isBiliCdn =
            host == "hdslb.com" ||
                host.endsWith(".hdslb.com") ||
                host == "bilibili.com" ||
                host.endsWith(".bilibili.com") ||
                host == "bilivideo.com" ||
                host.endsWith(".bilivideo.com") ||
                host == "bilivideo.cn" ||
                host.endsWith(".bilivideo.cn")
        return if (isBiliCdn) raw.replaceFirst("http://", "https://") else raw
    }

    private fun maxCacheBytes(): Int {
        val raw = Runtime.getRuntime().maxMemory().coerceAtLeast(0L) / 32L
        return raw.coerceIn(2L * 1024L * 1024L, 16L * 1024L * 1024L).toInt()
    }
}
