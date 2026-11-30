package clockharbor.journal

internal const val JOURNAL_ID = 1128811082
internal const val EFFECTS_ID = 1128811077

internal val journalSchema = listOf(
    """
    CREATE TABLE meta (
        singleton INTEGER PRIMARY KEY CHECK(singleton=1),
        covered_until INTEGER NOT NULL,
        clock_floor INTEGER NOT NULL,
        publication INTEGER NOT NULL CHECK(publication>=0),
        drain_epoch INTEGER NOT NULL CHECK(drain_epoch>=0),
        drain_closed INTEGER NOT NULL CHECK(drain_closed IN (0,1))
    ) STRICT
    """,
    """
    CREATE TABLE zones (
        zone_id TEXT NOT NULL,
        version TEXT NOT NULL,
        digest TEXT NOT NULL,
        payload TEXT NOT NULL,
        PRIMARY KEY(zone_id,version),
        UNIQUE(zone_id,version,digest)
    ) STRICT
    """,
    """
    CREATE TABLE revisions (
        schedule TEXT NOT NULL,
        number INTEGER NOT NULL CHECK(number>0),
        effective INTEGER NOT NULL,
        publication INTEGER NOT NULL UNIQUE CHECK(publication>0),
        zone_id TEXT NOT NULL,
        zone_version TEXT NOT NULL,
        zone_digest TEXT NOT NULL,
        action_digest TEXT NOT NULL,
        payload TEXT NOT NULL,
        PRIMARY KEY(schedule,number),
        UNIQUE(schedule,effective),
        FOREIGN KEY(zone_id,zone_version,zone_digest) REFERENCES zones(zone_id,version,digest)
    ) STRICT
    """,
    "CREATE INDEX revision_activation ON revisions(schedule,effective,publication)",
    """
    CREATE TABLE windows (
        id INTEGER PRIMARY KEY,
        from_utc INTEGER NOT NULL,
        until_utc INTEGER NOT NULL CHECK(until_utc>from_utc),
        as_of INTEGER NOT NULL,
        cutoff INTEGER NOT NULL CHECK(cutoff>=0),
        cursor_anchor INTEGER,
        cursor_key TEXT,
        rows_count INTEGER NOT NULL CHECK(rows_count>=0),
        complete INTEGER NOT NULL CHECK(complete IN (0,1)),
        CHECK((cursor_anchor IS NULL)=(cursor_key IS NULL))
    ) STRICT
    """,
    "CREATE UNIQUE INDEX one_window_active ON windows(complete) WHERE complete=0",
    """
    CREATE TABLE occurrences (
        occurrence_key TEXT PRIMARY KEY,
        schedule TEXT NOT NULL,
        revision INTEGER NOT NULL,
        nominal TEXT NOT NULL,
        fold INTEGER NOT NULL CHECK(fold IN (0,1)),
        anchor INTEGER NOT NULL,
        due INTEGER,
        offset_minutes INTEGER,
        decision TEXT NOT NULL,
        window_id INTEGER NOT NULL REFERENCES windows(id),
        as_of INTEGER NOT NULL,
        action_digest TEXT NOT NULL,
        state TEXT NOT NULL CHECK(state IN ('READY','CLAIMED','FIRED','FAILED','SKIPPED_GAP','SKIPPED_LATE')),
        attempts INTEGER NOT NULL DEFAULT 0 CHECK(attempts>=0 AND attempts<=16),
        retry_at INTEGER,
        failure TEXT,
        UNIQUE(schedule,revision,nominal,fold),
        FOREIGN KEY(schedule,revision) REFERENCES revisions(schedule,number),
        CHECK((due IS NULL)=(state='SKIPPED_GAP'))
    ) STRICT
    """,
    """
    CREATE INDEX ready_due ON occurrences(due,schedule,revision,nominal,fold,retry_at)
    WHERE state='READY'
    """,
    "CREATE INDEX occurrence_order ON occurrences(anchor,schedule,revision,nominal,fold)",
    "CREATE INDEX occurrence_window ON occurrences(window_id,anchor,schedule,revision,nominal,fold)",
    """
    CREATE TABLE attempts (
        occurrence_key TEXT NOT NULL REFERENCES occurrences(occurrence_key),
        attempt INTEGER NOT NULL CHECK(attempt>0),
        worker TEXT NOT NULL,
        token TEXT NOT NULL UNIQUE,
        acquired INTEGER NOT NULL,
        lease_until INTEGER NOT NULL CHECK(lease_until>acquired),
        epoch INTEGER NOT NULL CHECK(epoch>=0),
        closed TEXT,
        PRIMARY KEY(occurrence_key,attempt)
    ) STRICT
    """,
    "CREATE INDEX active_expiry ON attempts(lease_until,occurrence_key) WHERE closed IS NULL",
    "CREATE UNIQUE INDEX one_active_attempt ON attempts(occurrence_key) WHERE closed IS NULL",
    """
    CREATE TABLE receipts (
        observed INTEGER PRIMARY KEY,
        occurrence_key TEXT NOT NULL UNIQUE REFERENCES occurrences(occurrence_key),
        receipt_id TEXT NOT NULL UNIQUE,
        action_digest TEXT NOT NULL,
        fired_at INTEGER NOT NULL,
        recorded_at INTEGER NOT NULL,
        subject TEXT NOT NULL,
        result_text TEXT NOT NULL
    ) STRICT
    """,
    "CREATE INDEX receipts_actual_time ON receipts(fired_at,observed)",
    """
    CREATE TABLE drain_requests (
        request_id TEXT PRIMARY KEY,
        epoch INTEGER NOT NULL,
        requested_at INTEGER NOT NULL
    ) STRICT
    """,
    """
    CREATE TABLE plan_drains (
        schedule TEXT PRIMARY KEY,
        epoch INTEGER NOT NULL CHECK(epoch>=0),
        closed INTEGER NOT NULL CHECK(closed IN (0,1))
    ) STRICT
    """,
    """
    CREATE TABLE plan_drain_requests (
        schedule TEXT NOT NULL,
        request_id TEXT NOT NULL,
        epoch INTEGER NOT NULL,
        requested_at INTEGER NOT NULL,
        PRIMARY KEY(schedule,request_id)
    ) STRICT
    """,
    """
    CREATE TABLE clock_mode (
        singleton INTEGER PRIMARY KEY CHECK(singleton=1),
        manual INTEGER NOT NULL CHECK(manual IN(0,1))
    ) STRICT
    """,
    """
    CREATE TABLE events (
        sequence INTEGER PRIMARY KEY,
        logical_at INTEGER NOT NULL,
        kind TEXT NOT NULL,
        schedule TEXT,
        occurrence_key TEXT REFERENCES occurrences(occurrence_key),
        details TEXT NOT NULL
    ) STRICT
    """,
    "CREATE INDEX events_scope ON events(schedule,sequence)",
)

internal val effectsSchema = listOf(
    """
    CREATE TABLE effects (
        occurrence_key TEXT PRIMARY KEY,
        receipt_id TEXT NOT NULL UNIQUE,
        action_digest TEXT NOT NULL,
        fired_at INTEGER NOT NULL,
        subject TEXT NOT NULL,
        effect_text TEXT NOT NULL
    ) STRICT
    """,
)
