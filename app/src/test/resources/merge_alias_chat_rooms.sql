-- Shared SQLite migration executed inside BEGIN IMMEDIATE ... COMMIT by ConversationAliasMerger
-- on both Android (Kotlin) and iOS (Swift) for liblinphone 5.5.46 (db_module_version events = 65567).
--
-- Preconditions enforced by the host wrapper before running this script:
--   1. PRAGMA foreign_keys = ON
--   2. Schema version verified: db_module_version['events'] == 65567
--   3. Short-lived pre-merge backup created via VACUUM INTO before opening the transaction
--   4. TEMP TABLE _an_merge_plan populated with:
--        source_room_id INTEGER PRIMARY KEY,
--        target_room_id INTEGER NOT NULL,
--        target_peer_sip_address_id INTEGER NOT NULL,
--        old_peer_sip_address_id INTEGER NOT NULL,
--        rename_in_place INTEGER NOT NULL DEFAULT 0
--   5. _an_merge_plan only contains Basic + OneToOne rooms (never group/conference rooms)
--      grouped strictly within the same local account.

-- Case A: Rename a non-canonical 1-to-1 room in place when no canonical room exists yet.
UPDATE chat_room
SET peer_sip_address_id = (
    SELECT p.target_peer_sip_address_id
    FROM _an_merge_plan p
    WHERE p.source_room_id = chat_room.id AND p.rename_in_place = 1
)
WHERE id IN (SELECT source_room_id FROM _an_merge_plan WHERE rename_in_place = 1);

UPDATE one_to_one_chat_room
SET
    participant_a_sip_address_id = CASE
        WHEN participant_a_sip_address_id = (
            SELECT p.old_peer_sip_address_id FROM _an_merge_plan p
            WHERE p.source_room_id = one_to_one_chat_room.chat_room_id AND p.rename_in_place = 1
        ) THEN (
            SELECT p.target_peer_sip_address_id FROM _an_merge_plan p
            WHERE p.source_room_id = one_to_one_chat_room.chat_room_id AND p.rename_in_place = 1
        )
        ELSE participant_a_sip_address_id
    END,
    participant_b_sip_address_id = CASE
        WHEN participant_b_sip_address_id = (
            SELECT p.old_peer_sip_address_id FROM _an_merge_plan p
            WHERE p.source_room_id = one_to_one_chat_room.chat_room_id AND p.rename_in_place = 1
        ) THEN (
            SELECT p.target_peer_sip_address_id FROM _an_merge_plan p
            WHERE p.source_room_id = one_to_one_chat_room.chat_room_id AND p.rename_in_place = 1
        )
        ELSE participant_b_sip_address_id
    END
WHERE chat_room_id IN (SELECT source_room_id FROM _an_merge_plan WHERE rename_in_place = 1);

DELETE FROM chat_room_participant
WHERE EXISTS (
    SELECT 1 FROM _an_merge_plan p
    WHERE p.rename_in_place = 1
      AND p.source_room_id = chat_room_participant.chat_room_id
      AND p.old_peer_sip_address_id = chat_room_participant.participant_sip_address_id
      AND EXISTS (
          SELECT 1 FROM chat_room_participant existing
          WHERE existing.chat_room_id = p.source_room_id
            AND existing.participant_sip_address_id = p.target_peer_sip_address_id
      )
);

UPDATE chat_room_participant
SET participant_sip_address_id = (
    SELECT p.target_peer_sip_address_id FROM _an_merge_plan p
    WHERE p.source_room_id = chat_room_participant.chat_room_id
      AND p.old_peer_sip_address_id = chat_room_participant.participant_sip_address_id
      AND p.rename_in_place = 1
)
WHERE EXISTS (
    SELECT 1 FROM _an_merge_plan p
    WHERE p.source_room_id = chat_room_participant.chat_room_id
      AND p.old_peer_sip_address_id = chat_room_participant.participant_sip_address_id
      AND p.rename_in_place = 1
);

-- Case B: Merge non-canonical 1-to-1 rooms into their canonical target room.
-- Step B1: Deduplicate messages sharing a non-empty IMDN message ID (target wins, lowest event_id wins among sources).
DROP TABLE IF EXISTS temp._an_dedup_events;
CREATE TEMP TABLE _an_dedup_events (event_id INTEGER PRIMARY KEY);

INSERT OR IGNORE INTO _an_dedup_events (event_id)
SELECT ce_src.event_id
FROM _an_merge_plan p
JOIN conference_event ce_src ON ce_src.chat_room_id = p.source_room_id
JOIN conference_chat_message_event m_src ON m_src.event_id = ce_src.event_id
WHERE p.rename_in_place = 0
  AND m_src.imdn_message_id != ''
  AND (
      EXISTS (
          SELECT 1
          FROM conference_event ce_tgt
          JOIN conference_chat_message_event m_tgt ON m_tgt.event_id = ce_tgt.event_id
          WHERE ce_tgt.chat_room_id = p.target_room_id
            AND m_tgt.imdn_message_id = m_src.imdn_message_id
      )
      OR EXISTS (
          SELECT 1
          FROM _an_merge_plan p2
          JOIN conference_event ce_other ON ce_other.chat_room_id = p2.source_room_id
          JOIN conference_chat_message_event m_other ON m_other.event_id = ce_other.event_id
          WHERE p2.rename_in_place = 0
            AND p2.target_room_id = p.target_room_id
            AND m_other.imdn_message_id = m_src.imdn_message_id
            AND ce_other.event_id < ce_src.event_id
      )
  );

DELETE FROM event WHERE id IN (SELECT event_id FROM _an_dedup_events);

-- Step B2: Move all remaining events (messages, reactions, receipts, ephemeral events) in place
-- so event IDs, reply references, delivery receipts, and unread (marked_as_read=0) counts carry over.
UPDATE conference_event
SET chat_room_id = (
    SELECT p.target_room_id
    FROM _an_merge_plan p
    WHERE p.source_room_id = conference_event.chat_room_id AND p.rename_in_place = 0
)
WHERE chat_room_id IN (SELECT source_room_id FROM _an_merge_plan WHERE rename_in_place = 0);

-- Step B3: Repoint previous conference links if any exist.
UPDATE one_to_one_chat_room_previous_conference_id
SET chat_room_id = (
    SELECT p.target_room_id
    FROM _an_merge_plan p
    WHERE p.source_room_id = one_to_one_chat_room_previous_conference_id.chat_room_id
      AND p.rename_in_place = 0
)
WHERE chat_room_id IN (SELECT source_room_id FROM _an_merge_plan WHERE rename_in_place = 0);

-- Step B4: Carry over earliest creation_time, latest last_update_time, mute, and ephemeral settings.
UPDATE chat_room
SET
    creation_time = MIN(
        creation_time,
        COALESCE((
            SELECT MIN(src.creation_time)
            FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0
        ), creation_time)
    ),
    last_update_time = MAX(
        last_update_time,
        COALESCE((
            SELECT MAX(src.last_update_time)
            FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0
        ), last_update_time)
    ),
    muted = CASE
        WHEN muted != 0 OR EXISTS (
            SELECT 1 FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0 AND src.muted != 0
        ) THEN 1 ELSE 0
    END,
    ephemeral_enabled = CASE
        WHEN ephemeral_enabled != 0 OR EXISTS (
            SELECT 1 FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0 AND src.ephemeral_enabled != 0
        ) THEN 1 ELSE 0
    END,
    ephemeral_messages_lifetime = CASE
        WHEN ephemeral_enabled != 0 THEN ephemeral_messages_lifetime
        ELSE COALESCE((
            SELECT src.ephemeral_messages_lifetime
            FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0 AND src.ephemeral_enabled != 0
            ORDER BY src.last_update_time DESC
            LIMIT 1
        ), ephemeral_messages_lifetime)
    END,
    ephemeral_messages_not_read_lifetime = CASE
        WHEN ephemeral_enabled != 0 THEN ephemeral_messages_not_read_lifetime
        ELSE COALESCE((
            SELECT src.ephemeral_messages_not_read_lifetime
            FROM _an_merge_plan p
            JOIN chat_room src ON src.id = p.source_room_id
            WHERE p.target_room_id = chat_room.id AND p.rename_in_place = 0 AND src.ephemeral_enabled != 0
            ORDER BY src.last_update_time DESC
            LIMIT 1
        ), ephemeral_messages_not_read_lifetime)
    END
WHERE id IN (SELECT DISTINCT target_room_id FROM _an_merge_plan WHERE rename_in_place = 0);

-- Step B5: Delete emptied source chat_room rows (ON DELETE CASCADE removes one_to_one_chat_room & participants).
DELETE FROM chat_room
WHERE id IN (SELECT source_room_id FROM _an_merge_plan WHERE rename_in_place = 0);

-- Step B6: Recompute last_message_id on every merged/renamed target room by latest message time (tie-break highest event_id).
UPDATE chat_room
SET last_message_id = COALESCE((
    SELECT ce.event_id
    FROM conference_event ce
    JOIN event e ON e.id = ce.event_id
    JOIN conference_chat_message_event m ON m.event_id = ce.event_id
    WHERE ce.chat_room_id = chat_room.id
    ORDER BY COALESCE(m.time, e.creation_time) DESC, ce.event_id DESC
    LIMIT 1
), 0)
WHERE id IN (SELECT DISTINCT target_room_id FROM _an_merge_plan);
