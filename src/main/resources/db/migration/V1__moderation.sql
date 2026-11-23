create table chat_members (
    chat_id bigint not null,
    user_id bigint not null,
    status text not null check (status in ('member','administrator','creator','restricted','left','kicked')),
    present boolean not null,
    joined_at timestamptz,
    event_at timestamptz not null,
    primary key (chat_id, user_id)
);

create table processed_updates (
    update_id bigint primary key,
    processed_at timestamptz not null default now()
);
create index processed_updates_age on processed_updates (processed_at);

create table chat_settings (
    chat_id bigint primary key,
    panic boolean not null default false
);
create table whitelist (
    chat_id bigint not null,
    user_id bigint not null,
    added_by bigint not null,
    created_at timestamptz not null default now(),
    primary key (chat_id, user_id)
);

create table captcha_challenges (
    id uuid primary key,
    chat_id bigint not null,
    user_id bigint not null,
    prompt_chat_id bigint not null,
    message_id bigint,
    left_number integer not null,
    right_number integer not null,
    options text not null,
    state text not null check (state in ('PENDING','PASSED','FAILED','EXPIRED','CANCELLED')),
    join_request boolean not null,
    expires_at timestamptz not null,
    mute_until timestamptz not null,
    finished_at timestamptz
);
create unique index captcha_active_user on captcha_challenges (chat_id, user_id)
    where state in ('PENDING','FAILED');
create index captcha_expiry on captcha_challenges (expires_at) where state in ('PENDING','FAILED');

create table message_signals (
    chat_id bigint not null,
    user_id bigint not null,
    message_id bigint not null,
    seen_at timestamptz not null,
    fingerprint char(64) not null,
    primary key (chat_id, message_id)
);
create index message_signals_sender on message_signals (chat_id, user_id, seen_at);
create index message_signals_hash on message_signals (chat_id, fingerprint, seen_at);
create index message_signals_age on message_signals (seen_at);

create table spam_violations (
    chat_id bigint not null,
    user_id bigint not null,
    message_id bigint not null,
    reason text not null,
    created_at timestamptz not null default now(),
    expires_at timestamptz not null,
    primary key (chat_id, message_id)
);
create index spam_violations_sender on spam_violations (chat_id, user_id, expires_at);
create index spam_violations_expiry on spam_violations (expires_at);

create table cleanup_runs (
    id bigint generated always as identity primary key,
    chat_id bigint not null,
    dry_run boolean not null,
    status text not null,
    started_at timestamptz not null default now(),
    finished_at timestamptz,
    observed integer not null default 0,
    reported_total integer,
    detail text not null default ''
);
create index cleanup_runs_chat on cleanup_runs (chat_id, id desc);
create table cleanup_candidates (
    run_id bigint not null references cleanup_runs (id),
    user_id bigint not null,
    status text not null,
    detail text not null default '',
    primary key (run_id, user_id)
);

create table moderation_actions (
    id bigint generated always as identity primary key,
    dedupe_key text not null unique,
    chat_id bigint not null,
    user_id bigint not null,
    kind text not null,
    challenge_id uuid references captcha_challenges (id),
    actor_id bigint,
    payload text not null default '',
    state text not null default 'READY' check (state in ('READY','DONE','SKIPPED','FAILED')),
    attempts integer not null default 0,
    available_at timestamptz not null default now(),
    created_at timestamptz not null default now(),
    finished_at timestamptz,
    detail text not null default ''
);
create index moderation_actions_ready on moderation_actions (available_at, id) where state = 'READY';
create index moderation_actions_chat on moderation_actions (chat_id, kind, state);
