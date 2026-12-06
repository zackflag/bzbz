package blbl.cat3399.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Looper
import android.widget.ImageView
import androidx.collection.LruCache
import blbl.cat3399.R
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.nio.ByteBuffer
import java.util.WeakHashMap

object ImageLoader {
    private const val TAG = "ImageLoader"
    private const val PLACEHOLDER_COLOR = 0xFF2A2A2A.toInt()
    private const val MAX_BITMAP_DIMENSION_PX = 2048

    private class PlaceholderColorDrawable(color: Int) : ColorDrawable(color)

    private val inFlight = WeakHashMap<ImageView, Job>()
    private val inFlightByUrl = HashMap<String, Deferred<Bitmap?>>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val cache = object : LruCache<String, Bitmap>(maxCacheBytes()) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun loadInto(
        view: ImageView,
        url: String?,
        fallbackUrl: String? = null,
        preferFullResolution: Boolean = false,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            scope.launch {
                loadInto(
                    view = view,
                    url = url,
                    fallbackUrl = fallbackUrl,
                    preferFullResolution = preferFullResolution,
                    onResult = onResult,
                )
            }
            return
        }
        val normalized = normalizeImageUrl(url)

        if (normalized == null) {
            view.setTag(R.id.tag_image_loader_url, null)
            inFlight.remove(view)?.cancel()
            if (view.drawable !is PlaceholderColorDrawable) {
                view.setImageDrawable(PlaceholderColorDrawable(PLACEHOLDER_COLOR))
            }
            return
        }

        val maxDimPx = if (preferFullResolution) MAX_BITMAP_DIMENSION_PX else resolveTargetMaxDimPx(view)
        val cacheKey = cacheKeyFor(normalized, maxDimPx)
        val normalizedFallback = normalizeImageUrl(fallbackUrl)?.takeIf { it != normalized }
        val fallbackCacheKey = normalizedFallback?.let { cacheKeyFor(it, maxDimPx) }

        val lastKey = view.getTag(R.id.tag_image_loader_url) as? String
        if (lastKey == cacheKey) {
            // If we already have a non-placeholder image for the same URL & size, keep it to prevent
            // flicker on rebind (e.g. switching tabs triggers notifyItemRangeChanged).
            val drawable = view.drawable
            if (drawable != null && drawable !is PlaceholderColorDrawable) {
                inFlight.remove(view)?.cancel()
                onResult?.invoke(true)
                return
            }
            // If the same URL is already loading, keep the current placeholder.
            val inFlightJob = inFlight[view]
            if (inFlightJob != null && inFlightJob.isActive) return
        } else {
            view.setTag(R.id.tag_image_loader_url, cacheKey)
            inFlight.remove(view)?.cancel()
        }

        val cached = cache.get(cacheKey) ?: fallbackCacheKey?.let { cache.get(it) }
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            onResult?.invoke(true)
            return
        }

        if (view.drawable !is PlaceholderColorDrawable) {
            view.setImageDrawable(PlaceholderColorDrawable(PLACEHOLDER_COLOR))
        }
        lateinit var job: Job
        job = scope.launch {
            var loaded = false
            var cancelled = false
            try {
                val bmp =
                    fetchOrJoinBitmap(
                        primaryUrl = normalized,
                        fallbackUrl = normalizedFallback,
                        maxDimPx = maxDimPx,
                        cacheKey = cacheKey,
                    )
                if (bmp != null && !bmp.isRecycled) {
                    cache.put(cacheKey, bmp)
                    if ((view.getTag(R.id.tag_image_loader_url) as? String) == cacheKey) {
                        view.setImageBitmap(bmp)
                    }
                    loaded = true
                }
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "load failed url=$normalized fallback=$normalizedFallback", t)
            } finally {
                val currentTagMatches = (view.getTag(R.id.tag_image_loader_url) as? String) == cacheKey
                if (inFlight[view] === job) {
                    inFlight.remove(view)
                }
                if (currentTagMatches && !cancelled) {
                    onResult?.invoke(loaded)
                }
            }
        }
        inFlight[view] = job
    }

    private suspend fun fetchOrJoinBitmap(
        primaryUrl: String,
        fallbackUrl: String?,
        maxDimPx: Int,
        cacheKey: String,
    ): Bitmap? {
        val existing = inFlightByUrl[cacheKey]
        if (existing != null && existing.isActive) {
            return existing.await()
        }
        lateinit var deferred: Deferred<Bitmap?>
        deferred = scope.async {
            try {
                val candidates = listOfNotNull(primaryUrl, fallbackUrl)
                var lastError: Throwable? = null
                for ((idx, candidateUrl) in candidates.withIndex()) {
                    val maxAttempts = if (idx == 0 && fallbackUrl == null) 2 else 1
                    for (attempt in 1..maxAttempts) {
                        try {
                            val bytes = withContext(Dispatchers.IO) { BiliClient.getBytes(candidateUrl, noCookies = true) }
                            val bmp = withContext(Dispatchers.Default) { decodeSampledBitmap(bytes, maxDimPx) }
                            if (bmp != null && !bmp.isRecycled) {
                                return@async bmp
                            }
                            lastError = IOException("decode returned null url=$candidateUrl bytes=${bytes.size}")
                            break
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            lastError = t
                            if (attempt >= maxAttempts || t !is IOException) {
                                break
                            }
                        }
                    }
                }
                if (lastError != null) throw lastError
                null
            } finally {
                if (inFlightByUrl[cacheKey] === deferred) {
                    inFlightByUrl.remove(cacheKey)
                }
            }
        }
        inFlightByUrl[cacheKey] = deferred
        return deferred.await()
    }

    private fun resolveTargetMaxDimPx(view: ImageView): Int {
        val w = view.width
        val h = view.height
        val viewMax = maxOf(w, h)
        return if (viewMax > 0) viewMax.coerceAtMost(MAX_BITMAP_DIMENSION_PX) else MAX_BITMAP_DIMENSION_PX
    }

    internal fun decodeSampledBitmap(bytes: ByteArray, maxDimPx: Int = MAX_BITMAP_DIMENSION_PX): Bitmap? {
        if (bytes.isEmpty()) return null
        val safeMax = maxDimPx.coerceAtLeast(1)
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOpts)
        val outW = boundsOpts.outWidth
        val outH = boundsOpts.outHeight
        if (outW > 0 && outH > 0) {
            var sampleSize = 1
            while ((outW / sampleSize) > safeMax || (outH / sampleSize) > safeMax) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
            if (decoded != null) return decoded
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            return runCatching { decodeWithImageDecoder(bytes, safeMax) }.getOrNull()
        }
        return null
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.P)
    private fun decodeWithImageDecoder(bytes: ByteArray, maxDimPx: Int): Bitmap {
        val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val srcW = info.size.width
            val srcH = info.size.height
            if (srcW > 0 && srcH > 0 && (srcW > maxDimPx || srcH > maxDimPx)) {
                val scale = minOf(maxDimPx.toFloat() / srcW.toFloat(), maxDimPx.toFloat() / srcH.toFloat())
                val targetW = (srcW * scale).toInt().coerceAtLeast(1)
                val targetH = (srcH * scale).toInt().coerceAtLeast(1)
                decoder.setTargetSize(targetW, targetH)
            }
        }
    }

    internal fun cacheKeyFor(normalizedUrl: String, maxDimPx: Int): String = "$normalizedUrl#$maxDimPx"

    internal fun normalizeImageUrl(url: String?): String? {
        val raw = url?.trim().takeIf { !it.isNullOrBlank() } ?: return null
        if (raw.startsWith("//")) return "https:$raw"
        if (!raw.startsWith("http://")) return raw

        val host = raw.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        val isBiliCdn =
            host == "hdslb.com" ||
                host.endsWith(".hdslb.com") ||
                host == "biliimg.com" ||
                host.endsWith(".biliimg.com") ||
                host == "bilibili.com" ||
                host.endsWith(".bilibili.com") ||
                host == "bilivideo.com" ||
                host.endsWith(".bilivideo.com") ||
                host == "bilivideo.cn" ||
                host.endsWith(".bilivideo.cn")
        return if (isBiliCdn) raw.replaceFirst("http://", "https://") else raw
    }

    internal fun computeCacheBytes(maxMemoryBytes: Long): Int {
        val raw = (maxMemoryBytes.coerceAtLeast(0L)) / 16L
        return raw.coerceIn(4L * 1024L * 1024L, 64L * 1024L * 1024L).toInt()
    }

    private fun maxCacheBytes(): Int = computeCacheBytes(Runtime.getRuntime().maxMemory())
}
