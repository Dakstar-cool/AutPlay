package app.autplay.data.local

import java.io.File
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RoomSchemaExportTest {
    @Test
    fun exportedSchemasMatchExactApprovedManifests() {
        APPROVED_SCHEMA_SHA256.forEach { (version, approvedHash) ->
            val schema = File("schemas/app.autplay.data.local.AutPlayDatabase/$version.json")
            assertTrue("Room schema export is missing: ${schema.absolutePath}", schema.isFile)
            val text = schema.readText()
            val tableNames = Regex("\\\"tableName\\\": \\\"([^\\\"]+)\\\"")
                .findAll(text)
                .map { match -> match.groupValues[1] }
                .toSet()

            val expectedTables = when (version) {
                8 -> APPROVED_TABLES + P09_TABLES + P10_TABLES
                9 -> APPROVED_TABLES + P09_TABLES + P10_TABLES + P11_TABLES
                15, 16 -> V15_TABLES
                24 -> V24_TABLES
                in 25..28 -> V24_TABLES + "recommendation_listen"
                29, 30 -> V24_TABLES + setOf("recommendation_listen", "wave_suitability")
                31 -> V24_TABLES + setOf("recommendation_listen", "wave_suitability", "wave_question")
                32 -> V24_TABLES + setOf("recommendation_listen", "wave_suitability", "wave_question", "wave_answer_queue")
                33 -> V24_TABLES + setOf("recommendation_listen", "wave_suitability", "wave_question",
                    "wave_answer_queue", "wave_question_display")
                else -> APPROVED_TABLES
            }
            assertEquals(expectedTables, tableNames)
            assertEquals(approvedHash, text.normalizedSha256())
            assertTrue(text.contains("USING FTS5"))
            assertTrue(text.contains("content=`track_search_content`"))
            assertFalse(text.contains("compatibility_probe"))
        }
        val v2 = File("schemas/app.autplay.data.local.AutPlayDatabase/2.json").readText()
        assertTrue(v2.contains("active_listening_event_id"))
        assertTrue(v2.contains("recommendation_attribution_json"))
        assertTrue(v2.contains("server_profile_id"))
        val v9 = File("schemas/app.autplay.data.local.AutPlayDatabase/9.json").readText()
        assertTrue(v9.contains("owner_user_id"))
        assertTrue(v9.contains("recommendation_presentation"))
        assertTrue(v9.contains("impression_event_id"))
        val v15 = File("schemas/app.autplay.data.local.AutPlayDatabase/15.json").readText()
        assertTrue(v15.contains("session_excluded_from_taste"))
        assertTrue(v15.contains("active_listen_excluded_from_taste"))
    }

    private companion object {
        val APPROVED_SCHEMA_SHA256 = mapOf(
            1 to "f063c8ec14ecf8c1fbd7d926f5e9322021e1187c2bf6c486c6b9a6aed88924d2",
            2 to "c69acd49acceadf9c1c92874ab2eca9069c6958f1bd4c313136ed8a5e80d3acf",
            8 to "7639eb1f005957e057a76812ec4a1a7a2699ed5c451443b4883dda309d73f82c",
            9 to "f7764762cdc29efe25c285e53b0cce6c513dfba0e4a491dfc9ffd2bdcb915d62",
            15 to "23659cec8bc0df1acc7ce8bc6b561de22694f63d71f4b65602e31ac99efcfadd",
            16 to "e97b8b27b944f77dcd25ce76080ec13d3cfe593f4a2c235205c5b447fb56578d",
            24 to "85aad2a863b1458bed61462594ae7713b082b6489450da092f4f10a44b0cf170",
            25 to "7396037340a7a569c81b40bfcb6548e6c2604601b4768db998bbd791dcf3c2e7",
            26 to "e063dea201356669a3ff98d0196bd7b9cf62268baa868b36000d6b134b04f19e",
            27 to "5bb76de23a9c0f041289c3c4f467fa9aebe4157e77d5404d6dc29d102b937cbc",
            28 to "96aaf786a14f24ba54aa1922016609899e06074d15db59f4624b1b45b8c64400",
            29 to "b5a49af2ff3342dcd7ee5c6f6c4cb09a724ce9a80bb8db8cfda75a5415602c58",
            30 to "ef83f063ab43359836ddd66a04aa649eb5ce027ba12a030c583678d20a2523d5",
            31 to "9579fd207cbdaf0757d763f148f17afd6a608f1bb26b56dd38decaac49130f9d",
            32 to "dce7ef7d4679e4cf9ca140c86eb2eff8a644f84dad1b54ffeaf6ccedace6aa3d",
            33 to "b6e9eb042ba2825642775f4834a00057160c7a2ac55bf16dcd267c45a235f769",
        )

        val APPROVED_TABLES = setOf(
            "recording_projection",
            "release_projection",
            "release_track_projection",
            "user_track_ref",
            "user_track_external_ref",
            "library_entry",
            "user_track_preference",
            "playlist",
            "playlist_entry",
            "local_audio_state",
            "download_intent",
            "queue_snapshot",
            "queue_entry",
            "listening_event",
            "journal_lineage",
            "offline_journal_event",
            "local_mutation_outbox",
            "sync_cursor",
            "tombstone",
            "sync_conflict",
            "recommendation_pack",
            "track_search_content",
            "track_search_fts",
            "applied_server_event",
            "deferred_server_event",
            "aggregate_redirect",
        )

        val P09_TABLES = setOf(
            "sync_runtime_status",
            "sync_bootstrap_state",
            "recommendation_interaction_fact",
        )

        val P10_TABLES = setOf(
            "local_import_job",
            "local_import_entry",
            "match_decision",
            "match_candidate",
        )

        val P11_TABLES = setOf("recommendation_presentation")

        val P12_TO_P15_TABLES = setOf(
            "artist_projection",
            "artist_credit_projection",
            "artist_credit_name_projection",
            "catalog_artist_credit_link",
            "catalog_artist_credit_link_owner",
            "recommendation_temporal_delta",
            "wave_room",
            "wave_preflight",
            "wave_queue_projection",
            "remote_import_job_projection",
            "vault_upload_intent",
            "recommendation_response_snapshot",
            "guest_room_projection",
            "guest_wave_preflight",
            "guest_wave_queue_projection",
        )

        val V15_TABLES = APPROVED_TABLES + P09_TABLES + P10_TABLES + P11_TABLES + P12_TO_P15_TABLES
        val V24_TABLES = V15_TABLES + setOf(
            "portable_account_scope",
            "portable_account_record",
            "portable_listening_alias",
            "portable_account_cursor",
            "portable_account_statistics",
            "track_metadata_projection",
            "metadata_artwork_cache",
            "collection_preference_event",
            "catalog_edition_track",
            "catalog_page",
            "listening_track_totals",
            "portable_listening_pending",
        )
    }

    private fun String.normalizedSha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(replace("\r\n", "\n").toByteArray(StandardCharsets.UTF_8))
        .joinToString(separator = "") { byte -> "%02x".format(byte.toInt() and 0xff) }
}
