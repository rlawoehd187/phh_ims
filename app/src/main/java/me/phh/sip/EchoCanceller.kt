package me.phh.sip

import android.telephony.Rlog

/* Takes what the phone plays out of what its microphone hears, and the background noise */
class EchoCanceller(rate: Int) : AutoCloseable {
    private var handle = if (available) create(rate) else 0L

    /* mic is replaced by what is left; played is what the phone played meanwhile */
    fun process(mic: ByteArray, played: ByteArray, length: Int) {
        if (handle != 0L) process(handle, mic, played, length)
    }

    override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0
    }

    private external fun create(rate: Int): Long
    private external fun process(handle: Long, mic: ByteArray, played: ByteArray, length: Int)
    private external fun destroy(handle: Long)

    companion object {
        // Calls work without it too
        private val available = try {
            System.loadLibrary("echo_jni")
            true
        } catch (e: UnsatisfiedLinkError) {
            Rlog.w("PHH EchoCanceller", "No echo cancellation", e)
            false
        }
    }
}
