package blbl.cat3399.core.update

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import blbl.cat3399.BuildConfig
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.net.await
import blbl.cat3399.core.net.ipv4OnlyDns
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

object ApkUpdater {
    private const val COOLDOWN_MS = 5_000L

    @Volatile
    private var lastStartedAtMs: Long = 0L

    private val okHttpLazy: Lazy<OkHttpClient> =
        lazy {
            OkHttpClient.Builder()
                .dns(ipv4OnlyDns { BiliClient.prefs.ipv4OnlyEnabled })
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .build()
        }

    private val okHttp: OkHttpClient
        get() = okHttpLazy.value

    fun evictConnections() {
        if (okHttpLazy.isInitialized()) okHttp.connectionPool.evictAll()
    }

    sealed class Progress {
        data object Connecting : Progress()

        data class Downloading(
            val downloadedBytes: Long,
            val totalBytes: Long?,
            val bytesPerSecond: Long,
        ) : Progress() {
            val percent: Int? =
                totalBytes?.takeIf { it > 0 }?.let { total ->
                    ((downloadedBytes.toDouble() / total.toDouble()) * 100.0).roundToInt().coerceIn(0, 100)
                }

            val hint: String =
                buildString {
                    if (totalBytes != null && totalBytes > 0) {
                        append("${formatBytes(downloadedBytes)} / ${formatBytes(totalBytes)}")
                    } else {
                        append(formatBytes(downloadedBytes))
                    }
                    if (bytesPerSecond > 0) append("（${formatBytes(bytesPerSecond)}/s）")
                }
        }
    }

    data class RemoteUpdate(
        val id: String = "",
        val versionName: String,
        val versionCode: Int = 0,
        val channel: String = "all",
        val packageName: String = BuildConfig.APPLICATION_ID,
        val changelog: String,
        val apkUrl: String,
        val fileSize: Long = 0L,
        val sha256: String? = null,
        val uploadedAt: String = "",
        val versions: List<RemoteUpdate> = emptyList(),
    ) {
        val displayChangelog: String
            get() {
                val base = changelog.ifBlank { "暂无更新日志" }
                val meta =
                    buildList {
                        if (versionCode > 0) add("versionCode: $versionCode")
                        if (fileSize > 0L) add("大小: ${formatBytes(fileSize)}")
                        if (uploadedAt.isNotBlank()) add("发布时间: $uploadedAt")
                    }.joinToString(" · ")
                return if (meta.isBlank()) base else "$meta\n\n$base"
            }
    }

    fun markStarted(nowMs: Long = System.currentTimeMillis()) {
        lastStartedAtMs = nowMs
    }

    fun cooldownLeftMs(nowMs: Long = System.currentTimeMillis()): Long {
        val last = lastStartedAtMs
        val left = (last + COOLDOWN_MS) - nowMs
        return left.coerceAtLeast(0)
    }

    fun currentChannel(): String = if (BuildConfig.DEBUG) "debug" else "release"

    suspend fun fetchLatestUpdate(
        baseUrl: String = BiliClient.prefs.updateServerBaseUrl,
        channel: String = currentChannel(),
    ): RemoteUpdate {
        val cleanBase = baseUrl.trim().trimEnd('/')
        val apiUrl = "$cleanBase/api/update/latest?channel=$channel"
        return withContext(Dispatchers.IO) {
            var lastError: Throwable? = null
            val maxAttempts = 3
            for (attempt in 1..maxAttempts) {
                ensureActive()
                try {
                    return@withContext fetchLatestUpdateOnce(apiUrl = apiUrl, baseUrl = cleanBase)
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    lastError = t
                    val shouldRetry =
                        attempt < maxAttempts &&
                            (t is IOException || t.message?.startsWith("HTTP 5") == true)
                    if (!shouldRetry) throw t
                    delay(400L * attempt)
                }
            }
            throw lastError ?: IllegalStateException("获取更新信息失败")
        }
    }

    private suspend fun fetchLatestUpdateOnce(apiUrl: String, baseUrl: String): RemoteUpdate {
        val req =
            Request.Builder()
                .url(apiUrl)
                .header("Cache-Control", "no-cache")
                .get()
                .build()
        val call = okHttp.newCall(req)
        val res = call.await()
        res.use { r ->
            check(r.isSuccessful) { "HTTP ${r.code} ${r.message}" }
            val body = r.body ?: error("服务端返回空内容")
            val raw = withContext(Dispatchers.IO) { body.string() }
            return parseServerUpdateResponse(raw, baseUrl = baseUrl)
        }
    }

    internal fun parseServerUpdateResponse(raw: String, baseUrl: String): RemoteUpdate {
        val trimmed = raw.trim()
        check(trimmed.isNotBlank()) { "更新信息为空" }
        return parseServerUpdateJson(JSONObject(trimmed), baseUrl = baseUrl)
    }

    internal fun parseServerUpdateJson(root: JSONObject, baseUrl: String): RemoteUpdate {
        val versionsArr = root.optJSONArray("versions") ?: JSONArray()
        val parsedVersions =
            buildList {
                for (i in 0 until versionsArr.length()) {
                    val obj = versionsArr.optJSONObject(i) ?: continue
                    parseVersionObject(obj, baseUrl = baseUrl)?.let(::add)
                }
            }
        val latestObj = root.optJSONObject("latest")
        val latest = latestObj?.let { parseVersionObject(it, baseUrl = baseUrl) } ?: parsedVersions.firstOrNull()
        check(latest != null) { "服务端暂无可用版本" }
        val allVersions = if (parsedVersions.isNotEmpty()) parsedVersions else listOf(latest)
        return latest.copy(versions = allVersions)
    }

    private fun parseVersionObject(obj: JSONObject, baseUrl: String): RemoteUpdate? {
        val versionName = optCleanString(obj, "versionName")
        if (versionName.isBlank()) return null
        val versionCode = obj.optInt("versionCode", 0).coerceAtLeast(0)
        val apkPath = optCleanString(obj, "apkPath")
        val rawApkUrl = optCleanString(obj, "apkUrl")
        val cleanBase = baseUrl.trim().trimEnd('/')
        val resolvedApkUrl =
            when {
                apkPath.startsWith("/") && cleanBase.isNotBlank() -> "$cleanBase$apkPath"
                rawApkUrl.isNotBlank() -> rawApkUrl
                apkPath.isNotBlank() -> apkPath
                else -> return null
            }
        return RemoteUpdate(
            id = optCleanString(obj, "id"),
            versionName = versionName,
            versionCode = versionCode,
            channel = optCleanString(obj, "channel").ifBlank { "all" },
            packageName = optCleanString(obj, "packageName").ifBlank { BuildConfig.APPLICATION_ID },
            changelog = optCleanString(obj, "changelog"),
            apkUrl = resolvedApkUrl,
            fileSize = obj.optLong("fileSize", 0L).coerceAtLeast(0L),
            sha256 = optCleanString(obj, "sha256").takeIf { it.isNotBlank() },
            uploadedAt = optCleanString(obj, "uploadedAt"),
        )
    }

    private fun optCleanString(obj: JSONObject, key: String): String =
        if (obj.isNull(key)) "" else obj.optString(key, "").trim()

    fun isRemoteNewer(
        remote: RemoteUpdate,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): Boolean {
        return isRemoteNewer(
            remoteVersionCode = remote.versionCode,
            remoteVersionName = remote.versionName,
            currentVersionCode = currentVersionCode,
            currentVersionName = currentVersionName,
        )
    }

    fun isRemoteNewer(
        remoteVersionCode: Int,
        remoteVersionName: String,
        currentVersionCode: Int = BuildConfig.VERSION_CODE,
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): Boolean {
        if (remoteVersionCode > 0 && currentVersionCode > 0 && remoteVersionCode != currentVersionCode) {
            return remoteVersionCode > currentVersionCode
        }
        return isRemoteVersionNameNewer(remoteVersionName, currentVersionName)
    }

    internal fun isRemoteVersionNameNewer(
        remoteVersionName: String,
        currentVersionName: String = BuildConfig.VERSION_NAME,
    ): Boolean {
        val remote = parseVersion(remoteVersionName) ?: return false
        val current = parseVersion(currentVersionName) ?: return remoteVersionName.trim() != currentVersionName.trim()
        val cmp = compareVersion(remote.numbers, current.numbers)
        if (cmp != 0) return cmp > 0
        // Stable release (empty suffix) is newer than a pre-release with the same numeric version.
        if (current.rawSuffix.isNotEmpty() && remote.rawSuffix.isEmpty()) return true
        if (current.rawSuffix.isEmpty() && remote.rawSuffix.isNotEmpty()) return false
        val rSuffix = remote.suffixNumber
        val cSuffix = current.suffixNumber
        if (rSuffix != null && cSuffix != null && rSuffix != cSuffix) {
            return rSuffix > cSuffix
        }
        return remote.rawSuffix.isNotEmpty() &&
            current.rawSuffix.isNotEmpty() &&
            remote.rawSuffix > current.rawSuffix
    }

    suspend fun downloadApkToCache(
        context: Context,
        url: String,
        expectedSha256: String? = null,
        onProgress: (Progress) -> Unit,
    ): File {
        onProgress(Progress.Connecting)
        val appCtx = context.applicationContext

        val (part, target) =
            withContext(Dispatchers.IO) {
                val baseDir =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
                        appCtx.externalCacheDir ?: appCtx.cacheDir
                    } else {
                        appCtx.cacheDir
                    }
                val dir = File(baseDir, "apk_update").apply { mkdirs() }
                val p = File(dir, "update.apk.part")
                val t = File(dir, "update.apk")
                runCatching { p.delete() }
                runCatching { t.delete() }
                p to t
            }

        val req = Request.Builder().url(url).get().build()
        return withContext(Dispatchers.IO) {
            val call = okHttp.newCall(req)
            val cancelHandle =
                coroutineContext[kotlinx.coroutines.Job]?.invokeOnCompletion { cause ->
                    if (cause != null) runCatching { call.cancel() }
                }
            val actualSha256 =
                try {
                    call.await().use { r ->
                        check(r.isSuccessful) { "HTTP ${r.code} ${r.message}" }
                        val body = r.body ?: error("下载响应为空")
                        val total = body.contentLength().takeIf { it > 0 }
                        val digest = MessageDigest.getInstance("SHA-256")
                        body.byteStream().use { input ->
                            FileOutputStream(part).use { output ->
                                val buf = ByteArray(32 * 1024)
                                var downloaded = 0L

                                var lastEmitAtMs = 0L
                                var speedAtMs = System.currentTimeMillis()
                                var speedBytes = 0L
                                var bytesPerSecond = 0L

                                while (true) {
                                    ensureActive()
                                    val read = input.read(buf)
                                    if (read <= 0) break
                                    output.write(buf, 0, read)
                                    digest.update(buf, 0, read)
                                    downloaded += read

                                    speedBytes += read
                                    val nowMs = System.currentTimeMillis()
                                    val speedElapsedMs = nowMs - speedAtMs
                                    if (speedElapsedMs >= 1_000) {
                                        bytesPerSecond = (speedBytes * 1_000L / speedElapsedMs.coerceAtLeast(1)).coerceAtLeast(0)
                                        speedBytes = 0L
                                        speedAtMs = nowMs
                                    }

                                    if (nowMs - lastEmitAtMs >= 200) {
                                        lastEmitAtMs = nowMs
                                        onProgress(Progress.Downloading(downloadedBytes = downloaded, totalBytes = total, bytesPerSecond = bytesPerSecond))
                                    }
                                }
                                output.fd.sync()
                            }
                        }
                        digest.digest().joinToString("") { b -> "%02x".format(Locale.US, b) }
                    }
                } finally {
                    cancelHandle?.dispose()
                }

            check(part.exists() && part.length() > 0) { "下载的 APK 文件为空" }
            val expected = expectedSha256?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotBlank() }
            if (expected != null) {
                check(actualSha256.equals(expected, ignoreCase = true)) {
                    "APK 校验失败（SHA-256 不匹配）"
                }
            }
            verifyArchivePackageName(appCtx, part)
            check(part.renameTo(target)) { "重命名安装包失败" }
            target
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyArchivePackageName(context: Context, apkFile: File) {
        val archiveInfo =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.packageManager.getPackageArchiveInfo(
                    apkFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L),
                )
            } else {
                context.packageManager.getPackageArchiveInfo(apkFile.absolutePath, 0)
            }
        check(archiveInfo != null) { "无法解析安装包，可能文件已损坏" }
        check(archiveInfo.packageName == context.packageName) {
            "安装包包名不匹配（${archiveInfo.packageName} != ${context.packageName}）"
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }
    }

    fun openInstallPermissionSettings(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val intent =
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:${context.packageName}")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        context.startActivity(intent)
    }

    fun installApk(context: Context, apkFile: File) {
        val uri = installUriFor(context, apkFile)
        val intent =
            Intent(Intent.ACTION_VIEW).apply {
                addCategory(Intent.CATEGORY_DEFAULT)
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        grantInstallerReadPermissions(context, intent, uri)
        context.startActivity(intent)
    }

    @SuppressLint("SetWorldReadable")
    private fun installUriFor(context: Context, apkFile: File): Uri {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val authority = "${context.packageName}.fileprovider"
            FileProvider.getUriForFile(context, authority, apkFile)
        } else {
            runCatching {
                apkFile.parentFile?.setExecutable(true, false)
                apkFile.parentFile?.parentFile?.setExecutable(true, false)
                apkFile.setReadable(true, false)
            }
            Uri.fromFile(apkFile)
        }
    }

    @Suppress("DEPRECATION")
    private fun grantInstallerReadPermissions(
        context: Context,
        intent: Intent,
        uri: Uri,
    ) {
        if (uri.scheme != "content") return

        val installers =
            context.packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY,
            )
        for (installer in installers) {
            val packageName = installer.activityInfo?.packageName ?: continue
            context.grantUriPermission(packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    private fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0)
        if (b < 1024) return "${b}B"
        val kb = b / 1024.0
        if (kb < 1024) return String.format(Locale.US, "%.1fKB", kb)
        val mb = kb / 1024.0
        if (mb < 1024) return String.format(Locale.US, "%.1fMB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2fGB", gb)
    }

    private data class ParsedVersion(
        val numbers: List<Int>,
        val rawSuffix: String,
        val suffixNumber: Int?,
    )

    private fun parseVersion(raw: String): ParsedVersion? {
        val cleaned = raw.trim().removePrefix("v").removePrefix("V")
        val digitsOnly =
            cleaned.takeWhile { ch ->
                ch.isDigit() || ch == '.'
            }
        if (digitsOnly.isBlank()) return null
        val parts = digitsOnly.split('.').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        val nums = parts.map { it.toIntOrNull() ?: return null }
        val suffix = cleaned.drop(digitsOnly.length).trim().trimStart('-', '+')
        val suffixDigits = suffix.takeLastWhile { it.isDigit() }.toIntOrNull()
        return ParsedVersion(
            numbers = nums,
            rawSuffix = suffix,
            suffixNumber = suffixDigits,
        )
    }

    private fun compareVersion(a: List<Int>, b: List<Int>): Int {
        val max = maxOf(a.size, b.size)
        for (i in 0 until max) {
            val ai = a.getOrElse(i) { 0 }
            val bi = b.getOrElse(i) { 0 }
            if (ai != bi) return ai.compareTo(bi)
        }
        return 0
    }
}
