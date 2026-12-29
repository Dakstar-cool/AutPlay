package app.autplay.application.voice

internal const val VOICE_SERIES_MS = 30_000L

internal fun matchesVoiceWake(text: String, scores: List<Double>): Boolean =
    text == "слушай плеер" && scores.size == 2 && scores.all { it in .90..1.0 }

/** Cancellation on the UI thread must win over late decoder results on the IO thread. */
internal class VoiceSeries {
    private enum class Phase { New, Waiting, Authorized, Command, Closed }
    private var phase = Phase.New
    private var startedAt = 0L

    @Synchronized
    fun remaining(now: Long): Long = when (phase) {
        Phase.New -> VOICE_SERIES_MS
        Phase.Closed -> 0L
        else -> (now - startedAt).let { if (it in 0L..<VOICE_SERIES_MS) VOICE_SERIES_MS - it else 0L }
    }

    @Synchronized
    fun startWaiting(now: Long): Boolean {
        if (phase == Phase.New) startedAt = now
        if (phase != Phase.New && phase != Phase.Command) return false
        phase = Phase.Waiting
        return open(now)
    }

    @Synchronized
    fun open(now: Long): Boolean {
        if (phase == Phase.New || phase == Phase.Closed) return false
        if (remaining(now) == 0L) close()
        return phase != Phase.Closed
    }

    @Synchronized
    fun acceptFinal(text: String, scores: List<Double>, now: Long): Boolean {
        if (!open(now) || phase != Phase.Waiting || !matchesVoiceWake(text, scores)) return false
        phase = Phase.Authorized
        return true
    }

    @Synchronized
    fun startCommand(now: Long): Boolean {
        if (!open(now) || phase != Phase.Authorized) return false
        phase = Phase.Command
        return true
    }

    @Synchronized
    fun close() { phase = Phase.Closed }
}

internal const val CAPTURE_LIMIT = 160000
private const val FRAME = 320
internal const val LEAD_IN = 20 * FRAME

private fun quietFrame(samples: ShortArray, start: Int): Boolean {
    var energy = 0L
    for (i in start until start + FRAME) energy += samples[i].toLong() * samples[i]
    return energy <= 80L * 80 * FRAME
}

/** Vosk can lose a leading negation if speech starts at sample zero. Never drop the real onset. */
internal fun prepareSpeech(samples: ShortArray, count: Int): Int {
    require(count in 0..CAPTURE_LIMIT && samples.size >= count + LEAD_IN)
    if (count == 0) return 0
    val size = compactSpeech(samples, count)
    var first = 0
    while (first < minOf(LEAD_IN, size) && quietFrame(samples, first)) first += FRAME
    val missing = LEAD_IN - first
    if (missing > 0) {
        samples.copyInto(samples, missing, 0, size)
        samples.fill(0, 0, missing)
    }
    return size + missing
}

/** Shorten very quiet gaps only after capture. Keep both edges and decode the entire utterance once. */
internal fun compactSpeech(samples: ShortArray, count: Int): Int {
    val frame = FRAME
    require(count in 0..samples.size && count % frame == 0)
    var written = 0
    var quietStart = 0
    fun flushQuiet(end: Int) {
        val length = end - quietStart
        if (length > 25 * frame) {
            samples.copyInto(samples, written, quietStart, quietStart + 12 * frame)
            written += 12 * frame
            quietStart = end - 13 * frame
        }
        samples.copyInto(samples, written, quietStart, end)
        written += end - quietStart
    }
    for (start in 0 until count step frame) {
        if (quietFrame(samples, start)) continue
        flushQuiet(start)
        samples.copyInto(samples, written, start, start + frame)
        written += frame
        quietStart = start + frame
    }
    flushQuiet(count)
    samples.fill(0, written, count)
    return written
}
