package app.autplay.application.recommendation

import java.text.Normalizer
import java.util.Locale

/** Exact metadata tags are separate from permissive search aliases. */
internal object WaveActivities {
    private data class Activity(val id: String, val tags: List<String>, val queries: List<String> = emptyList())

    private val activities = requireNotNull(javaClass.getResourceAsStream("/autplay-wave-activities.tsv"))
        .bufferedReader(Charsets.UTF_8).useLines { rows ->
            rows.drop(1).map { line ->
                val fields = line.split('\t')
                val id = fields[0]
                Activity(id, listOf(id.replace('_', ' ')) + fields[2].split('|'),
                    fields.getOrNull(3)?.split('|').orEmpty())
            }.toList()
        }
    private val separators = Regex("""[\s_\p{Pd}]+""")
    private fun normalize(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(separators, " ").trim()
    private val tags = activities.flatMap { activity -> activity.tags.map { it to activity.id } }.toMap()
    fun fromTag(raw: String): String? = tags[normalize(raw)]

    fun vocabulary() = activities.associate { it.id to (it.tags + it.queries) }
    // A mix is a versioned listening context. It is never a metadata tag or an alias.
    private val contextIds = setOf("genre_other", "album_wave", "work_mode", "sleep_mode")
    fun isHistoryId(id: String): Boolean = fromTag(id) == id || NamedWaveMix.entries.any { it.key == id } ||
        WaveWheel.genre(id) == id || id in contextIds

    // Keep an exact, allowlisted chip locally. The wire protocol still uses its existing categories.
    fun localCategoryOf(context: String?): String? {
        val key = PersonalWaveSession.genreOf(context)
        return key?.takeIf { it in MueWheel.axes || it in MueWheel.branches } ?: categoryOf(context)
    }

    fun categoryOf(context: String?): String? {
        if (!PersonalWaveSession.isPersonalQueue(context)) return null
        val genre = PersonalWaveSession.genreOf(context)
        // Never send a custom label, album name or artist as a listening context.
        return when {
            genre != null && isHistoryId(genre) -> genre
            genre != null -> "genre_other"
            PersonalWaveSession.albumOf(context) != null -> "album_wave"
            else -> when (context?.split('|', limit = 7)?.getOrNull(5)) {
                "WORK" -> "work_mode"
                "SLEEP" -> "sleep_mode"
                else -> null
            }
        }
    }

    fun search(raw: String, mixes: Map<String, List<String>> = emptyMap()): List<String> {
        val query = normalize(raw)
        val named = mixes.filterValues { names -> names.any { query in normalize(it) } }.keys
        return (named.toList() + activities.filter { activity ->
            activity.tags.any { query in it } || activity.queries.any { query in it }
        }.sortedByDescending { query in it.tags }.map { it.id }).distinct()
    }
}
