package app.autplay.voice

import app.autplay.application.voice.VOICE_SERIES_MS
import app.autplay.application.voice.VoiceSeries
import app.autplay.application.voice.matchesVoiceWake
import org.junit.Assert.*
import org.junit.Test

/** Event-only comparison. The longer window has no recorder, command path or Android setting. */
class VoiceWaitProbeTest {
    private data class Event(
        val at: Long,
        val text: String = "слушай плеер",
        val scores: List<Double> = listOf(.92, .99),
        val final: Boolean = true,
        val addressed: Boolean = false,
    )

    private data class Trial(val exposureMs: Long, val woke: Boolean, val falseWake: Boolean)

    private fun replay(limitMs: Long, events: List<Event>, stopMs: Long = limitMs): Trial {
        require(limitMs > 0 && stopMs >= 0)
        require(events.all { it.at >= 0 } && events.zipWithNext().all { (a, b) -> a.at <= b.at })
        val end = minOf(limitMs, stopMs)
        val series = if (limitMs == VOICE_SERIES_MS) VoiceSeries().apply { check(startWaiting(0)) } else null
        try {
            for (event in events) {
                if (event.at >= end) break
                if (!event.final) continue
                val accepted = series?.acceptFinal(event.text, event.scores, event.at)
                    ?: matchesVoiceWake(event.text, event.scores)
                if (accepted) return Trial(event.at, woke = true, falseWake = !event.addressed)
            }
            return Trial(end, woke = false, falseWake = false)
        } finally {
            series?.close()
        }
    }

    @Test fun musicOnlyIncludesAHardNegativeAfterTheProductionDeadline() {
        val vocals = listOf(
            Event(100, final = false),
            Event(5_000, text = "слушай плеер громче"),
            Event(11_000, scores = listOf(.99, .899)),
            Event(23_000, text = "не слушай плеер"),
            Event(30_000),
            Event(31_000),
        )
        assertEquals(Trial(30_000, false, false), replay(VOICE_SERIES_MS, vocals))
        // The classifier cannot distinguish an exact high-confidence lyric from a real address.
        assertEquals(Trial(30_000, true, true), replay(120_000, vocals))
        assertEquals(Trial(120_000, false, false), replay(120_000, vocals.take(4)))
    }

    @Test fun identicalDecisionBeforeTheDeadlineAndOnlyTheProbeCanHearALaterAddress() {
        for (limit in listOf(VOICE_SERIES_MS, 120_000L)) {
            val valid = Event(29_999, addressed = true)
            assertEquals(Trial(valid.at, true, false), replay(limit, listOf(valid)))
            assertEquals(Trial(899, false, false), replay(limit, listOf(Event(899), valid), stopMs = 899))
            assertEquals(Trial(limit, false, false), replay(limit, listOf(Event(limit))))
        }
        val later = listOf(Event(90_000, addressed = true))
        assertFalse(replay(VOICE_SERIES_MS, later).woke)
        assertEquals(Trial(90_000, true, false), replay(120_000, later))
    }
}
