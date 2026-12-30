package app.autplay

import java.io.IOException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class AndroidUpdatePromptTest {
    private val release = stableRelease("1.0.20")

    private fun stableRelease(version: String) = Json.parseToJsonElement("""
            {
              "tag_name": "v$version",
              "draft": false,
              "prerelease": false,
              "assets": [{
                "name": "autplay-$version-production.apk",
                "state": "uploaded",
                "size": 1000,
                "digest": "sha256:${"a".repeat(64)}",
                "browser_download_url": "https://github.com/Dakstar-cool/AutPlay/releases/download/v$version/autplay-$version-production.apk"
              }, {
                "name": "autplay-server-v$version.docker.tar.gz",
                "state": "uploaded"
              }]
            }
        """.trimIndent()).jsonObject

    @Test fun offersCurrentProductionApkToRecentInstallations() {
        val latest = stableRelease(BuildConfig.VERSION_NAME)
        for ((installed, code) in listOf("1.1.9" to 58, "1.1.10" to 59, "1.1.11" to 60)) {
            assertTrue(BuildConfig.VERSION_CODE > code)
            assertEquals(BuildConfig.VERSION_NAME, androidUpdateFromLatestRelease(latest, installed)?.version)
        }
        assertNull(androidUpdateFromLatestRelease(latest, BuildConfig.VERSION_NAME))
    }

    @Test fun requiresAStableNewerVersionAndItsExactProductionInstaller() {
        assertEquals("1.0.20", androidUpdateFromLatestRelease(release, "1.0.19")?.version)
        assertEquals("a".repeat(64), androidUpdateFromLatestRelease(release, "1.0.19")?.apkSha256)
        assertThrows(IllegalArgumentException::class.java) {
            androidUpdateFromLatestRelease(Json.parseToJsonElement(
                release.toString().replace("sha256:", "sha1:"),
            ).jsonObject, "1.0.19")
        }
        assertEquals("1.0.20", androidUpdateFromLatestRelease(release, "1.0.20-rc.1")?.version)
        assertNull(androidUpdateFromLatestRelease(release, "1.0.20"))
        assertNull(androidUpdateFromLatestRelease(release, "1.0.91"))
        assertNull(androidUpdateFromLatestRelease(release, "1.1.0"))
        assertThrows(IllegalArgumentException::class.java) {
            androidUpdateFromLatestRelease(Json.parseToJsonElement(
                release.toString().replace("github.com", "example.com"),
            ).jsonObject, "1.0.19")
        }
        assertThrows(IllegalArgumentException::class.java) {
            androidUpdateFromLatestRelease(Json.parseToJsonElement(
                release.toString().replace("\"prerelease\":false", "\"prerelease\":true"),
            ).jsonObject, "1.0.19")
        }
    }

    @Test fun prefersThreeCuratedHighlightsAndShowsLinksAsPlainText() {
        val notes = """
            ## Что нового
            - Исправили **фиты**.
            - Обновили [экран альбома](https://example.com/album).
            - Добавили перемешивание.
            - Четвёртый пункт.
            ## Android
            - Полное описание.
        """.trimIndent()

        assertEquals(
            listOf("Исправили фиты.", "Обновили экран альбома.", "Добавили перемешивание."),
            highlights(notes),
        )
    }

    @Test fun usesOnlyAndroidBulletsFromOlderReleaseNotesAndShortensLongText() {
        val notes = """
            # AutPlay
            ## Android
            1. ${"Улучшили экран альбома. ".repeat(12)}
            ## Sona
            - Технические изменения.
        """.trimIndent()
        val point = highlights(notes).single()
        assertEquals(true, point.length <= 110 && point.endsWith("…"))
        assertEquals(emptyList<String>(), highlights("## Sona\n- Только сервер."))
        assertEquals(emptyList<String>(), androidUpdateFromLatestRelease(release, "1.0.19")?.highlights)
    }

    private fun highlights(notes: String): List<String> =
        requireNotNull(androidUpdateFromLatestRelease(JsonObject(release + ("body" to JsonPrimitive(notes))), "1.0.19"))
            .highlights

    @Test fun automaticCheckCanOfferAReleasePublishedOnTheSameDay() = runBlocking {
        var elapsed = 0L
        val checks = AndroidUpdateChecks { elapsed }
        val release = AndroidRelease("1.0.21", "https://github.com/installer.apk", 1000, "a".repeat(64))

        assertNull(checks.check(force = false) { null }.getOrThrow())
        elapsed = ANDROID_UPDATE_CHECK_INTERVAL_MS - 1
        assertNull(checks.check(force = false) { error("Recent check should be reused") }.getOrThrow())
        elapsed++
        assertEquals(release, checks.check(force = false) { release }.getOrThrow())
    }

    @Test fun manualCheckRetriesImmediatelyAfterFailure() = runBlocking {
        val checks = AndroidUpdateChecks { 0L }
        val offline = IOException("offline")
        val release = AndroidRelease("1.0.21", "https://github.com/installer.apk", 1000, "a".repeat(64))

        assertEquals(offline, checks.check(force = false) { throw offline }.exceptionOrNull())
        assertEquals(release, checks.check(force = true) { release }.getOrThrow())
        assertEquals(release, checks.check(force = false) { error("Manual result should be reused") }.getOrThrow())
    }
}
