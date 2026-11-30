package io.github.tunlezah.roadguard.reminder

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log

/**
 * How the reminder presents itself to Android's audio system.
 *
 * ### Usage: a navigation-style prompt
 *
 * `USAGE_ASSISTANCE_NAVIGATION_GUIDANCE` is what a satnav's spoken turn uses, and it fits a
 * driving reminder for the same reasons:
 *
 *  * it plays at the **media volume** the driver has set for the car, and is routed to the car's
 *    speakers when the phone is connected to them, like any in-car prompt;
 *  * it is **not silenced by the phone being on vibrate**, which a phone in a cradle very often is
 *    -- a reminder tied to the notification volume would simply never be heard by those drivers;
 *  * it is **not an alarm**: `USAGE_ALARM` would bypass Do Not Disturb and the driver's volume, and
 *    a gentle reminder has no business doing either.
 *
 * `CONTENT_TYPE_SONIFICATION` says it is a short sound, not speech or music.
 */
object ChimeAudio {
    val attributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
        .build()
}

/**
 * One `AudioTrack` per sequence, in static mode: the whole two seconds of PCM is handed over once,
 * so nothing has to feed the track while it plays -- with the screen off and the CPU busy with
 * nothing else, there is no buffer to under-run.
 */
class AudioTrackChimeOutputs : ChimeOutputFactory {

    override fun create(samples: ShortArray, sampleRate: Int): ChimeOutput? {
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(ChimeAudio.attributes)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STATIC)
                .setBufferSizeInBytes(samples.size * Short.SIZE_BYTES)
                .build()
        }.getOrElse { error ->
            Log.w(TAG, "could not create the reminder's audio track", error)
            return null
        }
        val written = runCatching { track.write(samples, 0, samples.size) }.getOrDefault(-1)
        if (written != samples.size) {
            Log.w(TAG, "the reminder's audio track took $written of ${samples.size} samples")
            track.release()
            return null
        }
        return object : ChimeOutput {
            override fun start(): Boolean {
                track.play()
                return track.playState == AudioTrack.PLAYSTATE_PLAYING
            }

            override fun stop() {
                // Throws if the track never initialised; there is nothing to stop then.
                runCatching { track.stop() }
            }

            override fun release() = track.release()
        }
    }

    private companion object {
        const val TAG = "RoadguardChime"
    }
}

/**
 * Transient, duckable audio focus, the way a navigation prompt asks for it.
 *
 * Android 15 and later grant focus only to the top app or one running a foreground service. A
 * reminder only ever plays while parked, and a parked session keeps the recording service in the
 * foreground, so that condition holds whenever a reminder is due. A refusal -- a call in progress,
 * another app holding exclusive focus -- skips that sequence.
 */
class SystemAudioFocusGate(context: Context) : AudioFocusGate {

    private val manager: AudioManager? = context.getSystemService(AudioManager::class.java)
    private var request: AudioFocusRequest? = null

    override fun acquire(onLost: () -> Unit): Boolean {
        val audio = manager ?: return false
        // A call in progress (or ringing) is never talked over, whatever focus says.
        if (audio.mode in CALL_MODES) return false
        val wanted = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(ChimeAudio.attributes)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) onLost()
            }
            .build()
        val granted = runCatching { audio.requestAudioFocus(wanted) }.getOrDefault(AudioManager.AUDIOFOCUS_REQUEST_FAILED) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (granted) {
            request = wanted
        } else {
            Log.i(TAG, "audio focus refused; skipping this reminder")
        }
        return granted
    }

    override fun release() {
        val held = request ?: return
        request = null
        runCatching { manager?.abandonAudioFocusRequest(held) }
    }

    private companion object {
        const val TAG = "RoadguardChime"

        val CALL_MODES = setOf(
            AudioManager.MODE_RINGTONE,
            AudioManager.MODE_IN_CALL,
            AudioManager.MODE_IN_COMMUNICATION,
            AudioManager.MODE_CALL_SCREENING,
            AudioManager.MODE_CALL_REDIRECT,
            AudioManager.MODE_COMMUNICATION_REDIRECT,
        )
    }
}
