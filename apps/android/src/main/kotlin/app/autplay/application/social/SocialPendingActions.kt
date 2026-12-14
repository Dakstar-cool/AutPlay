package app.autplay.application.social

import java.time.OffsetDateTime
import java.time.format.DateTimeParseException

/** Project volatile actions without modifying the last snapshot or inferring membership. */
internal data class SocialDisplay(val snapshot: SocialSnapshot, val nextExpiryMs: Long?)

internal fun SocialSnapshot.forDisplay(current: Boolean, nowMs: Long): SocialDisplay {
    var next: Long? = null
    fun validUntil(value: String?): Boolean {
        if (!current) return false
        // Older servers omit the deadline on outgoing requests.
        if (value == null) return true
        val deadline = try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (_: DateTimeParseException) {
            return false
        } catch (_: ArithmeticException) {
            return false
        }
        if (deadline <= nowMs) return false
        next = minOf(next ?: deadline, deadline)
        return true
    }

    fun invitations(items: List<RoomInvitationSummary>) = items.mapNotNull { item ->
        when {
            item.status != RoomInvitationStatus.PENDING -> item
            !current -> null
            validUntil(item.expiresAt) -> item
            else -> item.copy(status = RoomInvitationStatus.EXPIRED)
        }
    }

    val visible = copy(
        friends = friends.filter {
            when (it.status) {
                FriendshipStatus.PENDING_INBOUND, FriendshipStatus.PENDING_OUTBOUND -> validUntil(it.requestExpiresAt)
                FriendshipStatus.FRIEND, FriendshipStatus.BLOCKED -> true
            }
        },
        sentInvitations = invitations(sentInvitations),
        receivedInvitations = invitations(receivedInvitations),
    )
    return SocialDisplay(visible, next)
}
