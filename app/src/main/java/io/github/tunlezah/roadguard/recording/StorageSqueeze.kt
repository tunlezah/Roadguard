package io.github.tunlezah.roadguard.recording

import io.github.tunlezah.roadguard.storage.StorageAssessment

/** Why protected footage is now a problem for the loop. */
sealed interface StorageSqueeze {
    /** Protected clips hold more than the size the driver asked to be warned at. */
    data class ProtectedOverWarning(val protectedBytes: Long, val warningBytes: Long) : StorageSqueeze

    /** What protected clips leave of the phone holds less than [StorageSqueezeAlarm.SHORT_LOOP_SECONDS]. */
    data class LoopTooShort(val loopSeconds: Long) : StorageSqueeze
}

/**
 * Raises one alert each time protected footage starts squeezing the loop, and no more until the
 * squeeze has clearly ended.
 *
 * Protected clips are never deleted automatically, so on a phone that keeps protecting clips the
 * loop quietly gets shorter until it holds a few minutes -- and the driver only finds out when the
 * footage they wanted has already been overwritten. Two crossings count:
 *
 *  * protected footage passes the warning size the driver chose in Storage (the same rule the
 *    Storage screen uses to colour it), or
 *  * the loop, limited by the space protected footage and everything else leaves on the phone,
 *    holds less than 15 minutes of recording at the rate actually measured. A loop the driver made
 *    small on purpose is not "squeezed", so this needs the budget to be limited by the device, and
 *    some protected footage to be there at all.
 *
 * Re-arming needs a margin ([REARM_PROTECTED_FRACTION], [REARM_LOOP_SECONDS]): the measured rate
 * wanders from clip to clip, and an alarm that re-armed exactly at its threshold would chime every
 * few minutes on a phone sitting right on it. The margins are reasoned, not instrumented.
 *
 * Pure apart from its own latch, so the thresholds are unit tested.
 */
class StorageSqueezeAlarm {

    private var armed = true

    /**
     * @return the squeeze to alert about now, or null -- either nothing is wrong, or the driver has
     *   already been told about this crossing.
     */
    fun update(assessment: StorageAssessment?, protectedWarningBytes: Long): StorageSqueeze? {
        if (assessment == null) return null
        val squeeze = evaluate(assessment, protectedWarningBytes)
        if (squeeze != null) {
            if (!armed) return null
            armed = false
            return squeeze
        }
        if (!armed && isClear(assessment, protectedWarningBytes)) armed = true
        return null
    }

    /** True once the last crossing has cleared by the margin, i.e. a new one would alert again. */
    val isArmed: Boolean get() = armed

    companion object {
        /** Less loop than this, at the measured rate, counts as squeezed. */
        const val SHORT_LOOP_SECONDS = 15L * 60

        /** The loop must hold at least this much again before a new short-loop alert can sound. */
        const val REARM_LOOP_SECONDS = 20L * 60

        /** Protected footage must fall below this fraction of the warning size to re-arm. */
        const val REARM_PROTECTED_FRACTION = 0.9

        /** The squeeze [assessment] shows right now, or null. Protected-size first: it names the cause. */
        fun evaluate(assessment: StorageAssessment, protectedWarningBytes: Long): StorageSqueeze? {
            if (protectedWarningBytes > 0L && assessment.protectedBytes > protectedWarningBytes) {
                return StorageSqueeze.ProtectedOverWarning(assessment.protectedBytes, protectedWarningBytes)
            }
            val loopSeconds = loopSeconds(assessment) ?: return null
            if (assessment.protectedBytes > 0L &&
                assessment.budgetLimitedByDevice &&
                loopSeconds < SHORT_LOOP_SECONDS
            ) {
                return StorageSqueeze.LoopTooShort(loopSeconds)
            }
            return null
        }

        private fun isClear(assessment: StorageAssessment, protectedWarningBytes: Long): Boolean {
            val protectedClear = protectedWarningBytes <= 0L ||
                assessment.protectedBytes < protectedWarningBytes * REARM_PROTECTED_FRACTION
            val loopSeconds = loopSeconds(assessment)
            val loopClear = assessment.protectedBytes == 0L ||
                !assessment.budgetLimitedByDevice ||
                (loopSeconds != null && loopSeconds >= REARM_LOOP_SECONDS)
            return protectedClear && loopClear
        }

        /** Seconds of recording the whole loop holds at the measured rate; null before any measurement. */
        private fun loopSeconds(assessment: StorageAssessment): Long? {
            val rate = assessment.measuredBytesPerSecond.takeIf { it > 0.0 } ?: return null
            return (assessment.effectiveBudgetBytes / rate).toLong()
        }

        /** What the driver reads. Sizes and minutes only: no file or place names. */
        fun message(squeeze: StorageSqueeze): String = when (squeeze) {
            is StorageSqueeze.ProtectedOverWarning ->
                "Protected clips now use ${gigabytes(squeeze.protectedBytes)}, more than the " +
                    "${gigabytes(squeeze.warningBytes)} you asked to be warned at. They are never " +
                    "deleted automatically, so they shrink the loop. Review them in Storage."
            is StorageSqueeze.LoopTooShort ->
                "The loop now holds only about ${squeeze.loopSeconds / 60} minutes of recording, " +
                    "because protected clips and other files fill the phone. Older footage is " +
                    "overwritten sooner. Review protected clips in Storage."
        }

        const val TITLE = "Storage is running short"

        private fun gigabytes(bytes: Long): String = "%.1f GB".format(java.util.Locale.US, bytes / (1024.0 * 1024 * 1024))
    }
}
