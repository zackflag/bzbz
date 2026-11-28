package blbl.cat3399.core.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.ColorDrawable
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

    fun loadInto(view: ImageView, url: String?) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            scope.launch { loadInto(view, url) }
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

        val lastUrl = view.getTag(R.id.tag_image_loader_url) as? String
        if (lastUrl == normalized) {
            // If we already have a non-placeholder image for the same URL, keep it to prevent
            // flicker on rebind (e.g. switching tabs triggers notifyItemRangeChanged).
            val drawable = view.drawable
            if (drawable != null && drawable !is PlaceholderColorDrawable) {
                inFlight.remove(view)?.cancel()
                return
            }
            // If the same URL is already loading, keep the current placeholder.
            val inFlightJob = inFlight[view]
            if (inFlightJob != null && inFlightJob.isActive) return
        } else {
            view.setTag(R.id.tag_image_loader_url, normalized)
            inFlight.remove(view)?.cancel()
        }

        val cached = cache.get(normalized)
        if (cached != null && !cached.isRecycled) {
            view.setImageBitmap(cached)
            return
        }

        if (view.drawable !is PlaceholderColorDrawable) {
            view.setImageDrawable(PlaceholderColorDrawable(PLACEHOLDER_COLOR))
        }
        val maxDimPx = resolveTargetMaxDimPx(view)
        lateinit var job: Job
        job = scope.launch {
            try {
                val bmp = fetchOrJoinBitmap(normalized, maxDimPx)
                if (bmp != null && !bmp.isRecycled) {
                    cache.put(normalized, bmp)
                    if ((view.getTag(R.id.tag_image_loader_url) as? String) == normalized) {
                        view.setImageBitmap(bmp)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                AppLog.w(TAG, "load failed url=$normalized", t)
            } finally {
                if (inFlight[view] === job) {
                    inFlight.remove(view)
                }
            }
        }
        inFlight[view] = job
    }

    private suspend fun fetchOrJoinBitmap(url: String, maxDimPx: Int): Bitmap? {
        val existing = inFlightByUrl[url]
        if (existing != null && existing.isActive) {
            return existing.await()
        }
        lateinit var deferred: Deferred<Bitmap?>
        deferred = scope.async {
            try {
                val bytes = withContext(Dispatchers.IO) { BiliClient.getBytes(url) }
                withContext(Dispatchers.Default) { decodeSampledBitmap(bytes, maxDimPx) }
            } finally {
                if (inFlightByUrl[url] === deferred) {
                    inFlightByUrl.remove(url)
                }
            }
        }
        inFlightByUrl[url] = deferred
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
        if (outW <= 0 || outH <= 0) return null
        var sampleSize = 1
        while ((outW / sampleSize) > safeMax || (outH / sampleSize) > safeMax) {
            sampleSize *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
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

    internal fun computeCacheBytes(maxMemoryBytes: Long): Int {
        val raw = (maxMemoryBytes.coerceAtLeast(0L)) / 16L
        return raw.coerceIn(4L * 1024L * 1024L, 64L * 1024L * 1024L).toInt()
    }

    private fun maxCacheBytes(): Int = computeCacheBytes(Runtime.getRuntime().maxMemory())
}
