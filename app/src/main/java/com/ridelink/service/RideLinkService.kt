package com.ridelink.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.IntentCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.ridelink.R
import com.ridelink.RideLinkApp
import com.ridelink.audio.bluetooth.RouteState
import com.ridelink.ui.MainActivity
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Keeps the ride alive with the screen off / app in background: foreground service typed
 * microphone (helmet mic), connectedDevice (Bluetooth helmet), mediaPlayback (helmet output)
 * and, while the host shares phone audio, mediaProjection.
 */
class RideLinkService : LifecycleService() {
    private val session get() = (application as RideLinkApp).session
    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private var projection: MediaProjection? = null
    private var projectionType = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            null -> { stopSelf(); return START_NOT_STICKY } // no restart without the rider's tap (Android 14 FGS rules)
            ACTION_START -> startRide()
            ACTION_STOP -> { stopRide(); return START_NOT_STICKY }
            ACTION_SHARE_CAPTURE -> {
                val code = intent.getIntExtra(EXTRA_CODE, 0)
                val data = IntentCompat.getParcelableExtra(intent, EXTRA_DATA, Intent::class.java) ?: return START_NOT_STICKY
                // Android 14+: the mediaProjection FGS type must be active before getMediaProjection().
                projectionType = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                promote("Sharing phone audio")
                val mpm = getSystemService(MediaProjectionManager::class.java)
                projection = mpm.getMediaProjection(code, data)?.also { p ->
                    p.registerCallback(object : MediaProjection.Callback() {
                        override fun onStop() { session.stopSharing(); projection = null }
                    }, Handler(Looper.getMainLooper()))
                    session.shareCapture(p)
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startRide() {
        promote("Starting ride...")
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ridelink:ride").apply { setReferenceCounted(false); acquire() }
        session.start()
        startHelmetButtons()
        lifecycleScope.launch {
            combine(session.router.state, session.peers, session.transmitting) { r, p, tx ->
                val helmet = when (r) {
                    is RouteState.VoiceActive -> "Helmet: ${r.helmet.name}"
                    is RouteState.MediaOnly -> "Helmet (music): ${r.helmet.name}"
                    is RouteState.Connecting -> "Connecting helmet..."
                    is RouteState.Lost -> "Helmet lost - reconnecting"
                    RouteState.NoHelmet -> "No Bluetooth helmet"
                    RouteState.Released -> "Idle"
                }
                "$helmet | ${p.size} rider(s)${if (tx) " | TALKING" else ""}"
            }.collect { promote(it) }
        }
        lifecycleScope.launch { session.active.collect { if (!it) stopSelfCleanly() } }
    }

    private fun stopRide() { session.stop(); stopSelfCleanly() }

    private fun stopSelfCleanly() {
        mediaSession?.release(); mediaSession = null
        projection?.stop(); projection = null
        wakeLock?.release(); wakeLock = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /**
     * Helmet intercom buttons usually send AVRCP play/pause (A2DP) - we map that to
     * push-to-talk (HIFI_PTT) or mic mute (INTERCOM). While SCO is open, many intercoms send HFP
     * call commands instead, which Android does not give to apps.
     */
    private fun startHelmetButtons() {
        mediaSession = MediaSessionCompat(this, "RideLink").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onMediaButtonEvent(i: Intent): Boolean {
                    val ev = IntentCompat.getParcelableExtra(i, Intent.EXTRA_KEY_EVENT, KeyEvent::class.java) ?: return false
                    if (ev.action != KeyEvent.ACTION_DOWN || ev.repeatCount > 0) return true
                    when (ev.keyCode) {
                        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK,
                        KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE -> session.onHelmetButton()
                        else -> return false
                    }
                    return true
                }
            })
            setPlaybackState(PlaybackStateCompat.Builder()
                .setActions(PlaybackStateCompat.ACTION_PLAY_PAUSE)
                .setState(PlaybackStateCompat.STATE_PLAYING, 0, 1f).build())
            isActive = true
        }
    }

    private fun promote(text: String) {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, RideLinkService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n: Notification = NotificationCompat.Builder(this, RideLinkApp.CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_headset)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "End ride", stop)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .build()
        val types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or projectionType
        ServiceCompat.startForeground(this, NOTIF_ID, n, if (Build.VERSION.SDK_INT >= 30) types else 0)
    }

    override fun onDestroy() { session.stop(); super.onDestroy() }

    companion object {
        private const val NOTIF_ID = 7
        const val ACTION_START = "ridelink.START"
        const val ACTION_STOP = "ridelink.STOP"
        const val ACTION_SHARE_CAPTURE = "ridelink.SHARE_CAPTURE"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"

        fun start(c: Context) = c.startForegroundService(Intent(c, RideLinkService::class.java).setAction(ACTION_START))
        fun stop(c: Context) = c.startService(Intent(c, RideLinkService::class.java).setAction(ACTION_STOP))
        fun shareCapture(c: Context, code: Int, data: Intent) = c.startForegroundService(
            Intent(c, RideLinkService::class.java).setAction(ACTION_SHARE_CAPTURE).putExtra(EXTRA_CODE, code).putExtra(EXTRA_DATA, data))
    }
}
