package com.kolktech.kahawai.playback

import kotlin.math.abs
import kotlin.math.roundToInt

/// A refresh rate the display can run at, under the id Android knows it by.
internal data class DisplayRate(val modeId: Int, val hz: Float)

/// Which of [rates] shows a [fps] video with every frame up for the same
/// number of refreshes, or null when none does.
///
/// 23.976 fps on a 59.94 Hz display alternates between two and three
/// refreshes per frame. That is the unevenness this gets rid of, and why
/// "the fastest rate" is not the answer.
///
/// - [current] wins whenever it fits: switching blanks the screen.
/// - Otherwise the fastest fitting rate up to 60 Hz, so 25 fps gets 50 Hz
///   and not 25: controls stay smoother. Above 60 Hz many TVs give up
///   colour resolution, so those rates come last.
/// - 23.976 and 24 are told apart. Only without an exact rate does the
///   other do: that repeats one frame about every 42 seconds, which still
///   beats an uneven rhythm throughout.
internal fun matchingRate(fps: Double, current: DisplayRate, rates: List<DisplayRate>): DisplayRate? {
    if (fps !in MIN_FPS..MAX_FPS) return null
    for (tolerance in listOf(EXACT, NEAR)) {
        val fitting = (rates + current).filter { misfit(fps, it.hz) <= tolerance }
        if (fitting.isEmpty()) continue
        fitting.firstOrNull { it.modeId == current.modeId }?.let { return it }
        val (usual, fast) = fitting.partition { it.hz <= USUAL_MAX_HZ }
        return usual.maxByOrNull { it.hz } ?: fast.minBy { it.hz }
    }
    return null
}

/// How far [hz] is from the nearest whole multiple of [fps], as a fraction.
private fun misfit(fps: Double, hz: Float): Double {
    val refreshes = (hz / fps).roundToInt()
    if (refreshes < 1) return Double.MAX_VALUE
    return abs(hz / (refreshes * fps) - 1)
}

// 23.976 and 24 differ by 0.1%. Files round their rate (23.98, 23.97) by
// up to 0.025%, and displays report theirs to within a millionth.
private const val EXACT = 0.0004
private const val NEAR = 0.0015

private const val USUAL_MAX_HZ = 61f

// Outside this a file's stated rate is a placeholder, not a frame rate.
private const val MIN_FPS = 10.0
private const val MAX_FPS = 130.0
