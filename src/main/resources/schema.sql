CREATE TABLE IF NOT EXISTS member_records (
    tenant_id VARCHAR(80) NOT NULL,
    member_id VARCHAR(128) NOT NULL,
    event_time TIMESTAMP WITH TIME ZONE NOT NULL,
    snapshot_date DATE NOT NULL,
    payload TEXT NOT NULL,
    care_manager VARCHAR(200),
    enrollment_status VARCHAR(32),
    risk_score DOUBLE PRECISION,
    open_gaps_count INTEGER,
    last_contact_at TIMESTAMP WITH TIME ZONE,
    consent_known BOOLEAN NOT NULL,
    do_not_contact BOOLEAN,
    phone_allowed BOOLEAN,
    sms_allowed BOOLEAN,
    data_quality_status VARCHAR(256) NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, member_id)
);

ALTER TABLE member_records ADD COLUMN IF NOT EXISTS source_version VARCHAR(32) NOT NULL DEFAULT 'v1';
ALTER TABLE member_records ADD COLUMN IF NOT EXISTS mail_allowed BOOLEAN;

CREATE INDEX IF NOT EXISTS ix_member_care_manager ON member_records(tenant_id, care_manager);
CREATE INDEX IF NOT EXISTS ix_member_priority ON member_records(tenant_id, care_manager, risk_score DESC, open_gaps_count DESC);

CREATE TABLE IF NOT EXISTS claim_records (
    tenant_id VARCHAR(80) NOT NULL,
    claim_key VARCHAR(64) NOT NULL,
    member_id VARCHAR(128) NOT NULL,
    event_time TIMESTAMP WITH TIME ZONE NOT NULL,
    service_date DATE,
    received_date DATE,
    payload TEXT NOT NULL,
    PRIMARY KEY (tenant_id, claim_key)
);

CREATE INDEX IF NOT EXISTS ix_claim_member_received ON claim_records(tenant_id, member_id, received_date DESC);

CREATE TABLE IF NOT EXISTS ingestion_runs (
    run_id VARCHAR(36) PRIMARY KEY,
    tenant_id VARCHAR(80) NOT NULL,
    status VARCHAR(20) NOT NULL,
    started_at TIMESTAMP WITH TIME ZONE NOT NULL,
    finished_at TIMESTAMP WITH TIME ZONE,
    source_keys TEXT NOT NULL,
    rows_seen INTEGER NOT NULL DEFAULT 0,
    members_added INTEGER NOT NULL DEFAULT 0,
    members_updated INTEGER NOT NULL DEFAULT 0,
    members_unchanged INTEGER NOT NULL DEFAULT 0,
    claims_added INTEGER NOT NULL DEFAULT 0,
    claims_updated INTEGER NOT NULL DEFAULT 0,
    claims_duplicates INTEGER NOT NULL DEFAULT 0,
    rejected_rows INTEGER NOT NULL DEFAULT 0,
    conflict_ties INTEGER NOT NULL DEFAULT 0,
    failure_code VARCHAR(80)
);

CREATE INDEX IF NOT EXISTS ix_ingestion_tenant_started ON ingestion_runs(tenant_id, started_at DESC);

CREATE TABLE IF NOT EXISTS source_metadata (
    tenant_id VARCHAR(80) PRIMARY KEY,
    payload TEXT NOT NULL,
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
);

-- Restricted storage for pages that cannot yet be normalized. Apply a retention policy in production.
CREATE TABLE IF NOT EXISTS schema_quarantine (
    tenant_id VARCHAR(80) NOT NULL,
    page_key VARCHAR(64) NOT NULL,
    reason VARCHAR(40) NOT NULL,
    payload TEXT NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (tenant_id, page_key)
);
