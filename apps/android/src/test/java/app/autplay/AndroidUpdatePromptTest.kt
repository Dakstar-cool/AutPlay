package app.autplay

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AndroidUpdatePromptTest {
    @Test fun requiresAStableNewerVersionAndItsExactProductionInstaller() {
        val release = Json.parseToJsonElement("""
            {
              "tag_name": "v1.0.20",
              "draft": false,
              "prerelease": false,
              "assets": [{
                "name": "autplay-1.0.20-production.apk",
                "state": "uploaded",
                "size": 1000,
                "digest": "sha256:${"a".repeat(64)}",
                "browser_download_url": "https://github.com/Dakstar-cool/AutPlay/releases/download/v1.0.20/autplay-1.0.20-production.apk"
              }]
            }
        """.trimIndent()).jsonObject
        assertEquals("1.0.20", androidUpdateFromLatestRelease(release, "1.0.19")?.version)
        assertEquals("a".repeat(64), androidUpdateFromLatestRelease(release, "1.0.19")?.apkSha256)
        assertNull(androidUpdateFromLatestRelease(Json.parseToJsonElement(
            release.toString().replace("sha256:", "sha1:"),
        ).jsonObject, "1.0.19"))
        assertEquals("1.0.20", androidUpdateFromLatestRelease(release, "1.0.20-rc.1")?.version)
        assertNull(androidUpdateFromLatestRelease(release, "1.0.20"))
        assertNull(androidUpdateFromLatestRelease(release, "1.0.91"))
        assertNull(androidUpdateFromLatestRelease(release, "1.1.0"))
        assertNull(androidUpdateFromLatestRelease(Json.parseToJsonElement(
            release.toString().replace("github.com", "example.com"),
        ).jsonObject, "1.0.19"))
        assertNull(androidUpdateFromLatestRelease(Json.parseToJsonElement(
            release.toString().replace("\"prerelease\":false", "\"prerelease\":true"),
        ).jsonObject, "1.0.19"))
    }
}
