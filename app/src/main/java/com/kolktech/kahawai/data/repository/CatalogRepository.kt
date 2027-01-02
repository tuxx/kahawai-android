package com.kolktech.kahawai.data.repository

import com.kolktech.kahawai.data.network.ApiClient
import com.kolktech.kahawai.data.network.ApiService
import com.kolktech.kahawai.data.network.apiJson
import com.kolktech.kahawai.data.network.dto.CapabilityProfile
import com.kolktech.kahawai.data.network.dto.CatalogueChildGroup
import com.kolktech.kahawai.data.network.dto.Item
import com.kolktech.kahawai.data.network.dto.ItemDetail
import com.kolktech.kahawai.data.network.dto.ItemQueryRequest
import com.kolktech.kahawai.data.network.dto.FeedItems
import com.kolktech.kahawai.data.network.dto.ItemsResponse
import com.kolktech.kahawai.data.network.dto.LibraryChild
import com.kolktech.kahawai.data.network.dto.LibrarySummary
import com.kolktech.kahawai.data.network.dto.SubtitleCandidate
import com.kolktech.kahawai.data.network.dto.SubtitleDownloadRequest
import com.kolktech.kahawai.data.network.dto.SubtitleSearchRequest
import com.kolktech.kahawai.data.network.dto.SubtitleSource
import com.kolktech.kahawai.data.network.dto.WatchUpdate
import com.kolktech.kahawai.data.network.dto.WatchedRequest
import com.kolktech.kahawai.data.network.dto.toDetail
import com.kolktech.kahawai.data.network.dto.toItem
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.JsonNull
import retrofit2.HttpException
import java.io.IOException

/// [api] is built lazily, not eagerly at construction: this repository is
/// `remember`ed once at the top of the nav graph, which composes (and
/// thus constructs this) before the user has necessarily been through
/// Setup — an eager [ApiClient.apiService] call would hit
/// [ApiClient.baseUrl]'s "hub server not configured yet" throw on every
/// first launch, well before the Setup screen ever renders. Deferring
/// construction to first actual use means it only runs once a hub is
/// configured, since every suspend fun below is only reachable from
/// screens gated behind Setup.
///
/// Every catalogue call is library-scoped now (the hub's mediadb rewrite),
/// so `library` is a required argument throughout rather than an optional
/// filter. The wire shapes are mapped to the flat [Item]/[ItemDetail] the
/// UI speaks — see the mappers in dto/Catalog.kt.
class CatalogRepository(apiProvider: () -> ApiService = { ApiClient.apiService() }) {
    private val api: ApiService by lazy(apiProvider)

    suspend fun libraries(): List<LibrarySummary> = api.libraries()

    suspend fun items(
        library: String,
        q: String? = null,
        sort: String? = null,
        artist: String? = null,
        limit: Int? = null,
        offset: Int? = null,
    ): ItemsResponse {
        val page = api.search(
            q = q,
            libraries = library,
            kinds = "items",
            sort = sort,
            artist = artist,
            limit = limit,
            offset = offset,
        ).libraries.singleOrNull { it.library.id == library }?.items
            // The hub answers every library it was asked for, with every
            // kind asked for: a hole here is a contract break, not "no
            // matches".
            ?: throw IllegalStateException("the hub answered without items for library $library")
        return ItemsResponse(
            items = page.items.map { it.toItem(library) },
            total = page.total,
            limit = page.limit,
            offset = page.offset,
        )
    }

    /// Every library the viewer may see, searched in ONE request: the hub
    /// asks each library concurrently and answers them together, so a slow
    /// link pays one round trip rather than one per library. [limit] caps
    /// each library's hits on the hub and the merged list here; `total` is
    /// the sum of what the libraries reported, a count of matches and not of
    /// the rows returned once [limit] truncates them.
    ///
    /// Libraries can share a collection, and each of them then reports its
    /// titles. Such a title is one result, opened through the first library
    /// that has it. `total` still counts it once per library.
    ///
    /// All or nothing: a library the hub can't answer fails the search,
    /// rather than results quietly missing a library reading as fewer
    /// matches.
    suspend fun search(q: String, limit: Int? = null): ItemsResponse {
        val pages = api.search(q = q, kinds = "items", limit = limit).libraries.mapNotNull { hits ->
            hits.items?.let { page -> hits.library.id to page }
        }
        val merged = pages.flatMap { (library, page) -> page.items.map { it.toItem(library) } }
            .distinctBy { it.id }
        return ItemsResponse(
            items = limit?.let { merged.take(it) } ?: merged,
            total = pages.sumOf { (_, page) -> page.total },
            limit = limit ?: merged.size,
            offset = 0,
        )
    }

    suspend fun continueWatching(library: String? = null, limit: Int? = null, offset: Int? = null): ItemsResponse =
        api.continueWatching(library, limit, offset).toItemsResponse()

    suspend fun upNext(library: String? = null, limit: Int? = null, offset: Int? = null): ItemsResponse =
        api.upNext(library, limit, offset).toItemsResponse()

    private fun FeedItems.toItemsResponse() = ItemsResponse(
        items = items.map { it.toItem() },
        total = total,
        limit = limit,
        offset = offset,
    )

    suspend fun item(library: String, id: String): ItemDetail = api.item(library, id).toDetail(library)

    /// Where a series is up to, from the same two feeds the home screen
    /// shows: an episode left partway through, else the one after the last
    /// finished. Null for a series in neither — not started, or done.
    suspend fun seriesNextUp(library: String, seriesId: String): Item? = coroutineScope {
        val inProgress = async { continueWatching(library, limit = FEED_SCAN_LIMIT).items }
        val upNext = async { upNext(library, limit = FEED_SCAN_LIMIT).items }
        inProgress.await().firstOrNull { it.parentId == seriesId && it.kind == "episode" }
            ?: upNext.await().firstOrNull { it.parentId == seriesId && it.kind == "episode" }
    }

    /// A season's first episode, without paging through the rest of it.
    suspend fun firstEpisode(library: String, id: String, season: String): Item? {
        val page = api.seasonItems(library, id, season, limit = 1)
        return page.children.firstOrNull()?.let { it.toItem(library, page.watch[it.id]) }
    }

    /// The item viewer's call: what this client would actually be served,
    /// negotiated against [profile]. Carries the subtitle track list (with
    /// delivery), the skip segments and the
    /// [com.kolktech.kahawai.data.network.dto.SubtitleSource] a subtitle
    /// search must be bound to — see [com.kolktech.kahawai.data.network.ApiService.itemQuery].
    suspend fun queryItem(
        library: String,
        id: String,
        profile: CapabilityProfile,
        audioTrack: Int = 0,
        videoTrack: Int = 0,
        subtitleTrack: Long? = null,
        sourceId: Int? = null,
        /// Per-source audio preferences, so the hub ranks each copy on the
        /// audio it would actually be played with — see
        /// [com.kolktech.kahawai.playback.negotiatePlayback].
        sourceAudioTracks: Map<String, Int>? = null,
    ): ItemDetail = api.itemQuery(
        library,
        id,
        ItemQueryRequest(
            profile = profile,
            audioTrack = audioTrack,
            videoTrack = videoTrack,
            subtitleTrack = subtitleTrack,
            sourceId = sourceId,
            sourceAudioTracks = sourceAudioTracks,
        ),
    ).toDetail(library)

    /// Episodes of a series / tracks of an album. Watch state arrives
    /// alongside the children rather than on them, and is folded in here.
    suspend fun children(library: String, id: String, season: String? = null): List<Item> {
        val items = mutableListOf<Item>()
        var offset = 0
        var legacySeasonRoute = false
        do {
            val page = if (season == null || legacySeasonRoute) {
                api.children(library, id, season = season, offset = offset.takeIf { it > 0 })
            } else {
                try {
                    api.seasonItems(library, id, season, offset = offset.takeIf { it > 0 })
                } catch (error: HttpException) {
                    // Hubs predating the nested route still support the query filter.
                    // Probe once; later pages stay on the route that actually exists.
                    if (error.code() != 404 || offset != 0) throw error
                    legacySeasonRoute = true
                    api.children(library, id, season = season)
                }
            }
            if (page.offset != offset || (page.children.isEmpty() && offset < page.total)) {
                throw IOException("Incomplete episode page; try again")
            }
            items += page.children.map { it.toItem(library, page.watch[it.id]) }
            offset += page.children.size
        } while (offset < page.total)
        return items
    }

    /// Older hubs expose the same summaries beside their child pages. Only
    /// a missing route qualifies for fallback; authentication and server
    /// failures remain errors rather than silently empty season grids.
    /// Only episode groups are seasons; disc groups never reach the caller.
    suspend fun seasons(library: String, id: String): List<CatalogueChildGroup> {
        val groups = try {
            api.seasons(library, id).seasons
        } catch (error: HttpException) {
            if (error.code() != 404) throw error
            api.children(library, id, limit = 1).groups
        }
        return groups.filter { it.kind == "episode" }
    }

    /// The episode after [id] in the same series, or null at the end of it
    /// — which the hub answers with a JSON `null` body on a 200, not a 404.
    suspend fun nextItem(library: String, id: String): Item? =
        api.nextItem(library, id).takeIf { it !is JsonNull }
            ?.let { apiJson.decodeFromJsonElement(LibraryChild.serializer(), it).toItem(library) }

    /// Ticks [id] watched or unwatched without playing it — the detail
    /// page's "Mark watched" toggle. Returns this item's own update
    /// (there's always exactly one, since no batch `items` is sent).
    suspend fun setWatched(library: String, id: String, played: Boolean): WatchUpdate =
        api.setWatched(library, id, WatchedRequest(played = played)).updated.first { it.itemId == id }

    /// Subtitle search and download spend a shared, rate-limited provider
    /// quota, and are bound to the physical rendition [source] names — read
    /// it off the QUERY response ([ItemDetail.subtitleSource]) rather than
    /// constructing one.
    suspend fun searchSubtitles(
        library: String,
        id: String,
        source: SubtitleSource,
        languages: List<String> = emptyList(),
    ): List<SubtitleCandidate> =
        api.searchSubtitles(library, id, SubtitleSearchRequest(source, languages)).candidates

    suspend fun downloadSubtitle(
        library: String,
        id: String,
        source: SubtitleSource,
        fileId: String,
        language: String? = null,
    ): Long = api.downloadSubtitle(library, id, SubtitleDownloadRequest(source, fileId, language)).trackId

    suspend fun deleteSubtitle(library: String, id: String, trackId: Long) =
        api.deleteSubtitle(library, id, trackId)

    /// `size` is one of the hub's named sizes ("thumb", "card"); null
    /// serves the original. Artwork is library-scoped like everything else
    /// now, and the hub no longer takes a version parameter — it keys its
    /// own cache off the resolved artwork instead.
    ///
    /// Called from composition (Coil's `model`), so it must not throw:
    /// null falls through to Coil as "no image" rather than crashing the
    /// screen that's still on-screen while the server gets unconfigured
    /// (e.g. mid "change server" navigation).
    ///
    /// `season` selects a season's own cover, using the same selector as
    /// [children]: a season number, or "absolute" for the absolute-numbered
    /// group. Null asks for the item's own artwork.
    ///
    /// `kind` is one of [ArtworkKind]; null is the poster (an episode's
    /// still). The other kinds are served from the hub's cache only, so ask
    /// for one only when the description names a source for it.
    fun artworkUrl(
        libraryId: String,
        id: String,
        size: String? = null,
        season: String? = null,
        kind: String? = null,
    ): String? {
        val base = ApiClient.baseUrlOrNull() ?: return null
        val query = listOfNotNull(size?.let { "size=$it" }, season?.let { "season=$it" }, kind?.let { "kind=$it" })
            .joinToString("&")
            .let { if (it.isEmpty()) "" else "?$it" }
        return "${base}api/v1/catalogue/libraries/$libraryId/items/$id/artwork$query"
    }

    /// An episode's own artwork asks the hub for its still, which is a 404
    /// when it has none: without one, [hasStill] false, this asks for its
    /// season's cover instead, which the hub itself falls back to the show's
    /// poster for. A null [season] is the absolute-numbered group.
    fun episodeArtworkUrl(
        libraryId: String,
        id: String,
        parentId: String?,
        season: Int?,
        hasStill: Boolean,
        size: String? = "card",
    ): String? = if (hasStill || parentId == null) {
        artworkUrl(libraryId, id, size)
    } else {
        artworkUrl(libraryId, parentId, size, season = season?.toString() ?: "absolute")
    }

    /// A cast member's headshot. `person` is the credit's provider-qualified
    /// id; the hub only serves people in this item's own resolved cast (an
    /// episode's means its show's), and only from its cache.
    fun castArtworkUrl(libraryId: String, id: String, person: String, size: String? = null): String? {
        val base = ApiClient.baseUrlOrNull() ?: return null
        val query = size?.let { "?size=$it" } ?: ""
        return "${base}api/v1/catalogue/libraries/$libraryId/items/$id/cast/$person/artwork$query"
    }

    private companion object {
        /// How far into each feed to look for one series. The feeds hold
        /// one entry per series in progress, so this is generous.
        const val FEED_SCAN_LIMIT = 100
    }
}
