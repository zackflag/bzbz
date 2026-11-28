package blbl.cat3399.feature.player.engine

import android.os.Build
import blbl.cat3399.core.ui.AppToast
import blbl.cat3399.core.ui.BaseActivity

internal object IjkPlayerPluginUi {
    fun ensureInstalled(activity: BaseActivity, onInstalled: () -> Unit) {
        if (IjkPlayerPlugin.isInstalled(activity)) {
            onInstalled()
            return
        }
        AppToast.showLong(activity, "当前设备不支持 IjkPlayer（ABI=${Build.SUPPORTED_ABIS.joinToString()}）")
    }
}
