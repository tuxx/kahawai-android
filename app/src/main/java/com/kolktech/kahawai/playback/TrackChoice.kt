package com.kolktech.kahawai.playback

import com.kolktech.kahawai.data.network.dto.ClientAudioStream
import com.kolktech.kahawai.data.network.dto.ItemSource
import com.kolktech.kahawai.data.network.dto.Pref
import com.kolktech.kahawai.data.network.dto.SubtitleTrack
import java.util.Locale

/// HUB-33: which audio and which subtitles a session opens with, and what a
/// pick remembers.
/// A faithful port of the web client's own resolution
/// (web/src/domain/tracks.ts resolveTracks, web/src/domain/subtitles.ts
/// pickSubtitle, web/src/components/Picture.vue chooseSubtitle) over the same
/// preference rows, so a title picked up on one client continues on the other.
///
/// Three layers, most specific first, because a preference is not one thing:
/// THIS item's exact track (the only spelling that can name a downloaded or
/// OCR row, or one of two English tracks), then the series' remembered
/// language (portable across episodes whose mux order differs), then the
/// account's settings for this kind of media.
///
/// What comes out for subtitles is a [SubtitlePick], not a track: "off" still
/// shows the forced lines that belong to the audio, so which track is on
/// screen follows from the pick AND the audio (see [shownSubtitleTrack]).

/// Scoped to a series (or a film's own id): the language it's watched in,
/// `off` for none.
internal const val PREF_SUBS = "subs"

/// Scoped to a series: the language it's heard in, or `#N` for a track that
/// declares none.
internal const val PREF_AUDIO = "audio"

/// Scoped to one physical SOURCE (see [sourcePreferenceScope]): `#N`, the
/// exact stream index. Films only — two English tracks (feature and
/// commentary) is common and no language can tell them apart, while an
/// episode that pinned an index would freeze on it while the rest of the
/// series moved on.
internal const val PREF_AUDIO_TRACK = "audio.track"

/// Scoped to one physical SOURCE: the exact track id, `` for none.
internal const val PREF_SUBS_TRACK = "subs.track"

/// The account's preferred subtitle type: `regular` or `sdh`.
internal const val PREF_SUBS_KIND = "subs.kind"

/// What a title opens with when nothing about it has been chosen, per media
/// type as `subs.mode.<type>`: `on`, `forced` (the default) or `none`. Apart
/// from the languages in `subs.<type>`, so turning subtitles off doesn't mean
/// forgetting them.
///
/// Scoped to a series it only says which kind of off its [PREF_SUBS] `off`
/// is: `none`, or absent for forced lines. Spelled separately because a client
/// that doesn't know it would read a [PREF_SUBS] of "none" as Norwegian.
internal const val PREF_SUBS_MODE = "subs.mode"

/// What is chosen about subtitles, as opposed to which track is showing.
sealed interface SubtitlePick {
    data class Track(val id: Long) : SubtitlePick

    /// "Off": nothing but the forced track for the audio being played.
    data object ForcedOnly : SubtitlePick

    /// Nothing at all, not even forced lines.
    data object None : SubtitlePick

    /// How the player route spells a pick. Track ids can be negative (the hub
    /// numbers embedded streams that way), so no number can stand for an off.
    fun routeValue(): String = when (this) {
        is Track -> id.toString()
        ForcedOnly -> OFF
        None -> NONE
    }

    companion object {
        internal const val OFF = "off"
        internal const val NONE = "none"

        /// Null for anything else, which leaves the preferences to decide.
        fun fromRoute(value: String?): SubtitlePick? = when (value) {
            OFF -> ForcedOnly
            NONE -> None
            else -> value?.toLongOrNull()?.let(::Track)
        }
    }
}

/// Where an EXACT track choice is remembered — a stream index or a track id
/// only means anything against the file it was picked from, so these rows
/// are keyed by the source rather than by the logical title. Mirrors
/// `sourcePreferenceScope` in web/src/domain/source.ts, including the
/// collection copy in the key: numeric source ids can be reused after a
/// deletion, and the copy's identity is known before playback starts.
///
/// The language-level memories ([PREF_SUBS]/[PREF_AUDIO]) deliberately do
/// NOT use this — "I watch this show in Japanese" has to survive a
/// re-encode, a new copy and a different mux order.
internal fun sourcePreferenceScope(collectionItemId: String?, sourceId: Int?): String? {
    if (collectionItemId.isNullOrEmpty() || sourceId == null) return null
    return "source:$collectionItemId:$sourceId"
}

/// The scope for whichever source was negotiated, resolved out of the
/// item's own source list — [sourceId] is what a QUERY's `negotiated.source`
/// or a started session reports.
internal fun sourcePreferenceScope(sources: List<ItemSource>, sourceId: Int?): String? =
    sourcePreferenceScope(sources.firstOrNull { it.sourceId == sourceId }?.collectionItemId, sourceId)

/// Whether the account's per-media-type list can still affect the answer.
/// It's the only layer that needs to know which library an item is in, and
/// learning that costs a lookup — so when no such list is set, don't.
internal fun needsMediaType(prefs: List<Pref>): Boolean =
    prefs.any {
        it.scope == "" && it.key != PREF_SUBS_KIND &&
            (it.key.startsWith("$PREF_SUBS.") || it.key.startsWith("$PREF_AUDIO."))
    }

/// Three-letter codes by their two-letter one: what Java knows, and the older
/// bibliographic spellings containers use, which it does not.
private val TWO_LETTER_CODES: Map<String, String> by lazy {
    // Java's own names for three languages that have since been renamed.
    val renamed = setOf("iw", "ji", "in")
    val terminological = Locale.getISOLanguages().filter { it.length == 2 && it !in renamed }
        .mapNotNull { code -> runCatching { Locale.forLanguageTag(code).isO3Language }.getOrNull()?.let { it to code } }
    val bibliographic = "alb sq arm hy baq eu bur my chi zh cze cs dut nl fre fr geo ka ger de gre el " +
        "ice is mac mk mao mi may ms per fa rum ro slo sk tib bo wel cy"
    terminological.toMap() + bibliographic.split(' ').chunked(2).associate { (three, two) -> three to two }
}

/// A tag's language, in its shortest spelling and without region or script.
private fun primaryLanguage(tag: String): String =
    tag.lowercase().substringBefore('-').substringBefore('_').let { TWO_LETTER_CODES[it] ?: it }

/// `en`, `eng` and `en-GB` are the same wish. `fi` and `fil` are not.
internal fun langEq(have: String?, want: String): Boolean =
    !have.isNullOrEmpty() && primaryLanguage(have) == primaryLanguage(want)

/// `#N` — the spelling for a track no language can name.
private fun exactIndex(value: String?, count: Int): Int? =
    value?.removePrefix("#")?.toIntOrNull()?.takeIf { value.startsWith("#") && it in 0 until count }

/// Which audio stream this item opens with, by index into [audio] — the same
/// index `StartSessionRequest.audioTrack` selects by. Track 0 when nothing
/// says otherwise, which is what the hub would have picked anyway.
internal fun resolveAudioTrack(
    prefs: List<Pref>,
    seriesId: String,
    sourceScope: String?,
    mediaType: String,
    originalLanguage: String?,
    audio: List<ClientAudioStream>,
): Int {
    // Most specific first: this SOURCE's exact track, since two English
    // tracks - feature and commentary - are common and language cannot
    // express the choice.
    sourceScope?.let { exactIndex(prefValue(prefs, it, PREF_AUDIO_TRACK), audio.size)?.let { i -> return i } }
    val remembered = prefValue(prefs, seriesId, PREF_AUDIO)
    if (remembered != null) {
        exactIndex(remembered, audio.size)?.let { return it }
        audio.indexOfFirst { langEq(it.language, remembered) }.takeIf { it >= 0 }?.let { return it }
    }
    // `original` is the standing backstop: the implicit final entry of every
    // audio wishlist, and the whole list when none is set.
    val wish = prefValue(prefs, "", "$PREF_AUDIO.$mediaType")
        .orEmpty()
        .split(',')
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() }
        .toMutableList()
    if (!wish.contains("original")) wish.add("original")
    for (want in wish) {
        val language = if (want == "original") originalLanguage else want
        if (language.isNullOrEmpty()) continue
        audio.indexOfFirst { langEq(it.language, language) }.takeIf { it >= 0 }?.let { return it }
    }
    return 0
}

/// What an audio pick writes to the series' memory: the language, which is
/// what carries across episodes whose track order differs, or `#N` for a
/// track that declares none.
internal fun rememberedAudioValue(track: ClientAudioStream?, index: Int): String =
    track?.language?.lowercase()?.takeIf { it.isNotEmpty() } ?: "#$index"

/// A bitmap track: its cues are pictures, not text.
internal val IMAGE_FORMATS = setOf("pgs", "vobsub", "dvdsub")

/// Deliveries this client renders itself. A wishlist never auto-picks a
/// burn: that's a server-side video encode, which is not what "I watch this
/// in English" asks for. Burns stay explicit picks.
private val CLIENT_RENDERED = setOf("text", "ass", "overlay")

/// What a track covers, by the hub's own flags; its name is not one.
internal enum class SubtitleKind(val value: String) {
    REGULAR("regular"),
    SDH("sdh"),
    FORCED("forced"),
}

/// A forced SDH track is still only some of the dialogue, so forced wins.
internal fun subtitleKind(track: SubtitleTrack): SubtitleKind = when {
    track.forced -> SubtitleKind.FORCED
    track.hearingImpaired -> SubtitleKind.SDH
    else -> SubtitleKind.REGULAR
}

/// The order a language wish tries the types in: the preferred one, the other,
/// and forced as the last reading it accepts.
internal fun subtitleKindOrder(prefs: List<Pref>): List<SubtitleKind> =
    if (prefValue(prefs, "", PREF_SUBS_KIND) == SubtitleKind.SDH.value) {
        listOf(SubtitleKind.SDH, SubtitleKind.REGULAR, SubtitleKind.FORCED)
    } else {
        listOf(SubtitleKind.REGULAR, SubtitleKind.SDH, SubtitleKind.FORCED)
    }

private fun prefValue(prefs: List<Pref>, scope: String, key: String): String? =
    prefs.firstOrNull { it.scope == scope && it.key == key }?.value

/// What this item opens with — [seriesId] is the item's parent id, or its own
/// id when it has no parent, and [sourceScope] is [sourcePreferenceScope] for
/// the negotiated source (null when no source is known yet, which simply skips
/// the exact layer).
internal fun resolveSubtitlePick(
    prefs: List<Pref>,
    seriesId: String,
    sourceScope: String?,
    mediaType: String,
    tracks: List<SubtitleTrack>,
): SubtitlePick {
    // Top precedence: this SOURCE's exact remembered row, honoured only while
    // it's still a track this client can be served. Track ids can be negative
    // (the hub numbers embedded streams that way), so parse signed.
    val exactId = sourceScope?.let { prefValue(prefs, it, PREF_SUBS_TRACK) }?.toLongOrNull()
    tracks.firstOrNull { it.id == exactId && it.delivery != "none" }?.let { return SubtitlePick.Track(it.id) }

    // The series' memory answers alone when it has one: a standing choice for
    // a title beats the account's settings, which is what makes "this show in
    // Japanese" stick without touching them. A bare number is an old track
    // pick, which names nothing in another file.
    val remembered = prefValue(prefs, seriesId, PREF_SUBS)?.trim()?.lowercase()
        ?.takeUnless { it.isEmpty() || it.startsWith("#") || it.toLongOrNull() != null }
    val off = remembered == SubtitlePick.OFF
    val mode = prefValue(prefs, "", "$PREF_SUBS_MODE.$mediaType")
    val wishlist = when {
        off -> emptyList()
        remembered != null -> listOf(remembered)
        mode == "on" -> languageList(prefValue(prefs, "", "$PREF_SUBS.$mediaType"))
        else -> emptyList()
    }
    // A language the title remembers and this item lacks is no kind of off, so
    // what happens then is the standing mode's to say.
    val none = (if (off) prefValue(prefs, seriesId, PREF_SUBS_MODE) else mode) == SubtitlePick.NONE
    pickSubtitleTrack(wishlist, tracks, subtitleKindOrder(prefs))?.let { return SubtitlePick.Track(it.id) }
    return if (none) SubtitlePick.None else SubtitlePick.ForcedOnly
}

/// A stored, comma-separated language list.
private fun languageList(stored: String?): List<String> =
    stored.orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }

/// Codes that name no one language: undetermined, multiple, uncoded, none.
private val UNKNOWN_LANGUAGES = setOf("und", "mul", "mis", "zxx")

/// The forced track that belongs with the audio being played, or null.
///
/// Forced lines are the ones THIS audio leaves unexplained, so the audio's
/// language is the only one that can ask for them: English signs over Japanese
/// dialogue nobody translated help no one. Two unknown languages are not a
/// match either, they are two things nobody knows.
internal fun forcedSubtitleTrack(tracks: List<SubtitleTrack>, audioLanguage: String?): SubtitleTrack? {
    val spoken = audioLanguage?.lowercase()
    if (spoken.isNullOrEmpty() || spoken in UNKNOWN_LANGUAGES) return null
    return tracks
        .filter { it.forced && showsUnasked(it) && langEq(it.language, spoken) }
        // One that also describes sounds is the second choice, and pictures
        // come after text.
        .minWithOrNull(compareBy({ it.hearingImpaired }, { it.format.lowercase() in IMAGE_FORMATS }, ::fidelity))
}

/// The track on screen for [pick], given the [forced] one for the audio.
internal fun shownSubtitleTrack(pick: SubtitlePick, tracks: List<SubtitleTrack>, forced: SubtitleTrack?): SubtitleTrack? =
    when (pick) {
        is SubtitlePick.Track -> tracks.firstOrNull { it.id == pick.id }
        SubtitlePick.ForcedOnly -> forced
        SubtitlePick.None -> null
    }

/// Tracks that may be shown without being asked for by name: never a burn
/// (see [CLIENT_RENDERED]), never a commentary.
private fun showsUnasked(track: SubtitleTrack): Boolean = !track.commentary && track.delivery in CLIENT_RENDERED

/// How faithful a delivery is, best first: this client's own ASS renderer,
/// then a server-rasterised overlay, then flattened text.
private fun fidelity(track: SubtitleTrack): Int = when (track.delivery) {
    "ass" -> 0
    "overlay" -> 1
    else -> 2
}

/// The first track a wishlist would choose, or null. Within one language the
/// viewer's type order ([kindOrder]) decides first; a type the file lacks
/// falls through to the next. Within one type the BEST reading wins rather
/// than whichever row the listing happened to put first (see [fidelity]) —
/// otherwise a client with ASS masked off takes the flattened VTT and never
/// notices the rasterised track behind it. A commentary track is never what
/// a language wish means.
internal fun pickSubtitleTrack(
    wishlist: List<String>,
    tracks: List<SubtitleTrack>,
    kindOrder: List<SubtitleKind>,
): SubtitleTrack? {
    val eligible = tracks.filter { showsUnasked(it) && it.format.lowercase() !in IMAGE_FORMATS }
    val rank = compareBy<SubtitleTrack>({ kindOrder.indexOf(subtitleKind(it)) }, ::fidelity)
    for (want in wishlist) {
        val candidates = if (want == "any") {
            eligible
        } else {
            eligible.filter { langEq(it.language, want) }
        }
        candidates.minWithOrNull(rank)?.let { return it }
    }
    return null
}

/// How a track's language is remembered: `any` when it declares none.
internal fun rememberedLanguage(track: SubtitleTrack): String = (track.language ?: "any").lowercase()

/// What a pick writes, in the two layers the web client uses: the series
/// remembers the LANGUAGE, which is what carries into the next episode, or
/// which kind of off; and this source remembers the exact row, the only
/// spelling that can name a downloaded or OCR track. An empty value deletes
/// the row.
internal fun subtitlePickPrefs(
    pick: SubtitlePick,
    tracks: List<SubtitleTrack>,
    seriesId: String,
    sourceScope: String?,
): List<Pref> = buildList {
    val track = (pick as? SubtitlePick.Track)?.let { picked -> tracks.firstOrNull { it.id == picked.id } }
    add(Pref(seriesId, PREF_SUBS, track?.let(::rememberedLanguage) ?: SubtitlePick.OFF))
    // Which off it is only matters while it is off, so a track leaves it alone.
    if (track == null) {
        add(Pref(seriesId, PREF_SUBS_MODE, if (pick == SubtitlePick.None) SubtitlePick.NONE else ""))
    }
    sourceScope?.let { add(Pref(it, PREF_SUBS_TRACK, track?.id?.toString().orEmpty())) }
}

/// The track the next episode opens with when the one before it was
/// watched with [carried] — a [rememberedLanguage], since a track id names a
/// position in one file and lands on whatever language sits there in the next.
/// Null when this episode doesn't have that language.
/// Unlike a wishlist, this follows a pick the viewer just made, so a
/// bitmap track rendered client-side counts too: someone watching English
/// PGS wants English PGS in the next episode, not nothing.
internal fun carriedSubtitleTrack(
    carried: String,
    tracks: List<SubtitleTrack>,
    kindOrder: List<SubtitleKind>,
): SubtitleTrack? {
    pickSubtitleTrack(listOf(carried), tracks, kindOrder)?.let { return it }
    return tracks.filter {
        !it.commentary && it.delivery == "overlay" &&
            (carried == "any" || langEq(it.language, carried))
    }.minByOrNull { kindOrder.indexOf(subtitleKind(it)) }
}
