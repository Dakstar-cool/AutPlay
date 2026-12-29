package app.autplay.application.recommendation

/**
 * One immutable route per occurrence. Preloading a broader wave must not change
 * the chip, history or attribution of a song that is still playing.
 * Null is an ordinary/legacy queue row. The empty path means My Wave.
 */
internal class WavePath private constructor(private val levels: List<String>) {
    val encoded get() = levels.joinToString("|")
    val genre get() = levels.lastOrNull()
    val themes get() = levels.toSet()
    fun parent(): WavePath? = if (levels.isEmpty()) null else WavePath(levels.dropLast(1))

    companion object {
        fun start(mix: HomeWheelMix): WavePath {
            val route = mix.ancestors + mix.genre
            return if (mix.ancestors.isNotEmpty() && valid(route)) WavePath(route)
            else direct(mix.genre)
        }

        // Search results and queues restored from older clients have no navigation trail. Prefer a registered pair
        // within the triple, then its first axis in the vocabulary.
        fun direct(id: String): WavePath {
            val axes = MueWheel.branches[id]
            val parent = when {
                axes == null -> HomeWheelTags.family(id)
                axes.size == 3 -> MueWheel.branches.entries.firstOrNull {
                    it.value.size == 2 && axes.containsAll(it.value)
                }?.key ?: axes.first()
                else -> axes.first()
            }
            return WavePath(parent?.let { direct(it).levels }.orEmpty() + id)
        }

        private fun valid(route: List<String>) = route.size <= 3 &&
            route.all { PersonalWaveSession.isGenre(it) } &&
            route.zipWithNext().all { (parent, child) -> parent in MueWheel.parents(child) }

        fun decode(encoded: String): WavePath? {
            if (encoded.length > 512) return null
            val route = if (encoded.isEmpty()) emptyList() else encoded.split('|', limit = 4)
            return if (valid(route)) WavePath(route) else null
        }

        /** Only project the theme. Keep the original account, epoch, date and presentation. */
        fun contextFor(source: String?, encoded: String?): String? {
            if (encoded == null || source == null || !PersonalWaveSession.isPersonalQueue(source)) return source
            val fields = source.split('|', limit = 10)
            if (fields.size != 9 || fields[5] != "GENERAL") return source
            val path = decode(encoded) ?: return source
            return (fields.take(8) + listOfNotNull(path.genre)).joinToString("|")
        }
    }
}
