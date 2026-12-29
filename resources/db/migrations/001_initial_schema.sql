-- Initial relational PostgreSQL schema for Dispute Resolution Workbench
-- Covers all 12 domain collections, tenant registry, hub replay protection,
-- and append-only immutable audit, timeline, and as-of dispute history tables.

CREATE OR REPLACE FUNCTION drw_forbid_mutation()
RETURNS TRIGGER AS $$
BEGIN
  RAISE EXCEPTION 'Table % is append-only; % operations are forbidden', TG_TABLE_NAME, TG_OP
    USING ERRCODE = '55000';
END;
$$ LANGUAGE plpgsql;

CREATE TABLE IF NOT EXISTS tenants (
  id UUID PRIMARY KEY,
  name TEXT NOT NULL,
  slug TEXT NOT NULL UNIQUE,
  api_key_hash TEXT NOT NULL,
  api_key_prefix TEXT NOT NULL,
  legal_name TEXT,
  full_legal_name TEXT,
  display_name TEXT,
  address TEXT,
  registration TEXT,
  contact TEXT,
  wordmark_url TEXT,
  brand_primary_hex TEXT,
  locale TEXT,
  timezone TEXT,
  is_active BOOLEAN NOT NULL DEFAULT TRUE,
  created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_tenants_api_key_prefix ON tenants (api_key_prefix);

CREATE TABLE IF NOT EXISTS counterparties (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  canonical_name TEXT NOT NULL,
  normalized_name TEXT NOT NULL,
  kind TEXT NOT NULL,
  tax_id TEXT,
  country_code TEXT,
  external_refs JSONB,
  created_at TIMESTAMPTZ NOT NULL,
  UNIQUE (tenant_id, normalized_name)
);

CREATE INDEX IF NOT EXISTS idx_counterparties_tenant_id ON counterparties (tenant_id);

CREATE TABLE IF NOT EXISTS disputes (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  reference TEXT NOT NULL,
  counterparty_id UUID,
  title TEXT NOT NULL,
  description TEXT NOT NULL,
  status TEXT NOT NULL,
  category TEXT NOT NULL,
  severity TEXT NOT NULL,
  monetary_impact_cents BIGINT NOT NULL DEFAULT 0,
  currency TEXT NOT NULL,
  sla_due_at TIMESTAMPTZ,
  assigned_user_id UUID,
  assigned_at TIMESTAMPTZ,
  workflow_execution_id TEXT,
  created_at TIMESTAMPTZ NOT NULL,
  created_by TEXT NOT NULL,
  created_by_user_id UUID,
  resolution_summary TEXT,
  resolved_at TIMESTAMPTZ,
  UNIQUE (tenant_id, reference)
);

CREATE INDEX IF NOT EXISTS idx_disputes_tenant_status ON disputes (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_disputes_tenant_counterparty ON disputes (tenant_id, counterparty_id);
CREATE INDEX IF NOT EXISTS idx_disputes_sla_due_at ON disputes (sla_due_at) WHERE sla_due_at IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_disputes_resolving ON disputes (status) WHERE status = 'resolving';

CREATE TABLE IF NOT EXISTS dispute_history (
  version_id BIGSERIAL PRIMARY KEY,
  dispute_id UUID NOT NULL,
  tenant_id UUID NOT NULL,
  recorded_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  snapshot JSONB NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_dispute_history_lookup
  ON dispute_history (tenant_id, dispute_id, recorded_at DESC, version_id DESC);

DROP TRIGGER IF EXISTS trg_dispute_history_immutable ON dispute_history;
CREATE TRIGGER trg_dispute_history_immutable
  BEFORE UPDATE OR DELETE ON dispute_history
  FOR EACH ROW EXECUTE FUNCTION drw_forbid_mutation();

CREATE TABLE IF NOT EXISTS exceptions (
  id UUID PRIMARY KEY,
  dispute_id UUID,
  tenant_id UUID NOT NULL,
  source_system TEXT NOT NULL,
  source_ref TEXT NOT NULL,
  source_url TEXT,
  kind TEXT NOT NULL,
  entity_id TEXT,
  counterparty_id UUID,
  category TEXT,
  raw_payload TEXT,
  monetary_impact_cents BIGINT NOT NULL DEFAULT 0,
  currency TEXT NOT NULL,
  observed_at TIMESTAMPTZ NOT NULL,
  ingested_at TIMESTAMPTZ NOT NULL,
  UNIQUE (tenant_id, source_system, source_ref)
);

CREATE INDEX IF NOT EXISTS idx_exceptions_tenant_dispute ON exceptions (tenant_id, dispute_id);
CREATE INDEX IF NOT EXISTS idx_exceptions_tenant_source ON exceptions (tenant_id, source_system);

CREATE TABLE IF NOT EXISTS correlations (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  new_exception_id UUID NOT NULL,
  target_dispute_id UUID NOT NULL,
  score DOUBLE PRECISION NOT NULL,
  rationale TEXT,
  status TEXT NOT NULL,
  decided_by_user_id TEXT,
  decided_at TIMESTAMPTZ,
  created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_correlations_tenant_status ON correlations (tenant_id, status);
CREATE INDEX IF NOT EXISTS idx_correlations_exception ON correlations (tenant_id, new_exception_id);
CREATE INDEX IF NOT EXISTS idx_correlations_dispute ON correlations (tenant_id, target_dispute_id);

CREATE TABLE IF NOT EXISTS ingestion_sources (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  source_system TEXT NOT NULL,
  display_name TEXT NOT NULL,
  is_enabled BOOLEAN NOT NULL DEFAULT FALSE,
  config JSONB NOT NULL DEFAULT '{}'::jsonb,
  cursor TEXT,
  last_successful_pull_at TIMESTAMPTZ,
  last_error JSONB,
  UNIQUE (tenant_id, source_system)
);

CREATE INDEX IF NOT EXISTS idx_ingestion_sources_tenant ON ingestion_sources (tenant_id);

CREATE TABLE IF NOT EXISTS ingestion_runs (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  source_system TEXT NOT NULL,
  status TEXT NOT NULL,
  exceptions_attempted INTEGER NOT NULL DEFAULT 0,
  exceptions_stored INTEGER NOT NULL DEFAULT 0,
  exceptions_skipped INTEGER NOT NULL DEFAULT 0,
  exceptions_rejected INTEGER NOT NULL DEFAULT 0,
  source_refs JSONB NOT NULL DEFAULT '[]'::jsonb,
  started_at TIMESTAMPTZ NOT NULL,
  finished_at TIMESTAMPTZ,
  cursor TEXT,
  error JSONB
);

CREATE INDEX IF NOT EXISTS idx_ingestion_runs_tenant_started
  ON ingestion_runs (tenant_id, started_at DESC);

CREATE TABLE IF NOT EXISTS playbooks (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  code TEXT NOT NULL,
  display_name TEXT NOT NULL,
  description TEXT NOT NULL DEFAULT '',
  workflow_engine_workflow_id TEXT NOT NULL,
  required_inputs_schema TEXT NOT NULL DEFAULT '{}',
  is_active BOOLEAN NOT NULL DEFAULT TRUE,
  UNIQUE (tenant_id, code)
);

CREATE INDEX IF NOT EXISTS idx_playbooks_tenant ON playbooks (tenant_id);

CREATE TABLE IF NOT EXISTS reports (
  id UUID PRIMARY KEY,
  tenant_id UUID NOT NULL,
  dispute_id UUID NOT NULL,
  kind TEXT NOT NULL,
  status TEXT NOT NULL,
  tenant_snapshot TEXT NOT NULL,
  source_filters TEXT NOT NULL,
  storage_path TEXT,
  content_sha256 TEXT,
  generated_by_user_id TEXT,
  generated_at TIMESTAMPTZ NOT NULL,
  failed_at TIMESTAMPTZ,
  error TEXT
);

CREATE INDEX IF NOT EXISTS idx_reports_tenant_dispute ON reports (tenant_id, dispute_id);

CREATE TABLE IF NOT EXISTS timeline_entries (
  seq BIGSERIAL PRIMARY KEY,
  id UUID NOT NULL UNIQUE,
  dispute_id UUID NOT NULL,
  tenant_id UUID NOT NULL,
  kind TEXT NOT NULL,
  actor_kind TEXT NOT NULL,
  actor_id TEXT NOT NULL,
  body TEXT NOT NULL,
  occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_timeline_tenant_dispute
  ON timeline_entries (tenant_id, dispute_id, seq);

DROP TRIGGER IF EXISTS trg_timeline_entries_immutable ON timeline_entries;
CREATE TRIGGER trg_timeline_entries_immutable
  BEFORE UPDATE OR DELETE ON timeline_entries
  FOR EACH ROW EXECUTE FUNCTION drw_forbid_mutation();

CREATE TABLE IF NOT EXISTS audit_log (
  seq BIGSERIAL PRIMARY KEY,
  id UUID NOT NULL UNIQUE,
  tenant_id UUID NOT NULL,
  actor_kind TEXT NOT NULL,
  actor_id TEXT NOT NULL,
  action TEXT NOT NULL,
  entity_kind TEXT NOT NULL,
  entity_id UUID NOT NULL,
  before_state TEXT,
  after_state TEXT,
  occurred_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_audit_log_tenant_seq ON audit_log (tenant_id, seq);
CREATE INDEX IF NOT EXISTS idx_audit_log_tenant_entity ON audit_log (tenant_id, entity_kind, entity_id, seq);

DROP TRIGGER IF EXISTS trg_audit_log_immutable ON audit_log;
CREATE TRIGGER trg_audit_log_immutable
  BEFORE UPDATE OR DELETE ON audit_log
  FOR EACH ROW EXECUTE FUNCTION drw_forbid_mutation();

CREATE TABLE IF NOT EXISTS reference_sequences (
  tenant_id UUID NOT NULL,
  year INTEGER NOT NULL,
  last_seq INTEGER NOT NULL DEFAULT 0,
  PRIMARY KEY (tenant_id, year)
);

CREATE TABLE IF NOT EXISTS sla_breaches (
  dispute_id UUID NOT NULL,
  sla_due_at TIMESTAMPTZ NOT NULL,
  breached_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  PRIMARY KEY (dispute_id, sla_due_at)
);

CREATE TABLE IF NOT EXISTS hub_deliveries (
  tenant_id UUID NOT NULL,
  delivery_id TEXT NOT NULL,
  received_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
  PRIMARY KEY (tenant_id, delivery_id)
);
