package dev.pabloext0.spool.data

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

data class RemoteDataSnapshot(
    val sessionBytes: Long = 0L,
    val todayBytes: Long = 0L,
    val monthBytes: Long = 0L,
    val warnOnCellular: Boolean = false,
    val largeVideoWarnMb: Int = DEFAULT_LARGE_VIDEO_WARN_MB,
    val dailyCapMb: Int = 0,
    val monthlyCapMb: Int = 0,
) {
    companion object {
        const val DEFAULT_LARGE_VIDEO_WARN_MB: Int = 100
    }
}

/**
 * Tracks actual remote relay bytes transferred (session / today / month) and
 * evaluates optional mobile-data safeguards.
 *
 * All safeguards are disabled by default and NEVER restrict local Wi-Fi playback.
 */
class RemoteDataTracker(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val sessionBytes = AtomicLong(0L)
    private val lock = Any()

    private val _state = MutableStateFlow(readSnapshotLocked())
    val state: StateFlow<RemoteDataSnapshot> = _state.asStateFlow()

    fun snapshot(): RemoteDataSnapshot = synchronized(lock) {
        val snap = readSnapshotLocked()
        _state.value = snap
        snap
    }

    fun addBytes(count: Long) {
        if (count <= 0L) return
        val newSession = sessionBytes.addAndGet(count)
        val snap = synchronized(lock) {
            val todayKey = KEY_DAY_PREFIX + currentDayKey()
            val monthKey = KEY_MONTH_PREFIX + currentMonthKey()
            val newToday = prefs.getLong(todayKey, 0L) + count
            val newMonth = prefs.getLong(monthKey, 0L) + count
            prefs.edit()
                .putLong(todayKey, newToday)
                .putLong(monthKey, newMonth)
                .apply()
            readSnapshotLocked(sessionOverride = newSession, todayOverride = newToday, monthOverride = newMonth)
        }
        _state.value = snap
    }

    fun resetToday() {
        val snap = synchronized(lock) {
            val todayKey = KEY_DAY_PREFIX + currentDayKey()
            prefs.edit().putLong(todayKey, 0L).apply()
            readSnapshotLocked()
        }
        _state.value = snap
    }

    fun resetMonth() {
        val snap = synchronized(lock) {
            val monthKey = KEY_MONTH_PREFIX + currentMonthKey()
            prefs.edit().putLong(monthKey, 0L).apply()
            readSnapshotLocked()
        }
        _state.value = snap
    }

    fun updateSafeguards(
        warnOnCellular: Boolean,
        largeVideoWarnMb: Int,
        dailyCapMb: Int,
        monthlyCapMb: Int,
    ) {
        val cleanWarnMb = largeVideoWarnMb.coerceAtLeast(1)
        val cleanDailyCapMb = dailyCapMb.coerceAtLeast(0)
        val cleanMonthlyCapMb = monthlyCapMb.coerceAtLeast(0)
        val snap = synchronized(lock) {
            prefs.edit()
                .putBoolean(KEY_WARN_ON_CELLULAR, warnOnCellular)
                .putInt(KEY_LARGE_VIDEO_WARN_MB, cleanWarnMb)
                .putInt(KEY_DAILY_CAP_MB, cleanDailyCapMb)
                .putInt(KEY_MONTHLY_CAP_MB, cleanMonthlyCapMb)
                .apply()
            readSnapshotLocked()
        }
        _state.value = snap
    }

    /**
     * Returns a human-readable warning/cap message if the user should confirm before
     * playing [videoBytes] remotely over cellular, or `null` if playback is allowed.
     *
     * ALWAYS returns `null` when [isRemoteOnCellular] is `false`.
     */
    fun checkCellularPlaybackAllowed(
        videoBytes: Long,
        isRemoteOnCellular: Boolean,
    ): String? {
        if (!isRemoteOnCellular) return null
        val snap = snapshot()
        if (snap.dailyCapMb > 0) {
            val capBytes = snap.dailyCapMb.toLong() * BYTES_PER_MB
            if (snap.todayBytes >= capBytes) {
                return "Daily cellular data cap reached (${formatMb(snap.todayBytes)} used of ${snap.dailyCapMb} MB). Play anyway?"
            }
        }
        if (snap.monthlyCapMb > 0) {
            val capBytes = snap.monthlyCapMb.toLong() * BYTES_PER_MB
            if (snap.monthBytes >= capBytes) {
                return "Monthly cellular data cap reached (${formatMb(snap.monthBytes)} used of ${snap.monthlyCapMb} MB). Play anyway?"
            }
        }
        if (snap.warnOnCellular && snap.largeVideoWarnMb > 0) {
            val warnBytes = snap.largeVideoWarnMb.toLong() * BYTES_PER_MB
            if (videoBytes >= warnBytes) {
                return "This video is ${formatMb(videoBytes)} and will stream over mobile data (warning threshold: ${snap.largeVideoWarnMb} MB). Play anyway?"
            }
        }
        return null
    }

    private fun readSnapshotLocked(
        sessionOverride: Long? = null,
        todayOverride: Long? = null,
        monthOverride: Long? = null,
    ): RemoteDataSnapshot {
        val today = todayOverride ?: prefs.getLong(KEY_DAY_PREFIX + currentDayKey(), 0L)
        val month = monthOverride ?: prefs.getLong(KEY_MONTH_PREFIX + currentMonthKey(), 0L)
        return RemoteDataSnapshot(
            sessionBytes = sessionOverride ?: sessionBytes.get(),
            todayBytes = today,
            monthBytes = month,
            warnOnCellular = prefs.getBoolean(KEY_WARN_ON_CELLULAR, false),
            largeVideoWarnMb = prefs.getInt(KEY_LARGE_VIDEO_WARN_MB, RemoteDataSnapshot.DEFAULT_LARGE_VIDEO_WARN_MB),
            dailyCapMb = prefs.getInt(KEY_DAILY_CAP_MB, 0),
            monthlyCapMb = prefs.getInt(KEY_MONTHLY_CAP_MB, 0),
        )
    }

    private fun currentDayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())

    private fun currentMonthKey(): String =
        SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    private fun formatMb(bytes: Long): String {
        val mb = bytes.toDouble() / BYTES_PER_MB.toDouble()
        return if (mb >= 100.0) {
            String.format(Locale.US, "%.0f MB", mb)
        } else {
            String.format(Locale.US, "%.1f MB", mb)
        }
    }

    companion object {
        private const val PREFS_NAME = "spool_remote_data"
        private const val KEY_DAY_PREFIX = "day_bytes_"
        private const val KEY_MONTH_PREFIX = "month_bytes_"
        private const val KEY_WARN_ON_CELLULAR = "warn_on_cellular"
        private const val KEY_LARGE_VIDEO_WARN_MB = "large_video_warn_mb"
        private const val KEY_DAILY_CAP_MB = "daily_cap_mb"
        private const val KEY_MONTHLY_CAP_MB = "monthly_cap_mb"
        private const val BYTES_PER_MB = 1024L * 1024L
    }
}
