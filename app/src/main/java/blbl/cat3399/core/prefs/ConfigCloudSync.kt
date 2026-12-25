package blbl.cat3399.core.prefs

import blbl.cat3399.core.account.AccountSessionStore
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.net.CookieStore
import blbl.cat3399.core.net.await
import blbl.cat3399.core.net.ipv4OnlyDns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

object ConfigCloudSync {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    // Isolated client with NO Bilibili Origin/Referer headers and NO shared Bilibili CookieJar.
    private val isolatedOkHttpLazy =
        lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
            OkHttpClient.Builder()
                .cookieJar(CookieJar.NO_COOKIES)
                .dns(ipv4OnlyDns { runCatching { BiliClient.prefs.ipv4OnlyEnabled }.getOrDefault(false) })
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .build()
        }

    private val isolatedOkHttp: OkHttpClient
        get() = isolatedOkHttpLazy.value

    fun evictConnections() {
        if (!isolatedOkHttpLazy.isInitialized()) return
        runCatching { isolatedOkHttp.connectionPool.evictAll() }
    }

    data class SyncResult(
        val bytes: Int,
        val endpointLabel: String,
        val includedCredentials: Boolean,
    )

    data class DownloadedBackup(
        val parsed: AppConfigBackup.ParsedBackup,
        val endpointLabel: String,
    )

    internal fun buildSelfHostedUrl(
        serverBaseUrl: String,
        profile: String,
    ): String {
        val base =
            AppPrefs.normalizeUpdateServerBaseUrl(serverBaseUrl)
                ?: throw IllegalArgumentException("请先在关于应用中配置有效的服务器地址")
        val safeProfile = AppPrefs.normalizeCloudSyncProfile(profile)
        val encoded = URLEncoder.encode(safeProfile, "UTF-8")
        return "$base/api/v1/sync/config?profile=$encoded"
    }

    internal fun buildWebDavFileUrl(
        webDavBaseUrl: String,
        profile: String,
    ): String {
        val trimmed = webDavBaseUrl.trim()
        val parsed =
            trimmed.toHttpUrlOrNull()
                ?.takeIf { it.scheme.equals("http", ignoreCase = true) || it.scheme.equals("https", ignoreCase = true) }
                ?: throw IllegalArgumentException("请输入有效的 WebDAV 地址（http:// 或 https://）")
        val lastSeg = parsed.pathSegments.lastOrNull().orEmpty()
        if (lastSeg.endsWith(".json", ignoreCase = true)) {
            return parsed.toString()
        }
        val safeProfile = AppPrefs.normalizeCloudSyncProfile(profile)
        val fileName = "bzbz-config-$safeProfile.json"
        val builder = parsed.newBuilder()
        if (lastSeg.isEmpty() && parsed.pathSegments.size > 1) {
            builder.removePathSegment(parsed.pathSegments.lastIndex)
        }
        return builder.addPathSegment(fileName).build().toString()
    }

    suspend fun uploadCurrentConfig(
        prefs: AppPrefs = BiliClient.prefs,
        cookies: CookieStore = BiliClient.cookies,
        accounts: AccountSessionStore = BiliClient.accounts,
        okHttpClient: OkHttpClient = isolatedOkHttp,
    ): SyncResult =
        withContext(Dispatchers.IO) {
            val exportMode =
                if (prefs.cloudSyncIncludeCredentials) {
                    AppConfigBackup.ExportMode.CONFIG_WITH_CREDENTIALS
                } else {
                    AppConfigBackup.ExportMode.CONFIG_ONLY
                }
            val prepared =
                AppConfigBackup.prepareExport(
                    prefs = prefs,
                    cookies = cookies,
                    accounts = accounts,
                    mode = exportMode,
                )
            val payloadBytes = prepared.jsonText.toByteArray(Charsets.UTF_8)
            val (url, label, reqBuilder) =
                buildAuthorizedRequest(
                    mode = prefs.cloudSyncMode,
                    prefs = prefs,
                )

            val request =
                reqBuilder
                    .url(url)
                    .put(payloadBytes.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

            okHttpClient.newCall(request).await().use { resp ->
                if (!resp.isSuccessful) {
                    val detail = resp.body?.string()?.trim()?.take(160).orEmpty()
                    throw IOException(
                        when (resp.code) {
                            401, 403 -> "鉴权失败（HTTP ${resp.code}），请检查同步密码/令牌"
                            else -> "上传失败（HTTP ${resp.code}）${if (detail.isNotBlank()) ": $detail" else ""}"
                        },
                    )
                }
            }
            prefs.cloudSyncLastTimeMs = System.currentTimeMillis()
            SyncResult(
                bytes = payloadBytes.size,
                endpointLabel = label,
                includedCredentials = prefs.cloudSyncIncludeCredentials,
            )
        }

    /**
     * Downloads and validates a remote backup (enforcing [AppConfigBackup.read]'s 4 MiB streaming
     * cap) without applying it yet, so callers can confirm credential overwrite & trigger app reload.
     */
    suspend fun downloadBackup(
        prefs: AppPrefs = BiliClient.prefs,
        okHttpClient: OkHttpClient = isolatedOkHttp,
    ): DownloadedBackup =
        withContext(Dispatchers.IO) {
            val (url, label, reqBuilder) =
                buildAuthorizedRequest(
                    mode = prefs.cloudSyncMode,
                    prefs = prefs,
                )

            val request =
                reqBuilder
                    .url(url)
                    .get()
                    .build()

            val parsed =
                okHttpClient.newCall(request).await().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException(
                            when (resp.code) {
                                401, 403 -> "鉴权失败（HTTP ${resp.code}），请检查同步密码/令牌"
                                404 -> "云端尚未上传该槽位的配置备份"
                                else -> "拉取失败（HTTP ${resp.code}）"
                            },
                        )
                    }
                    val body = resp.body ?: throw IOException("云端返回内容为空")
                    body.byteStream().use { input ->
                        AppConfigBackup.read(input)
                    }
                }
            DownloadedBackup(parsed = parsed, endpointLabel = label)
        }

    private fun buildAuthorizedRequest(
        mode: String,
        prefs: AppPrefs,
    ): Triple<String, String, Request.Builder> {
        val builder = Request.Builder()
        return if (mode == AppPrefs.CLOUD_SYNC_MODE_WEBDAV) {
            val url = buildWebDavFileUrl(prefs.webDavUrl, prefs.cloudSyncProfile)
            if (prefs.webDavUsername.isNotBlank() || prefs.webDavPassword.isNotBlank()) {
                builder.header(
                    "Authorization",
                    Credentials.basic(prefs.webDavUsername, prefs.webDavPassword, Charsets.UTF_8),
                )
            }
            Triple(url, "WebDAV (${prefs.cloudSyncProfile})", builder)
        } else {
            val url = buildSelfHostedUrl(prefs.updateServerBaseUrl, prefs.cloudSyncProfile)
            val token = prefs.cloudSyncToken
            if (token.isBlank()) {
                throw IllegalArgumentException("请先填写自建服务器同步令牌/密码（见服务器 sync_token.txt 或后台密码）")
            }
            if (token.any { it.code < 0x20 || it.code > 0x7E }) {
                throw IllegalArgumentException("同步令牌仅支持 ASCII 可打印字符")
            }
            builder.header("X-Sync-Token", token)
            Triple(url, "自建服务器 (${prefs.cloudSyncProfile})", builder)
        }
    }
}
