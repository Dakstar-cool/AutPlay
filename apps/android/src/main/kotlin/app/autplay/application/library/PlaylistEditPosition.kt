package app.autplay.application.library

import app.autplay.domain.library.PlaylistPositionKeys

private val fixedWidthPosition = Regex("[0-9A-Za-z]{16}")
private const val MAX_LOCAL_POSITION_LENGTH = 2_048

/** Generate a local key without changing the server keys of any adjacent entries. */
internal fun playlistEditPositionBetween(lower: String?, upper: String?): String? {
    if (upper != null && lower.orEmpty() >= upper) return null
    if ((lower == null || fixedWidthPosition.matches(lower)) && (upper == null || fixedWidthPosition.matches(upper))) {
        PlaylistPositionKeys.between(lower, upper)?.let { return it }
    }

    // Server ranks use legacy decimal prefixes and IDs. Local edits sync neighbor IDs,
    // so the local key only needs to sort between both boundaries under SQLite BINARY order.
    val prefix = StringBuilder()
    var boundedAbove = upper != null
    for (index in 0 until MAX_LOCAL_POSITION_LENGTH) {
        val left = lower?.getOrNull(index)
        val right = if (boundedAbove) upper?.getOrNull(index) ?: return null else null
        if (left != null && left == right) {
            prefix.append(left)
            continue
        }
        val min = maxOf('!'.code, (left?.code ?: ('!'.code - 1)) + 1)
        val max = minOf('~'.code, (right?.code ?: ('~'.code + 1)) - 1)
        if (min <= max) {
            val digit = ((min + max) / 2).toChar()
            prefix.append(digit)
            // Leave room on either side at the next depth when a boundary digit is used.
            if (digit == '!' || digit == '~') prefix.append('U')
            return prefix.toString().takeIf { it.length <= MAX_LOCAL_POSITION_LENGTH }
        }

        prefix.append(left ?: right ?: return null)
        if (left != null) boundedAbove = false
    }
    return null
}
