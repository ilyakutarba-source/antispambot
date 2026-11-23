alter table cleanup_runs add column scheduled_for date;
create unique index cleanup_runs_scheduled on cleanup_runs (chat_id, scheduled_for)
    where scheduled_for is not null;
