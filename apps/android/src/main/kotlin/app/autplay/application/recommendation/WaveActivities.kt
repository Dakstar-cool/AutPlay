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
    fun categoryOf(context: String?): String? = PersonalWaveSession.genreOf(context)?.takeIf { fromTag(it) == it }

    fun search(raw: String): List<String> {
        val query = normalize(raw)
        return activities.filter { activity ->
            activity.tags.any { query in it } || activity.queries.any { query in it }
        }.sortedByDescending { query in it.tags }.map { it.id }
    }
}
