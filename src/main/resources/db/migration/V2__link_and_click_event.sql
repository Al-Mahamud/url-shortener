-- Phase 1 schema: the core tables, still in their "naive" form.
--
-- Note what is NOT here yet, deliberately:
--   * no named sequence for code generation (Phase 1 generates random codes and retries
--     on collision — the thing Phase 2 replaces)
--   * no rollup table (Phase 4 adds link_daily_stat; until then the stats query has to
--     aggregate raw events, which is exactly the pain that motivates the rollup)

-- An explicit, named sequence rather than a GENERATED AS IDENTITY column. Identity columns
-- are backed by a sequence with a system-generated name (ISEQ$$_12345) that application code
-- cannot reference. We need to name it because Phase 2 derives the short code from this very
-- value, and because CACHE is a knob worth being able to turn.
--
-- CACHE 20 is Oracle's default and is left alone here so Phase 2 can measure what raising it
-- actually buys.
CREATE SEQUENCE link_id_seq START WITH 1 INCREMENT BY 1 CACHE 20 NOCYCLE;

CREATE TABLE link (
    id          NUMBER(19)     NOT NULL,
    code        VARCHAR2(16)   NOT NULL,
    long_url    VARCHAR2(2048) NOT NULL,
    created_at  TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
    expires_at  TIMESTAMP WITH TIME ZONE,
    active      NUMBER(1)      DEFAULT 1 NOT NULL,
    custom      NUMBER(1)      DEFAULT 0 NOT NULL,
    CONSTRAINT pk_link PRIMARY KEY (id),
    -- The whole collision story lives on this one constraint. In Phase 1 it is a net that
    -- catches random-generator collisions; from Phase 2 on it is a belt-and-braces assertion
    -- that should never fire, because codes become structurally unique.
    CONSTRAINT uq_link_code UNIQUE (code),
    CONSTRAINT ck_link_active CHECK (active IN (0, 1)),
    CONSTRAINT ck_link_custom CHECK (custom IN (0, 1))
);

-- Oracle creates a unique index automatically to back UQ_LINK_CODE, so there is no separate
-- CREATE INDEX here. That index is what the Phase 1 redirect hits on every single request —
-- and what Phase 3 stops touching altogether.

CREATE SEQUENCE click_event_seq START WITH 1 INCREMENT BY 1 CACHE 100 NOCYCLE;

CREATE TABLE click_event (
    id          NUMBER(19)     NOT NULL,
    link_id     NUMBER(19)     NOT NULL,
    code        VARCHAR2(16)   NOT NULL,
    occurred_at TIMESTAMP WITH TIME ZONE DEFAULT SYSTIMESTAMP NOT NULL,
    ip_hash     VARCHAR2(64),
    user_agent  VARCHAR2(512),
    referer     VARCHAR2(1024),
    CONSTRAINT pk_click_event PRIMARY KEY (id)
);

-- Column order is the lesson here: (link_id, occurred_at) serves "clicks for this link
-- between two dates" as a single index range scan. The reverse order, (occurred_at, link_id),
-- could not — it would have to scan every link's events in the window. Phase 5 shows the
-- EXPLAIN PLAN for both.
CREATE INDEX ix_click_event_link_time ON click_event (link_id, occurred_at);

-- No foreign key from click_event to link, on purpose. Phase 4 batch-inserts these from an
-- async worker at high volume; an FK would add a parent lookup per row on the write path,
-- and the events are still meaningful if their link is later hard-deleted.

UPDATE app_info SET value_text = 'phase-1-no-cache', updated_at = SYSTIMESTAMP
 WHERE key_name = 'schema_phase';
