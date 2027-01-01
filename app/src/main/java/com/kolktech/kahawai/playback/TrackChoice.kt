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
/// account's ordered wishlist for this kind of media.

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

/// The track this item opens with, or null for none — [seriesId] is the
/// item's parent id, or its own id when it has no parent, and [sourceScope]
/// is [sourcePreferenceScope] for the negotiated source (null when no source
/// is known yet, which simply skips the exact layer).
internal fun resolveSubtitleTrack(
    prefs: List<Pref>,
    seriesId: String,
    sourceScope: String?,
    mediaType: String,
    tracks: List<SubtitleTrack>,
): SubtitleTrack? {
    // Top precedence: this SOURCE's exact remembered row, honoured only while
    // it's still a track this client can be served. Track ids can be negative
    // (the hub numbers embedded streams that way), so parse signed.
    val exactId = sourceScope?.let { prefValue(prefs, it, PREF_SUBS_TRACK) }?.toLongOrNull()
    tracks.firstOrNull { it.id == exactId && it.delivery != "none" }?.let { return it }
    return pickSubtitleTrack(subtitleWishlist(prefs, seriesId, mediaType), tracks, subtitleKindOrder(prefs))
}

/// The languages to try, in order. The series' memory answers alone when it
/// has one — a standing choice for a title beats the account's list, which
/// is what makes "this show in Japanese" stick without touching Settings.
internal fun subtitleWishlist(prefs: List<Pref>, seriesId: String, mediaType: String): List<String> {
    // A bare number is an old track pick, which names nothing in another file.
    val remembered = prefValue(prefs, seriesId, PREF_SUBS)
        ?.takeUnless { it.startsWith("#") || it.toLongOrNull() != null }
    return when {
        remembered == "off" -> emptyList()
        !remembered.isNullOrBlank() -> listOf(remembered.lowercase())
        else -> prefValue(prefs, "", "subs.$mediaType")
            .orEmpty()
            .split(',')
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
    }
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

/// What a pick writes to the series' memory: a language, `any` for a track
/// that declares none, `off` for turning subtitles off — which is as much a
/// choice as any track, and has to survive into the next episode.
internal fun rememberedSubsValue(track: SubtitleTrack?): String =
    track?.let { (it.language ?: "any").lowercase() } ?: "off"

/// The track the next episode opens with when the one before it was
/// watched with [carried] — a [rememberedSubsValue], since a track id names
/// a position in one file and lands on whatever language sits there in the
/// next. Null for `off`, or when this episode doesn't have that language.
/// Unlike a wishlist, this follows a pick the viewer just made, so a
/// bitmap track rendered client-side counts too: someone watching English
/// PGS wants English PGS in the next episode, not nothing.
internal fun carriedSubtitleTrack(
    carried: String,
    tracks: List<SubtitleTrack>,
    kindOrder: List<SubtitleKind>,
): SubtitleTrack? {
    if (carried == "off") return null
    pickSubtitleTrack(listOf(carried), tracks, kindOrder)?.let { return it }
    return tracks.filter {
        !it.commentary && it.delivery == "overlay" &&
            (carried == "any" || langEq(it.language, carried))
    }.minByOrNull { kindOrder.indexOf(subtitleKind(it)) }
}

/// What a pick writes to this item's memory. Empty deletes the row, which is
/// what "no exact track here" means.
internal fun rememberedSubsTrackValue(track: SubtitleTrack?): String = track?.id?.toString() ?: ""
