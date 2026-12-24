package blbl.cat3399.core.prefs

import blbl.cat3399.core.account.AccountSessionStore
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.net.CookieStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

object ConfigCloudSync {
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

    data class SyncResult(
        val bytes: Int,
        val endpointLabel: String,
        val includedCredentials: Boolean,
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
        if (!(trimmed.startsWith("http://") || trimmed.startsWith("https://"))) {
            throw IllegalArgumentException("请输入有效的 WebDAV 地址（http:// 或 https://）")
        }
        if (trimmed.endsWith(".json", ignoreCase = true)) {
            return trimmed
        }
        val safeProfile = AppPrefs.normalizeCloudSyncProfile(profile)
        return "${trimmed.trimEnd('/')}/bzbz-config-$safeProfile.json"
    }

    suspend fun uploadCurrentConfig(
        prefs: AppPrefs = BiliClient.prefs,
        cookies: CookieStore = BiliClient.cookies,
        accounts: AccountSessionStore = BiliClient.accounts,
        okHttpClient: OkHttpClient = BiliClient.apiOkHttp,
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
            val mode = prefs.cloudSyncMode
            val (url, label, reqBuilder) =
                buildAuthorizedRequest(
                    mode = mode,
                    prefs = prefs,
                )

            val request =
                reqBuilder
                    .url(url)
                    .put(payloadBytes.toRequestBody(JSON_MEDIA_TYPE))
                    .build()

            okHttpClient.newCall(request).execute().use { resp ->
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

    suspend fun downloadAndApplyConfig(
        prefs: AppPrefs = BiliClient.prefs,
        cookies: CookieStore = BiliClient.cookies,
        accounts: AccountSessionStore = BiliClient.accounts,
        okHttpClient: OkHttpClient = BiliClient.apiOkHttp,
    ): SyncResult =
        withContext(Dispatchers.IO) {
            val mode = prefs.cloudSyncMode
            val (url, label, reqBuilder) =
                buildAuthorizedRequest(
                    mode = mode,
                    prefs = prefs,
                )

            val request =
                reqBuilder
                    .url(url)
                    .get()
                    .build()

            val rawJson =
                okHttpClient.newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException(
                            when (resp.code) {
                                401, 403 -> "鉴权失败（HTTP ${resp.code}），请检查同步密码/令牌"
                                404 -> "云端尚未上传该槽位的配置备份"
                                else -> "拉取失败（HTTP ${resp.code}）"
                            },
                        )
                    }
                    resp.body?.string()?.removePrefix("\uFEFF")
                        ?: throw IOException("云端返回内容为空")
                }

            val parsed = AppConfigBackup.parse(rawJson)
            AppConfigBackup.apply(
                parsed = parsed,
                prefs = prefs,
                cookies = cookies,
                accounts = accounts,
            )
            prefs.cloudSyncLastTimeMs = System.currentTimeMillis()
            SyncResult(
                bytes = rawJson.toByteArray(Charsets.UTF_8).size,
                endpointLabel = label,
                includedCredentials = parsed.includesCredentials,
            )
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
                throw IllegalArgumentException("请先填写自建服务器同步密码/令牌（与管理后台密码一致）")
            }
            builder.header("X-Sync-Token", token)
            Triple(url, "自建服务器 (${prefs.cloudSyncProfile})", builder)
        }
    }
}
