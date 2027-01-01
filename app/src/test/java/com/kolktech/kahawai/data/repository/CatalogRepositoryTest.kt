package com.kolktech.kahawai.data.repository

import com.kolktech.kahawai.data.network.ApiClient
import com.kolktech.kahawai.data.network.dto.ArtworkKind
import com.kolktech.kahawai.data.network.dto.CapabilityProfile
import com.kolktech.kahawai.data.network.dto.Credit
import com.kolktech.kahawai.data.network.dto.TargetDuration
import com.kolktech.kahawai.testutil.searchAnswer
import com.kolktech.kahawai.testutil.buildTestApiService
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException

class CatalogRepositoryTest {

    private lateinit var server: MockWebServer
    private lateinit var repository: CatalogRepository

    private val profile = CapabilityProfile(
        containers = listOf("mp4"),
        video = emptyList(),
        audio = listOf("aac"),
        maxAudioChannels = 2,
        hdr = false,
        assRender = false,
        graphicsOverlay = false,
        targetDuration = TargetDuration.Accurate,
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        repository = CatalogRepository({ buildTestApiService(server) })
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `libraries deserializes snake_case response and hits the right path`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """[{"id":"1","name":"Movies","media_type":"movies","collection_ids":["c1"]}]""",
            ),
        )

        val result = repository.libraries()

        assertEquals(1, result.size)
        assertEquals("Movies", result[0].name)
        assertEquals("movies", result[0].mediaType)
        assertEquals(listOf("c1"), result[0].collectionIds)
        assertEquals("/api/v1/catalogue/libraries", server.takeRequest().path)
    }

    @Test
    fun `items asks for one library's items and maps the identity shape onto a row`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {"libraries":[{"library":{"id":"lib1","name":"Movies","media_type":"movies"},"items":{
                  "items":[{
                    "id":"i1","kind":"movie","media_type":"movies","title":"Arrival",
                    "representative_id":"c1:1","copy_ids":["c1:1","c2:9"],
                    "metadata":{"description":{"release_date":"2016-11-11"},"provenance":{}},
                    "played":false
                  }],
                  "total":1,"limit":20,"offset":0
                }}]}
                """.trimIndent(),
            ),
        )

        val result = repository.items(library = "lib1", q = "arrival", sort = "title", limit = 20, offset = 0)

        assertEquals(1, result.total)
        val row = result.items[0]
        assertEquals("Arrival", row.title)
        // The library is navigation context the response never repeats.
        assertEquals("lib1", row.libraryId)
        // `sources` is how many copies back the identity.
        assertEquals(2, row.sources)
        assertEquals("2016-11-11", row.premiered)
        assertEquals(
            // One library and one kind of the catalogue's single listing.
            "/api/v1/catalogue/search?q=arrival&libraries=lib1&kinds=items&sort=title&limit=20&offset=0",
            server.takeRequest().path,
        )
    }

    @Test
    fun `item maps a child onto the flat row the UI reads`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id":"show1","kind":"series","media_type":"series","title":"Show",
                  "representative_id":"c1:1","copy_ids":["c1:1"],
                  "metadata":{"description":{},"provenance":{}},
                  "child":{
                    "id":"child1:ep1","parent_id":"show1","representative_id":"c1:5",
                    "title":"Pilot","position":{"kind":"episode","season":1,"episode":1},
                    "source_count":1,"metadata":{"description":{},"provenance":{}}
                  },
                  "parent_title":"Show","sources":[],"chapters":[],"copies":[],
                  "resume_position_ms":120000,"resume_duration_ms":2400000,"played":false
                }
                """.trimIndent(),
            ),
        )

        val result = repository.item("lib1", "child1:ep1")

        assertEquals("/api/v1/catalogue/libraries/lib1/items/child1:ep1", server.takeRequest().path)
        // A child reports as an episode even though the identity is a series.
        assertEquals("episode", result.kind)
        assertEquals("Pilot", result.title)
        assertEquals(1, result.season)
        assertEquals(1, result.episode)
        assertEquals("show1", result.parentId)
        assertEquals("Show", result.parentTitle)
        assertEquals("lib1", result.libraryId)
        assertEquals(120000L, result.resumePositionMs)
    }

    @Test
    fun `queryItem sends QUERY method with request body and parses negotiated`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id":"i1","kind":"movie","media_type":"movies","title":"Arrival",
                  "representative_id":"c1:1","copy_ids":["c1:1"],
                  "metadata":{"description":{},"provenance":{}},
                  "sources":[],"chapters":[],"copies":[],"segments":[],
                  "subtitle_source":{"media_entry_id":"e1","source_version":"v1"},
                  "negotiated":{
                    "mode":"direct","cost":"free","subtitles":[],
                    "streams":{"video":"direct","audio":"direct","subtitles":[]},
                    "target_duration_secs":6
                  }
                }
                """.trimIndent(),
            ),
        )

        val result = repository.queryItem("lib1", "i1", profile, audioTrack = 1, videoTrack = 0, subtitleTrack = 7L)

        val recorded = server.takeRequest()
        assertEquals("QUERY", recorded.method)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/i1", recorded.path)
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"audio_track\":1"))
        assertTrue(body.contains("\"subtitle_track\":7"))
        assertEquals("direct", result.negotiated?.mode)
        assertEquals(6, result.negotiated?.targetDurationSecs)
        // What a subtitle search has to be bound to.
        assertEquals("e1", result.subtitleSource?.mediaEntryId)
    }

    @Test
    fun `children folds the separate watch map back onto each child`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "children":[
                    {"id":"child1:ep1","parent_id":"show1","representative_id":"c1:5","title":"Pilot",
                     "position":{"kind":"episode","season":1,"episode":1},"source_count":1,
                     "metadata":{"description":{},"provenance":{}}},
                    {"id":"child1:ep2","parent_id":"show1","representative_id":"c1:6","title":"Two",
                     "position":{"kind":"episode","season":1,"episode":2},"source_count":1,
                     "metadata":{"description":{},"provenance":{}}}
                  ],
                  "groups":[],"total":2,"limit":50,"offset":0,
                  "watch":{"child1:ep1":{"played":true,"resume_position_ms":0}}
                }
                """.trimIndent(),
            ),
        )

        val result = repository.children("lib1", "show1")

        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/children", server.takeRequest().path)
        assertEquals(listOf("child1:ep1", "child1:ep2"), result.map { it.id })
        assertTrue(result[0].played)
        // No watch row means unwatched, not missing.
        assertEquals(false, result[1].played)
        assertEquals(listOf(1, 2), result.map { it.episode })
    }

    @Test
    fun `a list says of every kind whether it is watched`() = runTest {
        fun row(id: String, kind: String, watch: String) =
            """{"id":"$id","kind":"$kind","media_type":"movies","title":"$id","representative_id":"c1:$id",$watch}"""
        val rows = listOf(
            row("film", "movie", """"played":true"""),
            row("show", "series", """"played":true"""),
            row("halfway", "movie", """"played":false,"resume_position_ms":60000,"resume_duration_ms":120000"""),
        )
        server.enqueue(
            MockResponse().setBody(searchAnswer("lib1", """{"items":[${rows.joinToString()}],"total":3,"limit":20,"offset":0}""")),
        )

        val items = repository.items(library = "lib1").items

        assertEquals(listOf("film" to true, "show" to true, "halfway" to false), items.map { it.id to it.played })
        assertEquals(listOf(null, null, 60000L), items.map { it.resumePositionMs })
    }

    @Test
    fun `continue watching rows carry the library and point at the episode`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "items":[{
                    "id":"show1","kind":"series","media_type":"series","title":"Show",
                    "representative_id":"c1:1","copy_ids":["c1:1"],
                    "metadata":{"description":{},"provenance":{}},
                    "library_id":"lib1","parent_title":"Show",
                    "resume_position_ms":90000,"resume_duration_ms":2400000,"played":false,
                    "child":{
                      "id":"child1:ep3","parent_id":"show1","representative_id":"c1:7","title":"Three",
                      "position":{"kind":"episode","season":1,"episode":3},"source_count":1,
                      "metadata":{"description":{},"provenance":{}}
                    }
                  }],
                  "total":1,"limit":10,"offset":0
                }
                """.trimIndent(),
            ),
        )

        val result = repository.continueWatching(limit = 10)

        assertEquals("/api/v1/catalogue/continue-watching?limit=10", server.takeRequest().path)
        val row = result.items[0]
        // The row is the resumable episode, not the series it belongs to.
        assertEquals("child1:ep3", row.id)
        assertEquals("episode", row.kind)
        assertEquals("Three", row.title)
        assertEquals("Show", row.parentTitle)
        assertEquals("lib1", row.libraryId)
        assertEquals(90000L, row.resumePositionMs)
    }

    @Test
    fun `search asks every library in one request`() = runTest {
        val page = { id: String, title: String ->
            """
            {"items":[{"id":"$id","kind":"movie","media_type":"movies","title":"$title",
              "representative_id":"c:1","copy_ids":["c:1"],
              "metadata":{"description":{},"provenance":{}},"played":false}],
             "total":1,"limit":20,"offset":0}
            """.trimIndent()
        }
        server.enqueue(
            MockResponse().setBody(
                """{"libraries":[""" +
                    """{"library":{"id":"lib1","name":"Movies","media_type":"movies"},"items":${page("i1", "Arrival")}},""" +
                    """{"library":{"id":"lib2","name":"Series","media_type":"series"},"items":${page("i2", "Arrival II")}}""" +
                    """]}""",
            ),
        )

        val result = repository.search("arrival", limit = 20)

        assertEquals(2, result.items.size)
        assertEquals(2, result.total)
        // Each row still knows which library answered for it.
        assertEquals(listOf("lib1", "lib2"), result.items.map { it.libraryId })
        assertEquals("/api/v1/catalogue/search?q=arrival&kinds=items&limit=20", server.takeRequest().path)
        // One round trip, not one per library.
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `a title two libraries share is found once, in the first of them`() = runTest {
        fun row(id: String) =
            """{"id":"$id","kind":"movie","media_type":"movies","title":"$id","representative_id":"$id:1","copy_ids":["$id:1"],"metadata":{"description":{},"provenance":{}},"played":false}"""
        fun hits(library: String, vararg ids: String) =
            """{"library":{"id":"$library","name":"$library","media_type":"movies"},"items":{"items":[${ids.joinToString { row(it) }}],"total":${ids.size},"limit":2,"offset":0}}"""
        server.enqueue(
            MockResponse().setBody("""{"libraries":[${hits("lib1", "shared")},${hits("lib2", "shared", "own")}]}"""),
        )

        val result = repository.search("wolf", limit = 2)

        // The repeat does not use up a place under the limit either.
        assertEquals(listOf("shared" to "lib1", "own" to "lib2"), result.items.map { it.id to it.libraryId })
    }

    @Test
    fun `search fails as a whole when the hub cannot answer it`() = runTest {
        // All or nothing: results quietly missing a library would read as
        // fewer matches.
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"code":"unavailable","message":"busy"}"""))

        val failure = runCatching { repository.search("arrival", limit = 20) }.exceptionOrNull()

        assertTrue("$failure", failure is HttpException)
    }

    @Test
    fun `a library answered without its items is a contract break, not no matches`() = runTest {
        server.enqueue(
            MockResponse().setBody("""{"libraries":[{"library":{"id":"lib1","name":"Movies","media_type":"movies"}}]}"""),
        )

        val failure = runCatching { repository.items(library = "lib1") }.exceptionOrNull()

        assertTrue("$failure", failure is IllegalStateException)
    }

    @Test
    fun `setWatched targets the library-scoped route`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"updated":[{"item_id":"i1","position_ms":0,"played":true}]}""",
            ),
        )

        val update = repository.setWatched("lib1", "i1", played = true)

        val recorded = server.takeRequest()
        assertEquals("PUT", recorded.method)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/i1/watched", recorded.path)
        assertTrue(update.played)
        assertEquals(0L, update.positionMs)
    }

    @Test
    fun `subtitle search and download are bound to the rendition`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {"candidates":[{"provider":"opensubtitles","file_id":"f1","language":"en",
                  "release_name":"SDH","downloads":12,"hash_match":true}],
                 "quota":{"remaining":9,"total":10,"per_account":true}}
                """.trimIndent(),
            ),
        )
        server.enqueue(MockResponse().setBody("""{"track_id":77,"quota":{"remaining":8,"per_account":true}}"""))
        val source = com.kolktech.kahawai.data.network.dto.SubtitleSource("e1", "v1")

        val candidates = repository.searchSubtitles("lib1", "i1", source, listOf("en"))
        val trackId = repository.downloadSubtitle("lib1", "i1", source, "f1", "en")

        assertEquals("f1", candidates[0].fileId)
        assertTrue(candidates[0].hashMatch)
        assertEquals(77L, trackId)
        val searchRequest = server.takeRequest()
        assertEquals("/api/v1/catalogue/libraries/lib1/items/i1/subtitles/search", searchRequest.path)
        assertTrue(searchRequest.body.readUtf8().contains("\"media_entry_id\":\"e1\""))
        assertEquals("/api/v1/catalogue/libraries/lib1/items/i1/subtitles/download", server.takeRequest().path)
    }

    /// The end of a series is a JSON `null` body on a 200, not a 404.
    @Test
    fun `nextItem returns null at the end of a series`() = runTest {
        server.enqueue(MockResponse().setBody("null"))

        assertNull(repository.nextItem("lib1", "child1:last"))
        assertEquals("/api/v1/catalogue/libraries/lib1/items/child1:last/next", server.takeRequest().path)
    }

    @Test
    fun `nextItem maps the child the hub points at`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {"id":"child1:ep4","parent_id":"show1","representative_id":"c1:8","title":"Four",
                 "position":{"kind":"episode","season":1,"episode":4},"source_count":1,
                 "metadata":{"description":{},"provenance":{}}}
                """.trimIndent(),
            ),
        )

        val next = repository.nextItem("lib1", "child1:ep3")

        assertEquals("child1:ep4", next?.id)
        assertEquals(4, next?.episode)
        assertEquals("lib1", next?.libraryId)
    }

    @Test
    fun `item propagates HttpException on error response`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))

        val exception = assertThrows(HttpException::class.java) {
            kotlinx.coroutines.runBlocking { repository.item("lib1", "missing") }
        }
        assertEquals(404, exception.code())
    }

    @Test
    fun `artworkUrl is library-scoped and takes no version`() {
        mockkObject(ApiClient)
        every { ApiClient.baseUrlOrNull() } returns "http://hub.local/"
        try {
            assertEquals(
                "http://hub.local/api/v1/catalogue/libraries/lib1/items/i1/artwork?size=thumb",
                repository.artworkUrl("lib1", "i1", size = "thumb"),
            )
            assertEquals(
                "http://hub.local/api/v1/catalogue/libraries/lib1/items/i1/artwork",
                repository.artworkUrl("lib1", "i1", size = null),
            )
        } finally {
            unmockkObject(ApiClient)
        }
    }

    @Test
    fun `artworkUrl yields null rather than throwing while the server is unconfigured`() {
        mockkObject(ApiClient)
        every { ApiClient.baseUrlOrNull() } returns null
        try {
            assertNull(repository.artworkUrl("lib1", "i1", size = "card"))
        } finally {
            unmockkObject(ApiClient)
        }
    }

    @Test
    fun `season summaries retain artwork and keep only episode groups`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """{"seasons":[
                    {"kind":"episode","number":0,"total":3,"played":1,"metadata":{"description":{"artwork":["https://example/season.jpg"]},"provenance":{"artwork":"record"}}},
                    {"kind":"episode","number":null,"total":800,"played":10},
                    {"kind":"disc","number":1,"total":12}
                ]}""",
            ),
        )

        val groups = repository.seasons("lib1", "show1")

        assertEquals(listOf(0, null), groups.map { it.number })
        assertEquals("https://example/season.jpg", groups[0].metadata?.description?.artwork?.single())
        assertNull(groups[1].metadata)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/seasons", server.takeRequest().path)
    }

    @Test
    fun `old hubs read season summaries from the child groups`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setBody(
                """{"children":[],"groups":[
                    {"kind":"episode","number":1,"total":300,"played":2},
                    {"kind":"episode","number":2,"total":24},
                    {"kind":"track","number":1,"total":9}
                ],"total":324,"limit":1,"offset":0}""",
            ),
        )

        val groups = repository.seasons("lib1", "show1")

        assertEquals(listOf(1, 2), groups.map { it.number })
        assertEquals(300, groups[0].total)
        assertNull(groups[0].metadata)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/seasons", server.takeRequest().path)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/children?limit=1", server.takeRequest().path)
    }

    @Test
    fun `season authentication errors do not fall back`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        val error = assertThrows(HttpException::class.java) {
            kotlinx.coroutines.runBlocking { repository.seasons("lib1", "show1") }
        }

        assertEquals(401, error.code())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `season children page beyond 200 and retain each page's watch state`() = runTest {
        fun page(offset: Int, count: Int): String {
            val rows = (offset until offset + count).joinToString(",") { index ->
                """{"id":"child$index","parent_id":"show1","representative_id":"copy","title":"Episode $index","position":{"kind":"episode","season":2,"episode":${index + 1}}}"""
            }
            return """{"children":[$rows],"total":201,"limit":200,"offset":$offset,"watch":{"child200":{"played":true}}}"""
        }
        server.enqueue(MockResponse().setBody(page(0, 200)))
        server.enqueue(MockResponse().setBody(page(200, 1)))

        val children = repository.children("lib1", "show1", season = "2")

        assertEquals(201, children.size)
        assertTrue(children.last().played)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/seasons/2/items", server.takeRequest().path)
        assertEquals(
            "/api/v1/catalogue/libraries/lib1/items/show1/seasons/2/items?offset=200",
            server.takeRequest().path,
        )
    }

    @Test
    fun `old hubs use the legacy season filter without probing every page`() = runTest {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(
            MockResponse().setBody(
                """{"children":[{"id":"special1","title":"Special 1","parent_id":"show1","representative_id":"copy","position":{"kind":"episode","season":0,"episode":1}}],"total":2,"offset":0,"limit":1}""",
            ),
        )
        server.enqueue(
            MockResponse().setBody(
                """{"children":[{"id":"special2","title":"Special 2","parent_id":"show1","representative_id":"copy","position":{"kind":"episode","season":0,"episode":2}}],"total":2,"offset":1,"limit":1}""",
            ),
        )

        assertEquals(2, repository.children("lib1", "show1", season = "0").size)

        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/seasons/0/items", server.takeRequest().path)
        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/children?season=0", server.takeRequest().path)
        assertEquals(
            "/api/v1/catalogue/libraries/lib1/items/show1/children?season=0&offset=1",
            server.takeRequest().path,
        )
    }

    @Test
    fun `season item authentication failures do not fall back`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401))

        val error = assertThrows(HttpException::class.java) {
            kotlinx.coroutines.runBlocking { repository.children("lib1", "show1", season = "1") }
        }

        assertEquals(401, error.code())
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `empty unfinished pages fail instead of silently truncating episodes`() = runTest {
        server.enqueue(MockResponse().setBody("""{"children":[],"total":250,"offset":0}"""))

        assertThrows(IOException::class.java) {
            kotlinx.coroutines.runBlocking { repository.children("lib1", "show1", season = "absolute") }
        }

        assertEquals("/api/v1/catalogue/libraries/lib1/items/show1/seasons/absolute/items", server.takeRequest().path)
    }

    @Test
    fun `artworkUrl selects a season cover alongside or without a size`() {
        mockkObject(ApiClient)
        every { ApiClient.baseUrlOrNull() } returns "https://hub/"
        try {
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/show1/artwork?size=card&season=0",
                repository.artworkUrl("lib1", "show1", size = "card", season = "0"),
            )
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/show1/artwork?size=card&season=absolute",
                repository.artworkUrl("lib1", "show1", size = "card", season = "absolute"),
            )
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/show1/artwork?season=2",
                repository.artworkUrl("lib1", "show1", season = "2"),
            )
        } finally {
            unmockkObject(ApiClient)
        }
    }

    @Test
    fun `artworkUrl names a kind and castArtworkUrl a person`() {
        mockkObject(ApiClient)
        every { ApiClient.baseUrlOrNull() } returns "https://hub/"
        try {
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/show1/artwork?size=card&kind=logo",
                repository.artworkUrl("lib1", "show1", size = "card", kind = ArtworkKind.LOGO),
            )
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/child1:ep1/artwork?kind=backdrop",
                repository.artworkUrl("lib1", "child1:ep1", kind = ArtworkKind.BACKDROP),
            )
            assertEquals(
                "https://hub/api/v1/catalogue/libraries/lib1/items/show1/cast/tmdb:123/artwork?size=card1x",
                repository.castArtworkUrl("lib1", "show1", "tmdb:123", size = "card1x"),
            )
        } finally {
            unmockkObject(ApiClient)
        }
    }

    @Test
    fun `an episode carries its own still and cast but its show's logo and backdrop`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "id":"show1","kind":"series","media_type":"series","title":"Show",
                  "representative_id":"c1:1","copy_ids":["c1:1"],
                  "metadata":{"description":{
                    "artwork":["https://img/poster.jpg"],"logo":"https://img/logo.png",
                    "banner":"https://img/banner.jpg","backdrop":"https://img/backdrop.jpg"
                  },"provenance":{}},
                  "child":{
                    "id":"child1:ep1","parent_id":"show1","representative_id":"c1:5",
                    "title":"Pilot","position":{"kind":"episode","season":1,"episode":1},
                    "source_count":1,"metadata":{"description":{
                      "artwork":["https://img/still.jpg"],
                      "cast":[{"name":"A Person","role":"Lead","id":"tmdb:123","image":"https://img/a.jpg"},{"name":"No Photo"}]
                    },"provenance":{}}
                  },
                  "parent_title":"Show","sources":[],"chapters":[],"copies":[]
                }
                """.trimIndent(),
            ),
        )

        val metadata = repository.item("lib1", "child1:ep1").metadata!!

        assertEquals("https://img/logo.png", metadata.logo)
        assertEquals("https://img/backdrop.jpg", metadata.backdrop)
        assertEquals(Credit("A Person", "Lead", "tmdb:123", "https://img/a.jpg"), metadata.cast!![0])
        assertEquals(Credit("No Photo"), metadata.cast!![1])
    }

    @Test
    fun `a continue watching episode keeps its still and its show's backdrop`() = runTest {
        server.enqueue(
            MockResponse().setBody(
                """
                {
                  "items":[{
                    "id":"show1","kind":"series","media_type":"series","title":"Show",
                    "representative_id":"c1:1","copy_ids":["c1:1"],
                    "metadata":{"description":{"backdrop":"https://img/backdrop.jpg"},"provenance":{}},
                    "library_id":"lib1",
                    "child":{
                      "id":"child1:ep3","parent_id":"show1","representative_id":"c1:7","title":"Three",
                      "position":{"kind":"episode","season":1,"episode":3},"source_count":1,
                      "metadata":{"description":{"artwork":["https://img/still.jpg"]},"provenance":{}}
                    }
                  }],
                  "total":1,"limit":10,"offset":0
                }
                """.trimIndent(),
            ),
        )

        val row = repository.continueWatching(limit = 10).items[0]

        assertEquals("https://img/still.jpg", row.artwork)
        assertEquals("https://img/backdrop.jpg", row.backdrop)
    }
}
