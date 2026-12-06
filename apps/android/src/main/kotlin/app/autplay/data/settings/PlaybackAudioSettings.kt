package app.autplay.data.settings

/** Device-local audio preferences. Unknown modes are retained and rendered as OFF. */
data class PlaybackAudioSettings(
    val replayGainMode: String = "OFF",
    val preampDb: Int = 0,
    val preventClipping: Boolean = true,
    val equalizerEnabled: Boolean = false,
    val equalizerBandsDb: List<Int> = BAND_FREQUENCIES_HZ.map { 0 },
) {
    init {
        require(preampDb in -12..12)
        require(equalizerBandsDb.size == BAND_FREQUENCIES_HZ.size && equalizerBandsDb.all { it in -12..12 })
    }

    companion object {
        val BAND_FREQUENCIES_HZ: List<Int> = listOf(63, 250, 1_000, 4_000, 16_000)
    }
}

internal enum class EqualizerPreset(val bandsDb: List<Int>) {
    Flat(listOf(0, 0, 0, 0, 0)),
    Bass(listOf(5, 3, 0, -1, 0)),
    Vocal(listOf(-3, -1, 2, 4, 1)),
    Warm(listOf(3, 2, 0, -1, -3)),
    Night(listOf(-4, -2, 0, 1, -3)),
}
