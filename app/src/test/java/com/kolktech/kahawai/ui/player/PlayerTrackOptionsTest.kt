package com.kolktech.kahawai.ui.player

import com.kolktech.kahawai.data.network.dto.SubtitleTrack
import com.kolktech.kahawai.playback.SubtitlePick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PlayerTrackOptionsTest {

    private val strings = SubtitleOptionStrings(
        off = "Off",
        forcedOnly = "Forced only",
        none = "None",
        embedded = "Embedded",
        external = "External",
        downloaded = "Downloaded",
        ocr = "OCR",
        burnedIn = "Burned in",
        machine = "Auto",
        commentary = "Commentary",
        probably = "Probably %1\$s",
    )

    private fun track(
        language: String? = "en",
        label: String? = null,
        format: String = "srt",
        origin: String = "embedded",
        delivery: String = "text",
        machine: Boolean = false,
        note: String = "",
    ) = SubtitleTrack(
        id = 1,
        itemId = "item",
        origin = origin,
        format = format,
        language = language,
        label = label,
        machine = machine,
        delivery = delivery,
        note = note,
    )

    @Test
    fun `accessibility markers in the label become badges`() {
        assertEquals(listOf("SDH"), subtitleBadges("English SDH"))
        assertEquals(listOf("SDH", "Forced"), subtitleBadges("forced (sdh)"))
        assertEquals(emptyList<String>(), subtitleBadges("Latin American"))
        // Inside another word it's not a marker.
        assertEquals(emptyList<String>(), subtitleBadges("Ccitt"))
    }

    @Test
    fun `the label keeps what the badges don't already say`() {
        assertEquals("Latin American", subtitleLabelRemainder("Latin American SDH"))
        assertNull(subtitleLabelRemainder("SDH"))
        assertNull(subtitleLabelRemainder(" "))
    }

    @Test
    fun `a subtitle row reads language, badges, then format and origin`() {
        val option = subtitleOption(track(language = "es", label = "Latin American SDH"), selected = true, strings = strings)
        assertEquals("Spanish", option.title)
        assertEquals(listOf("SDH"), option.badges)
        assertEquals("Latin American · SRT · Embedded", option.detail)
        assertEquals("Spanish · SDH", option.summary)
    }

    @Test
    fun `the hub's flags become badges when the label doesn't say it`() {
        fun badges(track: SubtitleTrack) = subtitleOption(track, false, strings).badges
        assertEquals(listOf("SDH", "Forced"), badges(track().copy(forced = true, hearingImpaired = true)))
        assertEquals(listOf("Commentary"), badges(track().copy(commentary = true)))
        // Already in the name: said once.
        assertEquals(listOf("SDH"), badges(track(label = "English SDH").copy(hearingImpaired = true)))
        assertEquals(listOf("CC"), badges(track(label = "English (CC)").copy(hearingImpaired = true)))
        assertEquals(emptyList<String>(), badges(track(label = "Director's commentary").copy(commentary = true)))
    }

    @Test
    fun `what the hub worked out itself is called probable`() {
        fun badges(track: SubtitleTrack) = subtitleOption(track.copy(guessed = true), false, strings).badges
        assertEquals(listOf("Probably Forced"), badges(track().copy(forced = true)))
        assertEquals(listOf("Probably SDH"), badges(track(label = "English").copy(hearingImpaired = true)))
    }

    // subtitleRows

    private val full = track().copy(id = 1)
    private val forced = track().copy(id = -2, forced = true)

    private fun rows(pick: SubtitlePick, forced: SubtitleTrack? = this.forced) =
        subtitleRows(listOf(full, this.forced), forced, pick, strings)

    @Test
    fun `off says what it still shows, next to a none that shows nothing`() {
        val rows = rows(SubtitlePick.ForcedOnly)
        assertEquals(
            listOf(SubtitlePick.ForcedOnly, SubtitlePick.None, SubtitlePick.Track(1), SubtitlePick.Track(-2)),
            rows.map { it.pick },
        )
        assertEquals("Off", rows[0].option.title)
        assertEquals("Forced only · English", rows[0].option.detail)
        assertEquals("Off · Forced only", rows[0].option.summary)
        // The forced track on screen wasn't what was chosen.
        assertEquals(listOf(true, false, false, false), rows.map { it.option.selected })
        assertEquals(2, rows.count { it.option.isTrack })
    }

    @Test
    fun `the chosen row is the selected one`() {
        assertEquals(1, rows(SubtitlePick.None).indexOfFirst { it.option.selected })
        assertEquals(3, rows(SubtitlePick.Track(-2)).indexOfFirst { it.option.selected })
    }

    @Test
    fun `without forced lines there is one off, whichever was chosen`() {
        for (pick in listOf(SubtitlePick.ForcedOnly, SubtitlePick.None)) {
            val rows = rows(pick, forced = null)
            assertEquals(3, rows.size)
            assertEquals("Off", rows[0].option.summary)
            assertNull(rows[0].option.detail)
            assertEquals(true, rows[0].option.selected)
            // Choosing it again doesn't turn a None into forced lines.
            assertEquals(pick, rows[0].pick)
        }
    }

    @Test
    fun `burned and machine tracks say so, and undeliverable ones are disabled`() {
        val burn = subtitleOption(track(format = "pgs", delivery = "burn", machine = true), selected = false, strings = strings)
        assertEquals(listOf("Auto"), burn.badges)
        assertEquals("PGS · Embedded · Burned in", burn.detail)
        assertFalse(subtitleOption(track(delivery = "none"), selected = false, strings = strings).enabled)
    }

    @Test
    fun `a track without a language falls back to its label, then its format`() {
        assertEquals("Commentary", subtitleOption(track(language = null, label = "Commentary"), false, strings).title)
        assertEquals("ASS", subtitleOption(track(language = null, format = "ass", origin = "sidecar"), false, strings).title)
    }

    @Test
    fun `codec names come out the same from hub names and mime types`() {
        assertEquals("E-AC3", audioCodecName("eac3"))
        assertEquals("E-AC3", audioCodecName("audio/eac3"))
        assertEquals("AAC", audioCodecName("audio/mp4a-latm"))
        assertEquals("TrueHD", audioCodecName("audio/true-hd"))
        assertEquals("DTS-HD", audioCodecName("audio/vnd.dts.hd"))
        assertEquals("XYZ", audioCodecName("xyz"))
        assertNull(audioCodecName(null))
    }

    @Test
    fun `channel counts read as layouts`() {
        assertEquals("Mono", channelLabel(1, "Mono", "Stereo"))
        assertEquals("5.1", channelLabel(6, "Mono", "Stereo"))
        assertEquals("4ch", channelLabel(4, "Mono", "Stereo"))
        assertNull(channelLabel(-1, "Mono", "Stereo"))
    }

    @Test
    fun `speeds drop trailing zeros`() {
        assertEquals("1×", formatSpeed(1f))
        assertEquals("1.25×", formatSpeed(1.25f))
        assertEquals("0.5×", formatSpeed(0.5f))
    }
}
