package app.vidgrab

import android.content.Context
import android.content.SharedPreferences

/** Where you stopped in each saved video, and which ones you've watched. Kept with the player's settings. */
object Watch {
    /** Stopping before this, starting over is as quick as resuming. */
    const val MIN_RESUME = 5_000L
    /** Shorter videos (most clips) just start over: resuming a 30-second clip isn't worth the jump. */
    const val MIN_LENGTH = 60_000L

    class Progress(val position: Long, val duration: Long, val watched: Boolean) {
        /** How much of the bar to fill on a library tile. */
        val fraction: Float
            get() = when {
                watched -> 1f
                duration > 0 -> (position.toFloat() / duration).coerceIn(0f, 1f)
                else -> 0f
            }
        /** "12 min left" for a part-watched long video, null otherwise. */
        fun left(): String? {
            if (watched || position <= 0 || duration <= 0) return null
            val min = ((duration - position) / 60_000L).coerceAtLeast(1)
            return if (min >= 60) "${min / 60} h ${min % 60} min left" else "$min min left"
        }
    }

    /**
     * What to remember after stopping at [pos] of a video [dur] long: the place to resume (0 = from the start)
     * and whether it now counts as watched (90% seen, or within 10 seconds of the end of a long video).
     */
    fun decide(pos: Long, dur: Long, wasWatched: Boolean): Progress {
        if (dur <= 0) return Progress(0, 0, wasWatched)
        val nearEnd = pos >= dur * 9 / 10 || (dur >= MIN_LENGTH && dur - pos <= 10_000)
        return when {
            nearEnd -> Progress(0, dur, true)
            pos < MIN_RESUME || dur < MIN_LENGTH -> Progress(0, dur, wasWatched)
            else -> Progress(pos, dur, wasWatched)
        }
    }

    private var prefs: SharedPreferences? = null

    fun init(ctx: Context) {
        if (prefs == null) prefs = ctx.applicationContext.getSharedPreferences("player", Context.MODE_PRIVATE)
    }

    fun get(id: Long): Progress {
        val p = prefs ?: return Progress(0, 0, false)
        return Progress(p.getLong("wpos_$id", 0), p.getLong("wdur_$id", 0), p.getBoolean("wdone_$id", false))
    }

    /** Records stopping at [pos] of [dur]; returns what was stored. */
    fun save(id: Long, pos: Long, dur: Long): Progress {
        val now = decide(pos, dur, get(id).watched)
        prefs?.edit()?.putLong("wpos_$id", now.position)?.putLong("wdur_$id", now.duration)?.putBoolean("wdone_$id", now.watched)?.apply()
        return now
    }

    fun setWatched(id: Long, watched: Boolean) {
        prefs?.edit()?.putBoolean("wdone_$id", watched)?.putLong("wpos_$id", 0)?.apply()
    }

    fun forget(id: Long) {
        prefs?.edit()?.remove("wpos_$id")?.remove("wdur_$id")?.remove("wdone_$id")?.apply()
    }
}
