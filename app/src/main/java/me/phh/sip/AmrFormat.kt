package me.phh.sip

/*
 * Narrowband (AMR) or wideband (AMR-WB) speech: its parameters, and its frames between
 * the storage format of MediaCodec (a ToC byte, then the speech bits) and the RTP
 * payload (RFC 4867) with one frame per packet.
 */
class AmrFormat private constructor(
    val name: String,
    val mime: String,
    val sampleRate: Int,
    // Codec mode request: the mode we want to receive, 15 for no preference
    private val cmr: Int,
    // Bits of speech of each mode
    private val modeBits: IntArray,
    private val modeRates: IntArray,
    // Modes we accept to receive
    private val rxModes: IntRange,
) {
    val rtpmap = "$name/$sampleRate"
    val samplesPerFrame = sampleRate / 50

    fun bitRate(mode: Int) = modeRates[mode]

    /* The best mode the fmtp line of the remote allows */
    fun bestMode(fmtp: String?): Int {
        val set = fmtp?.let { Regex("mode-set=([0-9, ]+)").find(it) }?.groupValues?.get(1)
            ?.split(",")?.mapNotNull { it.trim().toIntOrNull() }?.filter { it in modeBits.indices }
        return set?.maxOrNull() ?: modeBits.lastIndex
    }

    /* Size of a frame of the encoder, with its ToC byte */
    fun storageSize(toc: Byte): Int {
        val ft = (toc.toInt() shr 3) and 0xf
        return 1 + ((modeBits.getOrNull(ft) ?: 0) + 7) / 8
    }

    /* Payload without speech, to open the path before the call is answered */
    fun noData(octetAligned: Boolean) = pack(byteArrayOf((NO_DATA shl 3).toByte()), 0, octetAligned)

    fun pack(frame: ByteArray, offset: Int, octetAligned: Boolean): ByteArray {
        val ft = (frame[offset].toInt() shr 3) and 0xf
        val bits = modeBits.getOrNull(ft) ?: 0
        if (octetAligned) {
            val out = ByteArray(2 + (bits + 7) / 8)
            out[0] = (cmr shl 4).toByte()
            out[1] = ((ft shl 3) or 0x04).toByte() // F=0, Q=1
            System.arraycopy(frame, offset + 1, out, 2, out.size - 2)
            return out
        }
        // Bandwidth efficient: CMR (4 bits), F=0, FT (4 bits), Q=1, then the speech bits
        val out = ByteArray((HEADER_BITS + bits + 7) / 8)
        val header = (cmr shl 6) or (ft shl 1) or 1
        out[0] = (header shr 2).toByte()
        out[1] = ((header and 3) shl 6).toByte()
        for (i in 0 until (bits + 7) / 8) {
            val v = frame[offset + 1 + i].toInt() and 0xff
            out[1 + i] = (out[1 + i].toInt() or (v shr 2)).toByte()
            if (2 + i < out.size) out[2 + i] = ((v and 3) shl 6).toByte()
        }
        return out
    }

    /* The frame for the decoder, or null when the payload has no speech */
    fun unpack(packet: ByteArray, offset: Int, end: Int, octetAligned: Boolean): ByteArray? {
        if (end - offset < 2) return null
        val b0 = packet[offset].toInt() and 0xff
        val b1 = packet[offset + 1].toInt() and 0xff
        val ft = if (octetAligned) (b1 shr 3) and 0xf else ((b0 and 7) shl 1) or (b1 shr 7)
        if (ft !in rxModes) return null
        val bits = modeBits[ft]
        val out = ByteArray(1 + (bits + 7) / 8)
        out[0] = ((ft shl 3) or 0x04).toByte()
        if (octetAligned) {
            if (end - offset < 1 + out.size) return null
            System.arraycopy(packet, offset + 2, out, 1, out.size - 1)
            return out
        }
        if (end - offset < (HEADER_BITS + bits + 7) / 8) return null
        for (i in 1 until out.size) {
            val left = (packet[offset + i].toInt() and 0x3f) shl 2
            val right = if (offset + i + 1 < end) (packet[offset + i + 1].toInt() and 0xff) shr 6 else 0
            out[i] = (left or right).toByte()
        }
        return out
    }

    companion object {
        private const val HEADER_BITS = 10
        private const val NO_DATA = 15

        val NARROWBAND = AmrFormat("AMR", "audio/3gpp", 8000, 7,
            intArrayOf(95, 103, 118, 134, 148, 159, 204, 244),
            intArrayOf(4750, 5150, 5900, 6700, 7400, 7950, 10200, 12200), 7..7)

        val WIDEBAND = AmrFormat("AMR-WB", "audio/amr-wb", 16000, 15,
            intArrayOf(132, 177, 253, 285, 317, 365, 397, 461, 477),
            intArrayOf(6600, 8850, 12650, 14250, 15850, 18250, 19850, 23050, 23850), 0..8)
    }
}
