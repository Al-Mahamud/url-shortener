-- Phase 0 baseline.
--
-- Deliberately almost empty. Its only job is to prove the migration pipeline works
-- end to end (Flyway connects, authenticates, runs DDL, records the version) before any
-- real schema depends on it. Phase 1 adds the link table on top.
--
-- Oracle has no "CREATE TABLE IF NOT EXISTS", so re-runnability comes from Flyway's
-- version tracking rather than from the SQL itself.

CREATE TABLE app_info (
    key_name    VARCHAR2(64)  NOT NULL,
    value_text  VARCHAR2(256) NOT NULL,
    updated_at  TIMESTAMP     DEFAULT SYSTIMESTAMP NOT NULL,
    CONSTRAINT pk_app_info PRIMARY KEY (key_name)
);

INSERT INTO app_info (key_name, value_text) VALUES ('schema_phase', 'phase-0-baseline');
