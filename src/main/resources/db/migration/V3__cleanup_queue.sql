alter table cleanup_runs add column retry_at timestamptz;
create unique index cleanup_runs_active on cleanup_runs (chat_id) where status in ('QUEUED','RUNNING');
create index cleanup_runs_retry on cleanup_runs (retry_at) where retry_at is not null;
