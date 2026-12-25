package blbl.cat3399.feature.player

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import blbl.cat3399.R
import blbl.cat3399.core.log.AppLog

/**
 * Lightweight foreground service keeping audio playback alive while the user leaves
 * [PlayerActivity] with "后台听视频" enabled.
 */
class PlaybackAudioService : Service() {
    @Volatile
    private var foregroundStarted: Boolean = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        synchronized(stateLock) {
            activeInstance = this
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val epoch = intent?.getLongExtra(EXTRA_EPOCH, 0L) ?: 0L
        val title = intent?.getStringExtra(EXTRA_TITLE)?.trim().takeUnless { it.isNullOrBlank() } ?: "bzbz 正在播放"
        val bvid = intent?.getStringExtra(EXTRA_BVID).orEmpty()
        val cid = intent?.getLongExtra(EXTRA_CID, -1L) ?: -1L
        val aid = intent?.getLongExtra(EXTRA_AID, -1L) ?: -1L
        val epId = intent?.getLongExtra(EXTRA_EP_ID, -1L) ?: -1L

        // On Android 8+, a service started via startForegroundService() MUST call startForeground()
        // before stopping itself; otherwise Android throws RemoteServiceException.
        val notification = buildNotification(title = title, bvid = bvid, cid = cid, aid = aid, epId = epId)
        val startedOk = promoteToForeground(notification)

        val shouldStopNow =
            synchronized(stateLock) {
                if (epoch > 0L && inFlightStarts > 0) {
                    inFlightStarts--
                }
                val isStaleStart = epoch > 0L && epoch <= stoppedUpToEpoch
                val hasNewerPendingStart = inFlightStarts > 0 || nextEpoch > stoppedUpToEpoch
                !startedOk || intent?.action == ACTION_STOP || (isStaleStart && !hasNewerPendingStart)
            }

        if (shouldStopNow) {
            foregroundStarted = false
            stopForegroundCompat()
            stopSelfResult(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        synchronized(stateLock) {
            foregroundStarted = false
            if (activeInstance === this) {
                activeInstance = null
            }
            // Do NOT clear inFlightStarts here: a new startForegroundService() may already be queued
            // for a subsequent service instance while this older instance is tearing down.
        }
        stopForegroundCompat()
        super.onDestroy()
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            foregroundStarted = true
            true
        } catch (t: Throwable) {
            AppLog.w(TAG, "startForeground failed", t)
            foregroundStarted = false
            false
        }
    }

    internal fun updateNotification(
        title: String,
        bvid: String,
        cid: Long,
        aid: Long,
        epId: Long,
    ) {
        val active =
            synchronized(stateLock) {
                foregroundStarted && nextEpoch > stoppedUpToEpoch
            }
        if (!active) return
        val notification = buildNotification(title = title, bvid = bvid, cid = cid, aid = aid, epId = epId)
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.notify(NOTIFICATION_ID, notification)
        }
    }

    internal fun stopNow() {
        foregroundStarted = false
        stopForegroundCompat()
        stopSelf()
    }

    private fun stopForegroundCompat() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        }
    }

    private fun buildNotification(
        title: String,
        bvid: String,
        cid: Long,
        aid: Long,
        epId: Long,
    ): Notification {
        ensureChannel()
        val resumeIntent =
            Intent(this, PlayerActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                if (bvid.isNotBlank()) putExtra(PlayerActivity.EXTRA_BVID, bvid)
                if (cid > 0L) putExtra(PlayerActivity.EXTRA_CID, cid)
                if (aid > 0L) putExtra(PlayerActivity.EXTRA_AID, aid)
                if (epId > 0L) putExtra(PlayerActivity.EXTRA_EP_ID, epId)
            }
        val pendingFlags =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
        val contentPending = PendingIntent.getActivity(this, 1001, resumeIntent, pendingFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_player_play)
            .setContentTitle("后台听视频")
            .setContentText(title)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentPending)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel =
            NotificationChannel(
                CHANNEL_ID,
                "后台播放",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "用于在后台听视频时保持音频持续播放"
                setShowBadge(false)
            }
        nm.createNotificationChannel(channel)
    }

    companion object {
        private const val TAG = "PlaybackAudioService"
        private const val CHANNEL_ID = "bzbz_background_audio"
        private const val NOTIFICATION_ID = 41021
        private const val ACTION_START = "blbl.cat3399.action.BG_AUDIO_START"
        private const val ACTION_STOP = "blbl.cat3399.action.BG_AUDIO_STOP"
        private const val EXTRA_EPOCH = "epoch"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_BVID = "bvid"
        private const val EXTRA_CID = "cid"
        private const val EXTRA_AID = "aid"
        private const val EXTRA_EP_ID = "ep_id"

        private val stateLock = Any()
        private var activeInstance: PlaybackAudioService? = null
        private var nextEpoch: Long = 0L
        private var stoppedUpToEpoch: Long = 0L
        private var inFlightStarts: Int = 0

        fun start(
            context: Context,
            title: String?,
            bvid: String? = null,
            cid: Long? = null,
            aid: Long? = null,
            epId: Long? = null,
        ) {
            val epoch =
                synchronized(stateLock) {
                    nextEpoch += 1L
                    inFlightStarts += 1
                    nextEpoch
                }
            val intent =
                Intent(context, PlaybackAudioService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_EPOCH, epoch)
                    putExtra(EXTRA_TITLE, title.orEmpty())
                    if (!bvid.isNullOrBlank()) putExtra(EXTRA_BVID, bvid)
                    cid?.takeIf { it > 0L }?.let { putExtra(EXTRA_CID, it) }
                    aid?.takeIf { it > 0L }?.let { putExtra(EXTRA_AID, it) }
                    epId?.takeIf { it > 0L }?.let { putExtra(EXTRA_EP_ID, it) }
                }
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }.onFailure { t ->
                val staleToStop =
                    synchronized(stateLock) {
                        if (inFlightStarts > 0) inFlightStarts -= 1
                        if (nextEpoch == epoch && stoppedUpToEpoch < epoch) {
                            stoppedUpToEpoch = epoch
                        }
                        val inst = activeInstance
                        if (inst != null && inst.foregroundStarted && inFlightStarts == 0 && nextEpoch <= stoppedUpToEpoch) {
                            inst
                        } else {
                            null
                        }
                    }
                staleToStop?.stopNow()
                AppLog.w(TAG, "failed to start background audio service", t)
            }
        }

        @Suppress("UNUSED_PARAMETER")
        fun updateIfRunning(
            context: Context,
            title: String?,
            bvid: String? = null,
            cid: Long? = null,
            aid: Long? = null,
            epId: Long? = null,
        ) {
            val instance = synchronized(stateLock) { activeInstance } ?: return
            val cleanTitle = title?.trim().takeUnless { it.isNullOrBlank() } ?: "bzbz 正在播放"
            instance.updateNotification(
                title = cleanTitle,
                bvid = bvid.orEmpty(),
                cid = cid ?: -1L,
                aid = aid ?: -1L,
                epId = epId ?: -1L,
            )
        }

        @Suppress("UNUSED_PARAMETER")
        fun stop(context: Context) {
            val instanceToStop =
                synchronized(stateLock) {
                    stoppedUpToEpoch = nextEpoch
                    val inst = activeInstance
                    if (inst != null && inst.foregroundStarted && inFlightStarts == 0) {
                        inst
                    } else {
                        null
                    }
                }
            instanceToStop?.stopNow()
        }
    }
}
