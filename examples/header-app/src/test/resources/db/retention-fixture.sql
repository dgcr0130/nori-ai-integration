-- 이 예제의 독립 시험 DB에만 적용하는 통신·DLQ 정본입니다.
CREATE TABLE header_ai_policy (revision bigint NOT NULL);
INSERT INTO header_ai_policy VALUES (1);

CREATE TABLE header_ai_permission (
    subject text NOT NULL,
    permission text NOT NULL,
    PRIMARY KEY (subject, permission)
);

CREATE TABLE header_retention_span (
    tool_id text NOT NULL,
    resource_id text NOT NULL,
    retained_from timestamptz NOT NULL,
    retained_to timestamptz NOT NULL,
    PRIMARY KEY (tool_id, resource_id, retained_from),
    CHECK (retained_from < retained_to)
);

CREATE TABLE header_evidence (
    tool_id text NOT NULL,
    resource_id text NOT NULL,
    row_id text PRIMARY KEY,
    observed_at timestamptz NOT NULL,
    summary text NOT NULL
);

CREATE TABLE header_ai_approval (
    decision_id uuid PRIMARY KEY,
    system_id text NOT NULL,
    subject text NOT NULL,
    job_id text NOT NULL,
    purpose text NOT NULL,
    boundary_id uuid NOT NULL,
    attempt integer NOT NULL,
    revision text NOT NULL,
    expires_at timestamptz NOT NULL,
    policy_revision bigint NOT NULL,
    permission_digest text NOT NULL,
    input_digest text NOT NULL,
    scopes jsonb NOT NULL,
    UNIQUE (system_id, job_id, purpose, boundary_id, attempt)
);

CREATE TABLE header_ai_consumption (
    decision_id uuid PRIMARY KEY REFERENCES header_ai_approval(decision_id)
);

CREATE FUNCTION header_ai_advance() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    UPDATE header_ai_policy SET revision = revision + 1;
    RETURN NULL;
END
$$;

CREATE TRIGGER header_permissions_revision BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON header_ai_permission
    FOR EACH STATEMENT EXECUTE FUNCTION header_ai_advance();
CREATE TRIGGER header_retention_revision BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON header_retention_span
    FOR EACH STATEMENT EXECUTE FUNCTION header_ai_advance();
CREATE TRIGGER header_evidence_revision BEFORE INSERT OR UPDATE OR DELETE OR TRUNCATE ON header_evidence
    FOR EACH STATEMENT EXECUTE FUNCTION header_ai_advance();

INSERT INTO header_ai_permission VALUES ('reader_1', 'DEMO_READ'), ('reader_1', 'DEMO_INCIDENT_READ');
INSERT INTO header_retention_span VALUES
 ('demo.comm.events', 'LINE_1', '2026-12-01 09:00Z', '2026-12-01 10:00Z'),
 ('demo.dlq.entries', 'LINE_1', '2026-12-01 09:00Z', '2026-12-01 10:00Z');
INSERT INTO header_evidence VALUES
 ('demo.comm.events', 'LINE_1', 'comm:1', '2026-12-01 09:15Z', '통신 이벤트 A'),
 ('demo.comm.events', 'LINE_1', 'comm:2', '2026-12-01 09:30Z', '통신 이벤트 B'),
 ('demo.dlq.entries', 'LINE_1', 'dlq:1', '2026-12-01 09:45Z', '전달 실패 A');
