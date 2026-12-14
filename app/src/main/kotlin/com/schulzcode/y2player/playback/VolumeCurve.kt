package com.schulzcode.y2player.playback

/**
 * In-app volume, shaped the way a phone's is rather than evenly in decibels.
 *
 * The old curve spent 48 dB evenly over 40 steps, so half-way was 24 dB down and
 * headphones needed the wheel near the top. A phone puts its big steps at the
 * bottom, where a few clicks take you from silence to a whisper, and small ones at
 * the top: half-way is about 12 dB down, which is comfortable listening.
 *
 *   level   0   1    10   20   30   40
 *   dB      -   -50  -26  -12  -5   0
 *
 * Between anchors the curve is straight in dB, so each step is even within its
 * quarter: about 2.7 dB low down, 1.4 then 0.7 in the middle, 0.5 at the top.
 */
object VolumeCurve {
    const val STEPS = 40

    /** The quietest audible step, in dB below full. */
    const val RANGE_DB = -50.0

    /** Version of the curve; settings saved on an older curve are moved onto this one. */
    const val CURVE_VERSION = 2

    /** Where a fresh install starts: about 17 dB down, quiet enough for bed. */
    const val DEFAULT_LEVEL = 16

    private val ANCHOR_LEVELS = intArrayOf(1, 10, 20, 30, STEPS)
    private val ANCHOR_DB = doubleArrayOf(RANGE_DB, -26.0, -12.0, -5.0, 0.0)

    private val table: FloatArray = FloatArray(STEPS + 1) { level ->
        when (level) {
            0 -> 0f
            STEPS -> 1f
            else -> Math.pow(10.0, decibelsForLevel(level) / 20.0).toFloat()
        }
    }

    /** dB below full for an audible level (1..STEPS). */
    fun decibelsForLevel(level: Int): Double {
        val l = level.coerceIn(1, STEPS)
        for (i in 1 until ANCHOR_LEVELS.size) {
            if (l <= ANCHOR_LEVELS[i]) {
                val from = ANCHOR_LEVELS[i - 1]
                val to = ANCHOR_LEVELS[i]
                val t = (l - from).toDouble() / (to - from)
                return ANCHOR_DB[i - 1] + t * (ANCHOR_DB[i] - ANCHOR_DB[i - 1])
            }
        }
        return 0.0
    }

    /**
     * How far below full the ear is (a positive number of dB), for a volume
     * position from 0 to 1. Enhance uses it to add fullness at low volume.
     */
    fun decibelsBelowFull(position: Float): Float {
        val x = position.coerceIn(0f, 1f)
        if (x <= 0f) return -RANGE_DB.toFloat()
        val exact = x * STEPS
        val low = exact.toInt().coerceIn(1, STEPS)
        val high = (low + 1).coerceAtMost(STEPS)
        val t = (exact - low).coerceIn(0f, 1f)
        val db = decibelsForLevel(low) + t * (decibelsForLevel(high) - decibelsForLevel(low))
        return (-db).toFloat()
    }

    /** The new level that sounds as loud as [level] did on the version 1 curve (48 dB, even). */
    fun levelFromVersion1(level: Int): Int {
        val old = clampLevel(level)
        if (old == 0 || old == STEPS) return old
        val oldDb = LEGACY_RANGE_DB * (1.0 - old.toDouble() / STEPS)
        return (1 until STEPS).minByOrNull { Math.abs(decibelsForLevel(it) - oldDb) } ?: old
    }

    private const val LEGACY_RANGE_DB = -48.0

    fun gainForLevel(level: Int): Float = table[level.coerceIn(0, STEPS)]

    fun clampLevel(level: Int): Int = level.coerceIn(0, STEPS)

    fun adjustLevel(level: Int, direction: Int): Int =
        clampLevel(level + if (direction > 0) 1 else -1)

    fun percentForLevel(level: Int): Int = (clampLevel(level) * 100) / STEPS
}

object VolumeModeTransfer {
    fun appLevelFromSystemIndex(systemIndex: Int, systemMax: Int): Int {
        if (systemMax <= 0) return VolumeCurve.STEPS
        val safeIndex = systemIndex.coerceIn(0, systemMax)
        return ((safeIndex.toLong() * VolumeCurve.STEPS + systemMax / 2L) / systemMax)
            .toInt()
            .coerceIn(0, VolumeCurve.STEPS)
    }

    fun systemIndexFromAppLevel(appLevel: Int, systemMax: Int): Int {
        if (systemMax <= 0) return 0
        val safeLevel = VolumeCurve.clampLevel(appLevel)
        return ((safeLevel.toLong() * systemMax + VolumeCurve.STEPS / 2L) / VolumeCurve.STEPS)
            .toInt()
            .coerceIn(0, systemMax)
    }
}

enum class VolumeMode(val storageId: String) {
    SYSTEM("system"),
    PERCEPTUAL("perceptual");

    fun next(): VolumeMode = if (this == SYSTEM) PERCEPTUAL else SYSTEM

    companion object {
        fun fromStorage(value: String?): VolumeMode =
            values().firstOrNull { it.storageId == value || it.name == value } ?: SYSTEM
    }
}
