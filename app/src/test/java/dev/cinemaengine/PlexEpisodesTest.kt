package dev.cinemaengine

import dev.cinemaengine.provider.plex.PlexEpisodes
import dev.cinemaengine.provider.plex.PlexItem
import dev.cinemaengine.provider.plex.PlexParser
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlexEpisodesTest {

    private fun episode(rk: String, season: Int, n: Int, watched: Boolean = false, offsetMs: Long? = null, extra: String = ""): PlexItem =
        PlexParser.item(
            JSONObject(
                """{"ratingKey":"$rk","type":"episode","title":"E$n","index":$n,"parentIndex":$season,"duration":2400000,
                "parentRatingKey":"s$season","grandparentRatingKey":"show"
                ${if (watched) ""","viewCount":1""" else ""}${offsetMs?.let { ""","viewOffset":$it""" } ?: ""}$extra}""",
            ),
        )

    private fun season(rk: String, n: Int, leaves: Int, viewed: Int): PlexItem =
        PlexParser.item(JSONObject("""{"ratingKey":"$rk","type":"season","title":"Season $n","index":$n,"leafCount":$leaves,"viewedLeafCount":$viewed}"""))

    @Test fun parsesParentKeysAndCreditsMarkers() {
        val e = episode(
            "1", 1, 1,
            extra = ""","Marker":[{"type":"intro","startTimeOffset":5000,"endTimeOffset":60000},
                {"type":"credits","startTimeOffset":2300000,"endTimeOffset":2400000,"final":true}]""",
        )
        assertEquals("s1", e.parentRatingKey)
        assertEquals("show", e.grandparentRatingKey)
        assertEquals(2, e.markers.size)
        assertEquals(true, e.markers[1].final)
        assertEquals(2_300_000L, e.markers[1].startMs)
    }

    @Test fun nextIsTheFollowingEpisodeAcrossSeasonsAndSkipsSpecials() {
        val list = listOf(episode("sp", 0, 1), episode("a", 1, 1), episode("b", 1, 2), episode("sp2", 0, 2), episode("c", 2, 1))
        assertEquals("b", PlexEpisodes.next(list, list[1])?.ratingKey)
        assertEquals("c", PlexEpisodes.next(list, list[2])?.ratingKey)
        assertNull(PlexEpisodes.next(list, list[4]))
        // Watching a special: the next item is next, special or not.
        assertEquals("a", PlexEpisodes.next(list, list[0])?.ratingKey)
        assertNull(PlexEpisodes.next(list, episode("unknown", 1, 9)))
    }

    @Test fun episodeGridStartsOnTheEpisodeToWatchNext() {
        // Nothing watched: the first.
        assertEquals(0, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1), episode("b", 1, 2))))
        // The one after the last watched.
        assertEquals(2, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1, true), episode("b", 1, 2, true), episode("c", 1, 3), episode("d", 1, 4))))
        // One in progress after it wins.
        assertEquals(2, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1, true), episode("b", 1, 2), episode("c", 1, 3, offsetMs = 60_000))))
        // Episode 1 skipped, 3 watched: the one after 3, not the gap.
        assertEquals(3, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1), episode("b", 1, 2), episode("c", 1, 3, true), episode("d", 1, 4))))
        // The last watched is the last episode: the first not watched.
        assertEquals(0, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1), episode("b", 1, 2, true))))
        // Everything watched: the first.
        assertEquals(0, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1, true), episode("b", 1, 2, true))))
    }

    @Test fun seasonGridStartsOnTheSeasonToWatchNextAndIgnoresSpecials() {
        assertEquals(1, PlexEpisodes.focusIndex(listOf(season("sp", 0, 3, 0), season("s1", 1, 10, 0), season("s2", 2, 10, 0))))
        assertEquals(2, PlexEpisodes.focusIndex(listOf(season("sp", 0, 3, 0), season("s1", 1, 10, 10), season("s2", 2, 10, 0))))
        assertEquals(2, PlexEpisodes.focusIndex(listOf(season("sp", 0, 3, 0), season("s1", 1, 10, 10), season("s2", 2, 10, 4), season("s3", 3, 10, 0))))
    }

    @Test fun otherListsStartAtTheFirst() {
        val film = PlexParser.item(JSONObject("""{"ratingKey":"f","type":"movie","title":"F","viewCount":1}"""))
        assertEquals(0, PlexEpisodes.focusIndex(listOf(film, film)))
        assertEquals(0, PlexEpisodes.focusIndex(listOf(episode("a", 1, 1, true), film)))
        assertEquals(0, PlexEpisodes.focusIndex(emptyList()))
    }

    @Test fun episodeNameIsTheTitleUnlessItIsMissingOrAFileName() {
        fun named(title: String, file: String = "/tv/Show/s01e03.mkv") = PlexParser.item(
            JSONObject("""{"ratingKey":"1","type":"episode","title":"$title","index":3,"parentIndex":1,"Media":[{"id":1,"Part":[{"id":1,"key":"/library/parts/1/1/file.mkv","file":"$file"}]}]}"""),
        )
        assertEquals("The Signal", named("The Signal").episodeName)
        assertEquals("Episode 3", named("ep1.mkv").episodeName)
        assertEquals("Episode 3", named("s01e03").episodeName)
        assertEquals("Episode 3", named("").episodeName)
        assertEquals("Episode 3", named("Episode 3").episodeName)
    }

    @Test fun creditsStartFromMarkerThenChapterThenFallback() {
        val marked = episode(
            "1", 1, 1,
            extra = ""","Marker":[{"type":"credits","startTimeOffset":1200000,"endTimeOffset":1260000},
                {"type":"credits","startTimeOffset":2310000,"endTimeOffset":2400000,"final":true}]""",
        )
        assertEquals(2_310_000L, PlexEpisodes.creditsStart(marked, 2_400_000, emptyList())?.ms)
        val plain = episode("2", 1, 2)
        val chapters = listOf(0L to "Credits", 600_000L to "Chapter 2", 2_280_000L to "End Credits")
        assertEquals(2_280_000L, PlexEpisodes.creditsStart(plain, 2_400_000, chapters)?.ms)
        // An opening "Credits" chapter in the first half doesn't count.
        assertEquals(2_370_000L, PlexEpisodes.creditsStart(plain, 2_400_000, listOf(0L to "Opening credits"))?.ms)
        // No duration, or too short for the fixed fallback.
        assertNull(PlexEpisodes.creditsStart(plain, null, chapters))
        assertNull(PlexEpisodes.creditsStart(plain, 100_000, emptyList()))
    }
}
