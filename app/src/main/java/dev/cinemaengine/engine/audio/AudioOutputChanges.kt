package dev.cinemaengine.engine.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android's own announcements that the audio outputs changed, the standard way to learn that the
 * HDMI audio link came back (as ExoPlayer's AudioCapabilitiesReceiver does): an output device
 * added or removed ([AudioDeviceCallback]) and the HDMI sink's capabilities
 * ([AudioManager.ACTION_HDMI_AUDIO_PLUG]). They only say *when* to look again; whether the format is
 * accepted is still asked of the AudioTrack. Close it when done.
 */
class AudioOutputChanges(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private val changes = Channel<String>(Channel.CONFLATED)
    /** The callback reports the devices already there when it is registered: not a change. */
    @Volatile private var deviceCallbackPrimed = false

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (!deviceCallbackPrimed) { deviceCallbackPrimed = true; return }
            changes.trySend("output added (${added.joinToString { it.productName?.toString() ?: it.type.toString() }})")
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            changes.trySend("output removed (${removed.joinToString { it.productName?.toString() ?: it.type.toString() }})")
        }
    }

    private val plugReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (isInitialStickyBroadcast) return  // the last state, delivered on registering
            val state = intent.getIntExtra(AudioManager.EXTRA_AUDIO_PLUG_STATE, -1)
            changes.trySend("HDMI audio plug state $state")
        }
    }

    init {
        audioManager.registerAudioDeviceCallback(deviceCallback, handler)
        app.registerReceiver(plugReceiver, IntentFilter(AudioManager.ACTION_HDMI_AUDIO_PLUG), null, handler)
    }

    /** Waits up to [timeoutMs] for the next announcement; returns what it was, or null if none came. */
    suspend fun next(timeoutMs: Long): String? = withTimeoutOrNull(timeoutMs.coerceAtLeast(1)) { changes.receive() }

    override fun close() {
        audioManager.unregisterAudioDeviceCallback(deviceCallback)
        runCatching { app.unregisterReceiver(plugReceiver) }
        changes.close()
    }
}
