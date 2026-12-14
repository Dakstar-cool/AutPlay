package app.autplay.application.recommendation

import app.autplay.data.local.AutPlayDatabase
import app.autplay.data.local.dao.ActivityListen
import kotlin.math.pow

/** Each history row belongs to the activity selected at playback, even after retagging. */
internal object ActivityListening {
    const val WINDOW_MS = 30L * 24 * 60 * 60_000
    private const val HALF_LIFE_MS = 7.0 * 24 * 60 * 60_000

    fun penalty(row: ActivityListen): Double {
        if (row.reason != "MANUAL_NEXT") return 0.0
        val ratio = row.durationMs?.takeIf { it > 0 }?.let { row.playedMs.toDouble() / it }
        return when {
            ratio != null && ratio >= .70 -> 0.0
            row.playedMs < 10_000 -> 1.0
            ratio == null -> 0.0
            ratio < .30 -> .6
            else -> .25
        }
    }

    private fun recency(row: ActivityListen, now: Long) =
        if (row.startedAtMs in (now - WINDOW_MS)..now) .5.pow((now - row.startedAtMs) / HALF_LIFE_MS) else 0.0

    fun penalties(rows: List<ActivityListen>, activity: String, now: Long): Map<String, Double> {
        val result = mutableMapOf<String, Double>()
        for (row in rows.distinctBy { it.eventId }) {
            if (row.activity != activity) continue
            val change = penalty(row) * recency(row, now)
            if (change > 0) result[row.refId] = (result.getOrDefault(row.refId, 0.0) + change).coerceAtMost(3.0)
        }
        return result
    }

    fun rank(candidates: List<String>, penalties: Map<String, Double>): List<String> {
        if (penalties.isEmpty()) return candidates
        // Retain every candidate and native ordering for equal scores. One early skip
        // moves a track back by up to a quarter of the pool before artist balancing.
        return candidates.withIndex().sortedBy { (index, id) ->
            index + penalties.getOrDefault(id, 0.0) * maxOf(1.1, candidates.size / 4.0)
        }.map { it.value }
    }

    fun preferences(rows: List<ActivityListen>, now: Long): Map<String, Double> {
        val scores = mutableMapOf<String, Double>()
        val visits = mutableSetOf<Pair<String, String>>()
        for (row in rows.distinctBy { it.eventId }) {
            if (row.playedMs <= 0 || row.reason == "ERROR" || penalty(row) > 0) continue
            val weight = recency(row, now)
            if (weight == 0.0) continue
            val visit = if (visits.add(row.activity to row.sessionId)) 1.0 else 0.0
            val listened = row.playedMs.coerceAtMost(300_000) / 180_000.0
            scores[row.activity] = scores.getOrDefault(row.activity, 0.0) + (visit + listened) * weight
        }
        return scores
    }
}

internal suspend fun AutPlayDatabase.rankActivityTracks(
    profile: String, activity: String?, candidates: List<String>, now: Long,
): List<String> {
    if (activity == null || WaveActivities.fromTag(activity) != activity || candidates.size < 2) return candidates
    val rows = historyDao().activityListens(profile, now - ActivityListening.WINDOW_MS, now, activity)
    return ActivityListening.rank(candidates, ActivityListening.penalties(rows, activity, now))
}
