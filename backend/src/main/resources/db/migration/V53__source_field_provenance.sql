alter table source_records add column field_provenance jsonb not null default '{}'::jsonb;
