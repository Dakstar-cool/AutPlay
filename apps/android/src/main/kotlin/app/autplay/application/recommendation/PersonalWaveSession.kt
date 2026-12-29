package app.autplay.application.recommendation

import app.autplay.application.sync.ClientEventBinding
import app.autplay.domain.LocalId
import java.time.LocalDate
import java.time.LocalDateTime

/** Frozen when a wave starts. Queue restoration and transport retries use these same values. */
data class PersonalWaveSession(
    val id: LocalId,
    val mode: String,
    val date: LocalDate,
    val hour: Int,
    val genre: String? = null,
    val album: AlbumWave? = null,
    val unfamiliarOnly: Boolean = false,
) {
    init {
        require(mode in MODES && hour in 0..23 && (genre == null || isGenre(genre)))
        require(!unfamiliarOnly || isGeneral)
    }

    internal val isGeneral: Boolean get() = mode == "GENERAL" && genre == null && album == null

    // Keep the signed JVM hash when restoring an existing queue, including Int.MIN_VALUE.
    internal val seed: Int get() = id.value.hashCode()

    internal fun queueContext(binding: ClientEventBinding?): String = listOf(
        PREFIX, binding?.userId?.value.orEmpty(), binding?.deviceId?.value.orEmpty(),
        binding?.journalEpoch?.value.orEmpty(), id.value, mode, date.toString(), hour.toString(),
    ).let { fields ->
        if (unfamiliarOnly) fields + UNFAMILIAR
        else if (album != null) fields + listOf(genre.orEmpty(), album.encode())
        else if (genre != null) fields + genre
        else fields
    }.joinToString("|")

    companion object {
        private const val PREFIX = "PERSONAL_WAVE_V1"
        private const val FINISHED = "FINISHED_WAVE_V1"
        // Outside the genre vocabulary, so old readers cannot refill it as a normal wave.
        private const val UNFAMILIAR = "UNFAMILIAR"

        /** Keep the presentation for old entries, but make further continuation impossible. */
        internal fun finished(raw: String): String {
            require(isPersonalQueue(raw))
            return FINISHED + raw.removePrefix(PREFIX)
        }

        internal fun forListening(raw: String?, binding: ClientEventBinding?) =
            restore(if (raw?.startsWith("$FINISHED|") == true) PREFIX + raw.removePrefix(FINISHED) else raw, binding)

        internal fun isPersonalQueue(context: String?) = context?.startsWith("$PREFIX|") == true
        internal fun isUnfamiliar(raw: String?): Boolean =
            raw != null && isPersonalQueue(raw) && raw.split('|', limit = 9).getOrNull(8) == UNFAMILIAR
        private val GENRE = Regex("[a-z_]{1,24}")
        internal fun isGenre(value: String) = GENRE.matches(value) || HomeWheelTags.customLabel(value) != null ||
            value in MueWheel.branches
        private val MODES = setOf("GENERAL", "SLEEP", "WORK")

        fun start(
            context: String?,
            now: LocalDateTime = LocalDateTime.now(),
            genre: String? = null,
            album: AlbumWave? = null,
            unfamiliarOnly: Boolean = false,
        ) = PersonalWaveSession(LocalId.random(), context?.takeIf(MODES::contains) ?: "GENERAL",
            now.toLocalDate(), now.hour, genre, album, unfamiliarOnly)

        internal fun genreOf(raw: String?): String? =
            raw?.takeIf(::isPersonalQueue)?.split('|', limit = 10)?.getOrNull(8)?.takeIf(::isGenre)

        internal fun albumOf(raw: String?): AlbumWave? = raw?.takeIf { it.length <= 6_000 && isPersonalQueue(it) }
            ?.split('|', limit = 10)?.getOrNull(9)?.let(AlbumWave::decode)

        internal fun restore(raw: String?, binding: ClientEventBinding?): PersonalWaveSession? {
            if (raw == null || raw.length > 6_000 || !raw.startsWith("$PREFIX|")) return null
            val parts = raw.split('|')
            if (parts.size !in 8..10 || parts[1] != binding?.userId?.value.orEmpty() ||
                parts[2] != binding?.deviceId?.value.orEmpty() ||
                (parts[3].isNotEmpty() && parts[3] != binding?.journalEpoch?.value)) return null
            return try {
                val album = if (parts.size == 10) AlbumWave.decode(parts[9]) ?: return null else null
                val unfamiliar = parts.size == 9 && parts[8] == UNFAMILIAR
                val genre = parts.getOrNull(8)?.takeIf { it.isNotEmpty() && !unfamiliar }
                PersonalWaveSession(LocalId(parts[4]), parts[5], LocalDate.parse(parts[6]), parts[7].toInt(),
                    genre, album, unfamiliar)
            } catch (_: java.time.DateTimeException) {
                null
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}
