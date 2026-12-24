package net.zer0space.app

import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

/**
 * Keeps music going with the screen off and puts its controls on the lock
 * screen, the notification shade, Bluetooth and headset buttons.
 *
 * It plays nothing itself. The `<audio>` element in the WebView does, exactly
 * as in the browser; this service is the system-facing half: a media session
 * mirroring [MediaHub.state] and, while something plays, a foreground service
 * so Android does not freeze the process between two tracks.
 */
class PlaybackService : Service() {

    private val session: MediaSessionCompat get() = sharedSession(this)
    private var foreground = false
    private val handler = Handler(Looper.getMainLooper())
    private val demote = Runnable {
        if (MediaHub.state.playback != "playing" && foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
            foreground = false
            notify(buildNotification(MediaHub.state, false))
        }
    }

    // While the next track loads nothing is audible, so Android's own audio wake
    // lock is gone; with the screen off the CPU and Wi-Fi would doze off right
    // there and the queue would stop after one song.
    private lateinit var wakeLock: PowerManager.WakeLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private val releaseLocks = Runnable { holdLocks(false) }

    // Headphones unplugged or Bluetooth gone: pause, do not blare from the speaker.
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && MediaHub.isPlaying) send("pause")
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zer0space:playback")
            .apply { setReferenceCounted(false) }
        @Suppress("DEPRECATION")
        wifiLock = applicationContext.getSystemService(WifiManager::class.java)
            .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "zer0space:playback")
            .apply { setReferenceCounted(false) }
        ContextCompat.registerReceiver(
            this,
            noisy,
            IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_PLAY -> send("play")
            ACTION_PAUSE -> send("pause")
            ACTION_NEXT -> send("nexttrack")
            ACTION_PREV -> send("previoustrack")
        }
        // Started with startForegroundService(): Android requires a
        // startForeground() within seconds even if the state flipped to paused
        // in the meantime, or it kills the app. Promote first, sync() may
        // detach again right after.
        if (intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true && !foreground) {
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(MediaHub.state, true), mediaType())
                foreground = true
            } catch (_: Exception) {
            }
        }
        sync()
        return START_NOT_STICKY
    }

    @SuppressLint("WakelockTimeout") // released on pause, stop and destroy
    private fun holdLocks(hold: Boolean) {
        if (hold) {
            if (!wakeLock.isHeld) wakeLock.acquire()
            if (!wifiLock.isHeld) wifiLock.acquire()
        } else {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock.isHeld) wifiLock.release()
        }
    }

    /** Mirror [MediaHub.state] to the system. Main thread. */
    fun sync() {
        val s = MediaHub.state
        if (s.playback == "none") {
            stopEverything()
            return
        }
        val playing = s.playback == "playing"
        handler.removeCallbacks(releaseLocks)
        // "paused" also shows up for a moment between two tracks; see demote.
        if (playing) holdLocks(true) else handler.postDelayed(releaseLocks, UNLOCK_AFTER_MS)

        val meta = MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, s.title)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, s.artist)
            .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, s.album)
            .apply {
                if (s.durationMs > 0) putLong(MediaMetadataCompat.METADATA_KEY_DURATION, s.durationMs)
                MediaHub.artwork?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) }
            }
            .build()
        session.setMetadata(meta)

        var actions = PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_STOP
        if ("nexttrack" in s.actions) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_NEXT
        if ("previoustrack" in s.actions) actions = actions or PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        if ("seekto" in s.actions) actions = actions or PlaybackStateCompat.ACTION_SEEK_TO
        session.setPlaybackState(
            PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(
                    if (playing) PlaybackStateCompat.STATE_PLAYING else PlaybackStateCompat.STATE_PAUSED,
                    s.positionMs,
                    if (playing) s.rate else 0f,
                )
                .build(),
        )

        val notification = buildNotification(s, playing)
        if (playing) {
            handler.removeCallbacks(demote)
            try {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, mediaType())
                foreground = true
            } catch (_: Exception) {
                // Android refused a foreground start from the background; the
                // notification below still shows the controls.
                notify(notification)
            }
        } else {
            notify(notification)
            // Paused: keep the controls, and after a grace period let the system
            // reclaim the service. Not at once: the player reports "paused" for a
            // moment between two tracks, and once demoted Android does not let a
            // backgrounded app become a foreground service again, so the next
            // track would play without the process being protected.
            if (foreground) {
                handler.removeCallbacks(demote)
                handler.postDelayed(demote, DEMOTE_AFTER_MS)
            }
        }
    }

    private fun mediaType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0

    private fun notify(n: Notification) {
        try {
            NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, n)
        } catch (_: SecurityException) {
            // Notifications not allowed on Android 13+. Media controls on the
            // lock screen come from the session, so playback is unaffected.
        }
    }

    private fun buildNotification(s: MediaHub.State, playing: Boolean): Notification {
        val compact = mutableListOf<Int>()
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_zs)
            .setContentTitle(s.title.ifBlank { getString(R.string.app_name) })
            .setContentText(s.artist)
            .setSubText(s.album)
            .setLargeIcon(MediaHub.artwork)
            .setContentIntent(openAppIntent(this))
            .setDeleteIntent(serviceIntent(ACTION_PAUSE, 5))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setOngoing(playing)
        var index = 0
        if ("previoustrack" in s.actions) {
            builder.addAction(R.drawable.ic_prev, getString(R.string.action_previous), serviceIntent(ACTION_PREV, 1))
            compact += index++
        }
        if (playing) {
            builder.addAction(R.drawable.ic_pause, getString(R.string.action_pause), serviceIntent(ACTION_PAUSE, 2))
        } else {
            builder.addAction(R.drawable.ic_play, getString(R.string.action_play), serviceIntent(ACTION_PLAY, 3))
        }
        compact += index++
        if ("nexttrack" in s.actions) {
            builder.addAction(R.drawable.ic_next, getString(R.string.action_next), serviceIntent(ACTION_NEXT, 4))
            compact += index
        }
        builder.setStyle(
            androidx.media.app.NotificationCompat.MediaStyle()
                .setMediaSession(session.sessionToken)
                .setShowActionsInCompactView(*compact.toIntArray()),
        )
        return builder.build()
    }

    private fun serviceIntent(action: String, code: Int): PendingIntent =
        PendingIntent.getService(
            this,
            code,
            Intent(this, PlaybackService::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    private fun stopEverything() {
        handler.removeCallbacks(demote)
        handler.removeCallbacks(releaseLocks)
        holdLocks(false)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        foreground = false
        dismiss(this)
        stopSelf()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        handler.removeCallbacksAndMessages(null)
        holdLocks(false)
        unregisterReceiver(noisy)
        // The session stays: Android ends this service some time after a pause,
        // and the play button has to keep working then (see [sharedSession]).
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping the app away ends its WebView, and with it the music.
        stopEverything()
        super.onTaskRemoved(rootIntent)
    }

    companion object {
        /** The running service, if any. Main thread. */
        @Volatile
        var instance: PlaybackService? = null
            private set
        private const val UNLOCK_AFTER_MS = 30_000L
        const val CHANNEL_ID = "playback"
        const val NOTIFICATION_ID = 42
        private const val DEMOTE_AFTER_MS = 30 * 60 * 1000L
        const val ACTION_SYNC = "net.zer0space.app.SYNC"
        const val EXTRA_FOREGROUND = "fg"
        const val ACTION_PLAY = "net.zer0space.app.PLAY"
        const val ACTION_PAUSE = "net.zer0space.app.PAUSE"
        const val ACTION_NEXT = "net.zer0space.app.NEXT"
        const val ACTION_PREV = "net.zer0space.app.PREV"

        private var shared: MediaSessionCompat? = null

        /**
         * One media session for as long as something is loaded, owned by the
         * process rather than by the service. Android stops a paused service in
         * the background; a session released with it would leave dead buttons on
         * the headset and the lock screen while the page still has its song.
         */
        private fun sharedSession(context: Context): MediaSessionCompat = shared ?: run {
            val app = context.applicationContext
            MediaSessionCompat(app, "zer0space").apply {
                setCallback(object : MediaSessionCompat.Callback() {
                    override fun onPlay() = send("play")
                    override fun onPause() = send("pause")
                    override fun onStop() = send("pause")
                    override fun onSkipToNext() = send("nexttrack")
                    override fun onSkipToPrevious() = send("previoustrack")
                    override fun onFastForward() = send("seekforward")
                    override fun onRewind() = send("seekbackward")
                    override fun onSeekTo(pos: Long) = send("seekto", pos / 1000.0)
                })
                setSessionActivity(openAppIntent(app))
                isActive = true
            }.also { shared = it }
        }

        /** Nothing is loaded any more: take session and notification down. */
        fun dismiss(context: Context) {
            shared?.release()
            shared = null
            NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
        }

        private fun send(action: String, seekTime: Double? = null) {
            MediaHub.actionSink?.invoke(action, seekTime)
        }

        private fun openAppIntent(context: Context): PendingIntent =
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
    }
}
