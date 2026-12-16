package me.phh.sip

import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.SystemProperties
import android.telephony.Rlog

/*
 * Decodes the speech frames of the remote and plays them. While the remote sends none
 * (silence, or late packets), silence keeps the track running: it would underrun and
 * restart around every pause otherwise, which is heard as crackling.
 */
class SpeechPlayer(private val format: AmrFormat, private val gain: Float) {
    private val frameBytes = format.samplesPerFrame * 2
    private val decoder = MediaCodec.createDecoderByType(format.mime)
    private val track: AudioTrack
    private val silence = ByteArray(frameBytes)
    private var framesWritten = 0
    // The last second played, for played(), and where that is
    private val history = ByteArray(format.sampleRate * 2)
    private var historyPos = -1
    private var resyncs = 0
    // Time from the track to the speaker and back through the microphone, less some margin:
    // the echo canceller takes long to find a delay of hundreds of ms by itself
    private val echoDelay = SystemProperties.getInt("persist.vendor.ims.echo_delay", 0)
        .coerceIn(0, 500) * format.sampleRate / 1000
    private var released = false
    private val lock = Object()
    private val info = MediaCodec.BufferInfo()

    private var lastLog = 0L
    private var packets = 0
    private var decoded = 0
    private var filled = 0
    private var dropped = 0
    private var peak = 0

    init {
        val minSize = AudioTrack.getMinBufferSize(format.sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack(AudioManager.STREAM_VOICE_CALL, format.sampleRate, AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT, maxOf(minSize, TRACK_FRAMES * frameBytes), AudioTrack.MODE_STREAM)
        decoder.configure(MediaFormat.createAudioFormat(format.mime, format.sampleRate, 1), null, null, 0)
        decoder.start()
        track.play()
    }

    /* Play one frame of the remote, in the format of AmrFormat.unpack() */
    fun play(frame: ByteArray) {
        packets++
        val index = decoder.dequeueInputBuffer(CODEC_TIMEOUT_US)
        if (index >= 0) {
            val buf = decoder.getInputBuffer(index)!!
            buf.clear()
            buf.put(frame)
            decoder.queueInputBuffer(index, 0, frame.size, 0, 0)
        } else {
            dropped++
        }
        drain()
        log()
    }

    /* To call every 20ms at least: keeps enough in the track for it not to underrun */
    fun keepRunning() {
        drain()
        while (framesWritten - track.playbackHeadPosition < KEEP_FRAMES * format.samplesPerFrame) {
            if (!write(silence)) break
            filled++
        }
    }

    // Take everything out of the decoder: it stops taking frames once its output buffers are full
    private fun drain() {
        while (true) {
            val index = decoder.dequeueOutputBuffer(info, 0)
            if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
            if (index < 0) continue // format or buffers changed
            val pcm = ByteArray(info.size)
            decoder.getOutputBuffer(index)!!.get(pcm)
            decoder.releaseOutputBuffer(index, false)
            decoded++
            amplify(pcm)
            write(pcm)
        }
    }

    // App playback does not get the voice RX gain of the modem path, add it here
    private fun amplify(pcm: ByteArray) {
        for (i in 0 until pcm.size - 1 step 2) {
            val v = ((pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)).toShort().toInt()
            peak = maxOf(peak, Math.abs(v))
            val g = (v * gain).toInt().coerceIn(-32768, 32767)
            pcm[i] = g.toByte()
            pcm[i + 1] = (g shr 8).toByte()
        }
    }

    private fun write(pcm: ByteArray): Boolean {
        val written = track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING)
        if (written <= 0) {
            Rlog.w(TAG, "AudioTrack write error $written")
            return false
        }
        synchronized(lock) {
            for (i in 0 until written)
                history[(framesWritten * 2 + i) % history.size] = pcm[i]
            framesWritten += written / 2
        }
        return true
    }

    /*
     * The sound that went out of the track since the last call, as long as out. It follows
     * the position of the track, so that its delay to the echo in the microphone is constant.
     */
    fun played(out: ByteArray) = synchronized(lock) {
        val frames = out.size / 2
        if (released) {
            out.fill(0)
            return@synchronized
        }
        val head = track.playbackHeadPosition
        if (historyPos < 0 || Math.abs(head - (historyPos + frames)) > RESYNC_FRAMES * format.samplesPerFrame) {
            historyPos = maxOf(0, head - frames)
            resyncs++
        }
        for (i in 0 until frames) {
            val pos = historyPos + i - echoDelay
            val known = pos in 0 until framesWritten
            val index = if (known) pos * 2 % history.size else 0
            out[2 * i] = if (known) history[index] else 0
            out[2 * i + 1] = if (known) history[index + 1] else 0
        }
        historyPos += frames
    }

    private fun log() {
        val now = System.currentTimeMillis()
        if (now - lastLog < 1000) return
        Rlog.d(TAG, "Audio RX: speech packets $packets, decoded $decoded, dropped $dropped, " +
            "silent frames $filled, peak $peak, underruns ${track.underrunCount}, resyncs $resyncs")
        lastLog = now
        packets = 0
        decoded = 0
        dropped = 0
        filled = 0
        peak = 0
    }

    fun release() {
        synchronized(lock) { released = true }
        track.stop()
        track.release()
        decoder.stop()
        decoder.release()
    }

    companion object {
        private const val TAG = "PHH SpeechPlayer"
        private const val CODEC_TIMEOUT_US = 20000L
        // In frames of 20ms: the size of the track, and what keepRunning() leaves in it
        private const val TRACK_FRAMES = 8
        private const val KEEP_FRAMES = 3
        // How far played() may be from the track before it follows it again
        private const val RESYNC_FRAMES = 5
    }
}
