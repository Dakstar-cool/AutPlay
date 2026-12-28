"""Shared eligibility for implicit global taste. Explicit feedback bypasses this predicate."""

# e is the outer library.listening_event. Either sync path can arrive first.
# The portable alias lookup uses portable_record_listening_aliases, including adopted IDs.
GENERAL_LISTEN = """
    NOT EXISTS (
        SELECT 1 FROM sync.sync_event event
        WHERE event.user_id=e.user_id AND event.event_id=e.listening_event_id
          AND event.event_type='LISTENING_EVENT_RECORDED'
          AND event.payload->'wave_activity'->>'id' IS NOT NULL
    )
    AND NOT EXISTS (
        SELECT 1 FROM account.portable_record copy
        WHERE copy.user_id=e.user_id AND copy.kind='LISTENING'
          AND copy.document->'wave_activity'->>'id' IS NOT NULL
          AND (copy.document->'event_ids') ? CAST(e.listening_event_id AS text)
    )
"""
