package app.vidgrab

/**
 * Download speed over the last few seconds, from (time, bytes so far) readings.
 * Bytes going down means a new file started (the sound after the picture): the meter starts over.
 */
class SpeedMeter(private val windowMs: Long = 4000) {
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun add(nowMs: Long, bytes: Long) {
        if (samples.isNotEmpty() && bytes < samples.last().second) samples.clear()
        samples.addLast(nowMs to bytes)
        while (samples.size > 2 && nowMs - samples[1].first >= windowMs) samples.removeFirst()
    }

    /** Bytes per second, or null until there's at least a second of readings. */
    fun bytesPerSecond(): Long? {
        if (samples.size < 2) return null
        val (t0, b0) = samples.first()
        val (t1, b1) = samples.last()
        val ms = t1 - t0
        if (ms < 1000) return null
        return (b1 - b0) * 1000 / ms
    }

    /** "2.4 MB/s", "820 KB/s", or null while unknown. */
    fun text(): String? = bytesPerSecond()?.let { format(it) }

    companion object {
        fun format(bps: Long): String = when {
            bps >= 1_048_576 -> String.format(java.util.Locale.US, "%.1f MB/s", bps / 1_048_576.0)
            else -> "${(bps + 512) / 1024} KB/s"
        }
    }
}
