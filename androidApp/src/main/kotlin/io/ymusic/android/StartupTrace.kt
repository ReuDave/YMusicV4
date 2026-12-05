package io.ymusic.android

import android.os.Process
import android.os.SystemClock
import kmpcommon.log.Logger

/**
 * Cold-start milestones on one INFO line each — `startup: +1234ms graph: player created` — timed from
 * the process's own start, so a slow first frame is attributed to the stage that caused it instead of
 * being guessed at. Cheap: one clock read and one log line per stage.
 */
internal object StartupTrace {

    private val processStartMs: Long = runCatching { Process.getStartUptimeMillis() }.getOrElse { SystemClock.uptimeMillis() }

    fun mark(logger: Logger?, stage: String) {
        if (logger == null) return
        logger.log(Logger.Level.INFO, "startup: +${SystemClock.uptimeMillis() - processStartMs}ms $stage")
    }
}
