package com.kolktech.kahawai.playback

import com.kolktech.kahawai.data.network.dto.ClientVideoStream
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FrameRateMatchTest {

    /// What a SHIELD reports for a 4K TV.
    private val tv = listOf(
        DisplayRate(23, 23.976025f),
        DisplayRate(31, 24.000002f),
        DisplayRate(30, 25.0f),
        DisplayRate(22, 29.97003f),
        DisplayRate(29, 30.000002f),
        DisplayRate(38, 50.0f),
        DisplayRate(41, 59.94006f),
        DisplayRate(40, 60.000004f),
    )

    private fun hz(fps: Double, currentId: Int = 41, rates: List<DisplayRate> = tv): Float? =
        matchingRate(fps, rates.first { it.modeId == currentId }, rates)?.hz

    @Test
    fun `film gets its own rate, 23_976 and 24 told apart`() {
        assertEquals(23.976025f, hz(24000.0 / 1001))
        assertEquals(24.000002f, hz(24.0))
    }

    @Test
    fun `other rates get the fastest multiple up to 60 Hz`() {
        assertEquals(50.0f, hz(25.0))
        assertEquals(50.0f, hz(50.0))
        assertEquals(60.000004f, hz(30.0))
        assertEquals(60.000004f, hz(60.0))
    }

    @Test
    fun `a display that already fits is left alone`() {
        assertEquals(59.94006f, hz(30000.0 / 1001))
        assertEquals(59.94006f, hz(60000.0 / 1001))
        // The next episode: 25 Hz fits as well as 50, so no black screen.
        assertEquals(25.0f, hz(25.0, currentId = 30))
        assertEquals(23.976025f, hz(24000.0 / 1001, currentId = 23))
    }

    @Test
    fun `a rate the file rounded still finds its own`() {
        assertEquals(23.976025f, hz(23.98))
        assertEquals(23.976025f, hz(23.97))
        assertEquals(59.94006f, hz(29.97, currentId = 38))
    }

    @Test
    fun `without the exact rate the nearly right one beats an uneven one`() {
        val noFilm = tv.filter { it.modeId != 23 }
        assertEquals(24.000002f, hz(24000.0 / 1001, rates = noFilm))
        // Already nearly right: not worth a black screen.
        val plain = listOf(DisplayRate(1, 60f), DisplayRate(2, 50f))
        assertEquals(60f, hz(30000.0 / 1001, currentId = 1, rates = plain))
    }

    @Test
    fun `120 Hz is used only when nothing slower fits`() {
        val fast = listOf(DisplayRate(1, 60f), DisplayRate(2, 120f))
        assertEquals(120f, hz(24.0, currentId = 1, rates = fast))
        assertEquals(24.000002f, hz(24.0, rates = tv + DisplayRate(99, 120f)))
    }

    @Test
    fun `nothing suitable or a nonsense rate changes nothing`() {
        val plain = listOf(DisplayRate(1, 60f))
        assertNull(hz(24.0, currentId = 1, rates = plain))
        assertNull(hz(1000.0))
        assertNull(hz(0.0))
        assertNull(hz(1.0))
    }

    @Test
    fun `the hub's fraction becomes a rate, and a missing one stays unknown`() {
        fun rate(fps: String) =
            Json.decodeFromString<ClientVideoStream>("""{"codec":"h264","fps":$fps}""").frameRate
        assertEquals(23.976023976, rate("[24000,1001]")!!, 1e-6)
        assertNull(rate("null"))
        assertNull(rate("[0,1]"))
    }
}
