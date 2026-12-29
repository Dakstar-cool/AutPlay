"""Shared eligibility for implicit global taste. Explicit feedback bypasses this predicate."""

# Decide this *before* selecting the most recent signal. Old portable copies
# contain COMPLETE (+1000) and SKIP (-500) generated from playback, including
# auto-queued songs. Neither is an instruction to change the owner's rating.
EXPLICIT_TASTE = """(
    signal.interaction='EXCLUDE'
    OR (signal.interaction='LIKE' AND signal.weight>0)
    OR (signal.interaction='DISLIKE' AND signal.weight<0)
)"""

# Only a deliberate, substantial play can boost other recordings by the artist.
# Completed short titles need not run for 30 seconds.
ORGANIC_LISTEN = """(event_origin NOT IN ('RECOMMENDED','WAVE')
    AND (played_ms>=30000 OR coalesce(completion_ratio,0)>=0.9))"""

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
