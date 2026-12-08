package app.autplay.application.library

import app.autplay.application.server.RemoteLibraryEntry
import java.net.URLEncoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class MusicShareTest {
    private val token = "52c2bb03-a87a-4a2d-a91d-5b3bce9adfdc"
    private val url = "https://api.autplay.win:9443/api/v1/music-shares/$token"

    @Test
    fun acceptsTheAppLinkAndBrowserHandoffOnlyForMusicSharePaths() {
        val link = requireNotNull(MusicShareLink.parse(url))
        assertEquals(token, link.token)
        assertEquals(link, MusicShareLink.parse("autplay://music-share?url=" + URLEncoder.encode(url, "UTF-8")))
        assertNull(MusicShareLink.parse(url.replace("https:", "http:")))
        assertNull(MusicShareLink.parse(url.replace("music-shares", "playlist-shares")))
        assertNull(MusicShareLink.parse("$url/metadata"))
        assertNull(MusicShareLink.parse("$url?token=other"))
        assertNull(MusicShareLink.parse(url.replace("api.autplay.win", "name@api.autplay.win")))
    }

    @Test
    fun aSingleWithoutServerAudioStillHasAnOrderedTrack() {
        val json = """{"format":"autplay-music-share-v1","token":"$token","kind":"SINGLE",
            "name":"Song","artist":"Artist","tracks":[{"title":"Song","artist":"Artist","position":"1","disc":1}]}"""
        val share = decodeMusicShare(Json.parseToJsonElement(json).jsonObject, token)
        assertTrue(share.single)
        assertEquals("1", share.tracks.single().position)
        assertNull(share.tracks.single().recordingId)
    }

    @Test
    fun vaultDownloadDoesNotChooseBetweenAmbiguousVersions() {
        val track = MusicShareTrack("Song", "Artist", 19_000, 1, "1", null)
        val first = RemoteLibraryEntry("one", "ref-one", "VAULT", "VAULT", 1,
            recordingId = "studio", title = "Song", artist = "Artist", durationMs = 19_000)
        val duplicate = first.copy(userTrackRefId = "public-ref", catalogId = "origin")
        val alternate = first.copy(userTrackRefId = "alt-ref", recordingId = "alternate")
        assertEquals(first, matchSharedVaultTrack(listOf(duplicate, first), track, null))
        assertNull(matchSharedVaultTrack(listOf(first, alternate), track, null))
        assertEquals(alternate, matchSharedVaultTrack(listOf(first, alternate), track, "alternate"))
    }
}
