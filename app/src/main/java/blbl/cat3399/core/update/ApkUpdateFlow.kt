package blbl.cat3399.core.update

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import blbl.cat3399.BuildConfig
import blbl.cat3399.R
import blbl.cat3399.core.log.AppLog
import blbl.cat3399.core.net.BiliClient
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.popup.AppPopup
import blbl.cat3399.core.ui.popup.PopupAction
import blbl.cat3399.core.ui.popup.PopupActionRole
import blbl.cat3399.core.ui.popup.PopupHandle
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

object ApkUpdateFlow {
    private var activeJob: Job? = null

    fun showUpdatePrompt(
        activity: ComponentActivity,
        update: ApkUpdater.RemoteUpdate,
        onSkipVersion: (() -> Unit)? = null,
        onDismiss: (() -> Unit)? = null,
        onUpdate: (ApkUpdater.RemoteUpdate) -> Unit,
    ): PopupHandle? {
        val versions = update.versions.ifEmpty { listOf(update) }
        var selectedIndex = 0
        var selectedUpdate = versions[selectedIndex]
        var titleView: TextView? = null
        var changelogView: TextView? = null

        fun renderSelectedVersion() {
            selectedUpdate = versions[selectedIndex]
            val titlePrefix = if (selectedIndex == 0) "发现新版本" else "版本"
            titleView?.text = "$titlePrefix ${selectedUpdate.versionName}"
            changelogView?.text = selectedUpdate.displayChangelog
        }

        val actions =
            buildList {
                add(PopupAction(role = PopupActionRole.NEGATIVE, text = "稍后"))
                add(
                    PopupAction(
                        role = PopupActionRole.NEUTRAL,
                        text = "忽略 v${update.versionName.removePrefix("v").removePrefix("V")}",
                    ) {
                        BiliClient.prefs.autoUpdateIgnoredVersionName = update.versionName
                        onSkipVersion?.invoke()
                    },
                )
                if (versions.size > 1) {
                    add(
                        PopupAction(role = PopupActionRole.NEUTRAL, text = "上一版", dismissOnClick = false) {
                            if (selectedIndex >= versions.lastIndex) {
                                AppToast.show(activity, "已经是最早版本")
                            } else {
                                selectedIndex++
                                renderSelectedVersion()
                            }
                        },
                    )
                    add(
                        PopupAction(role = PopupActionRole.NEUTRAL, text = "下一版", dismissOnClick = false) {
                            if (selectedIndex <= 0) {
                                AppToast.show(activity, "已经是最新版本")
                            } else {
                                selectedIndex--
                                renderSelectedVersion()
                            }
                        },
                    )
                }
                add(
                    PopupAction(role = PopupActionRole.POSITIVE, text = "安装所选版本") {
                        onUpdate(selectedUpdate)
                    },
                )
            }

        return AppPopup.custom(
            context = activity,
            title = "发现新版本 ${update.versionName}",
            cancelable = true,
            actions = actions,
            preferredActionRole = PopupActionRole.POSITIVE,
            onModalAttached = { modalRoot ->
                titleView = modalRoot.findViewById(R.id.tv_title)
                renderSelectedVersion()
            },
            onDismiss = onDismiss,
        ) { dialogContext ->
            val scroll =
                ScrollView(dialogContext).apply {
                    isFocusable = false
                    isFocusableInTouchMode = false
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
                }
            val tv =
                LayoutInflater.from(dialogContext)
                    .inflate(R.layout.view_popup_message, scroll, false) as TextView
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            tv.setLineSpacing(2f, 1.05f)
            changelogView = tv
            tv.text = selectedUpdate.displayChangelog
            scroll.addView(tv)
            scroll
        }
    }

    fun startDownloadAndInstall(
        activity: ComponentActivity,
        selectedUpdate: ApkUpdater.RemoteUpdate? = null,
        onResolved: ((latest: ApkUpdater.RemoteUpdate, isNewer: Boolean) -> Unit)? = null,
    ): Job? {
        if (activeJob?.isActive == true) {
            AppToast.show(activity, "正在下载更新…")
            return null
        }

        val now = System.currentTimeMillis()
        val cooldownLeftMs = ApkUpdater.cooldownLeftMs(now)
        if (cooldownLeftMs > 0) {
            AppToast.show(activity, "操作太频繁，请稍后再试（${(cooldownLeftMs / 1000).coerceAtLeast(1)}s）")
            return null
        }

        val popup =
            AppPopup.progress(
                context = activity,
                title = "下载更新",
                status = "检查更新…",
                negativeText = "取消",
                cancelable = false,
                onNegative = { activeJob?.cancel() },
            )

        val job =
            activity.lifecycleScope.launch {
                try {
                    val targetUpdate = selectedUpdate ?: ApkUpdater.fetchLatestUpdate()
                    val isNewer = ApkUpdater.isRemoteNewer(targetUpdate)
                    onResolved?.invoke(targetUpdate, isNewer)
                    if (!isNewer && selectedUpdate == null) {
                        popup?.dismiss()
                        AppToast.show(activity, "已是最新版（当前：${BuildConfig.VERSION_NAME}）")
                        return@launch
                    }

                    popup?.updateStatus("准备下载…（版本：${targetUpdate.versionName}）")
                    popup?.updateProgress(null)

                    ApkUpdater.markStarted(now)
                    val apkFile =
                        ApkUpdater.downloadApkToCache(
                            context = activity,
                            url = targetUpdate.apkUrl,
                            expectedSha256 = targetUpdate.sha256,
                        ) { dlState ->
                            when (dlState) {
                                ApkUpdater.Progress.Connecting -> {
                                    popup?.updateProgress(null)
                                    popup?.updateStatus("连接中…")
                                }

                                is ApkUpdater.Progress.Downloading -> {
                                    val pct = dlState.percent
                                    if (pct != null) {
                                        popup?.updateProgress(pct.coerceIn(0, 100))
                                        popup?.updateStatus("下载中… ${pct.coerceIn(0, 100)}% ${dlState.hint}")
                                    } else {
                                        popup?.updateProgress(null)
                                        popup?.updateStatus("下载中… ${dlState.hint}")
                                    }
                                }
                            }
                        }

                    popup?.updateStatus("准备安装…")
                    popup?.updateProgress(null)
                    popup?.dismiss()
                    if (activity.isFinishing || activity.isDestroyed) return@launch
                    launchInstallerOrPromptPermission(activity, apkFile)
                } catch (_: CancellationException) {
                    popup?.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AppToast.show(activity, "已取消更新")
                    }
                } catch (t: Throwable) {
                    AppLog.w("Update", "update failed: ${t.message}", t)
                    popup?.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed) {
                        AppToast.showLong(activity, "更新失败：${t.message ?: "未知错误"}")
                    }
                } finally {
                    if (activeJob === this.coroutineContext[Job]) {
                        activeJob = null
                    }
                }
            }
        activeJob = job
        return job
    }

    private fun launchInstallerOrPromptPermission(
        activity: ComponentActivity,
        apkFile: File,
    ) {
        if (!ApkUpdater.canRequestPackageInstalls(activity)) {
            AppPopup.confirm(
                context = activity,
                title = "需要安装权限",
                message = "新版本 APK 已下载并校验完成。请在系统设置中允许「bzbz」安装未知应用，授权后返回再试。",
                positiveText = "去授权",
                negativeText = "已下载",
                cancelable = true,
                onPositive = {
                    runCatching { ApkUpdater.openInstallPermissionSettings(activity) }
                        .onFailure { AppToast.show(activity, "无法打开系统设置") }
                },
            )
            return
        }
        ApkUpdater.installApk(activity, apkFile)
    }
}
