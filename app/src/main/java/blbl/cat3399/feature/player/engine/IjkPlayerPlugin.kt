package blbl.cat3399.feature.player.engine

import android.content.Context
import android.os.Build
import tv.danmaku.ijk.media.player.IjkLibLoader

internal object IjkPlayerPlugin {
    private val supportedAbis: Set<String> =
        linkedSetOf(
            "arm64-v8a",
            "armeabi-v7a",
            "x86_64",
            "x86",
        )

    enum class InstallStatus {
        Unsupported,
        Installed,
    }

    fun deviceAbi(): String? {
        return Build.SUPPORTED_ABIS.firstOrNull { supportedAbis.contains(it) }
    }

    fun status(@Suppress("UNUSED_PARAMETER") context: Context, abi: String = deviceAbi().orEmpty()): InstallStatus {
        return if (abi.isBlank()) InstallStatus.Unsupported else InstallStatus.Installed
    }

    fun isInstalled(context: Context, abi: String = deviceAbi().orEmpty()): Boolean {
        return status(context, abi) == InstallStatus.Installed
    }

    fun libLoaderOrNull(context: Context): IjkLibLoader? {
        if (!isInstalled(context)) return null
        return IjkLibLoader { libName ->
            System.loadLibrary(libName)
        }
    }
}
