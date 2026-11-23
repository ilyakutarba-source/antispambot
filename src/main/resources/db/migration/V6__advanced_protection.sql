create table raid_signal (
    chat_id bigint not null,
    user_id bigint not null,
    kind text not null check (kind in ('JOIN','REQUEST','NEWCOMER_SPAM')),
    observed_at timestamptz not null,
    primary key (chat_id, kind, user_id, observed_at)
);
create index raid_signal_window on raid_signal (chat_id, observed_at);

create table raid_state (
    chat_id bigint primary key,
    started_at timestamptz not null,
    active_until timestamptz not null,
    last_wave_at timestamptz not null,
    ended boolean not null default false
);

create table content_inspection (
    chat_id bigint not null,
    message_id bigint not null,
    fingerprint char(64) not null,
    inspected_at timestamptz not null default now(),
    primary key (chat_id, message_id, fingerprint)
);
create index content_inspection_age on content_inspection (inspected_at);

create table content_revision (
    chat_id bigint not null,
    message_id bigint not null,
    revision_at timestamptz not null,
    fingerprint char(64) not null,
    primary key (chat_id, message_id)
);
create index content_revision_age on content_revision (revision_at);

create table protection_rule (
    id bigint generated always as identity primary key,
    chat_id bigint not null,
    kind text not null check (kind in ('WORD','PHRASE','DOMAIN','SUBDOMAINS','PHRASE_LINK','ALLOW_DOMAIN')),
    value text not null check (char_length(value) between 1 and 253),
    reaction text not null check (reaction in ('LOG_ONLY','DELETE_MESSAGE','WARNING','TEMPORARY_RESTRICTION','ESCALATE_FOR_REVIEW')),
    enabled boolean not null default true,
    actor_id bigint not null,
    created_at timestamptz not null default now(),
    changed_at timestamptz not null default now(),
    unique (chat_id, kind, value)
);
create index protection_rule_enabled on protection_rule (chat_id, id) where enabled;

create table user_report (
    id bigint generated always as identity primary key,
    chat_id bigint not null,
    message_id bigint not null,
    reporter_id bigint not null,
    target_id bigint,
    reason varchar(80) not null,
    message_at timestamptz not null,
    created_at timestamptz not null default now(),
    delivered_at timestamptz,
    card_token uuid unique,
    card_message_id bigint,
    resolved_by bigint,
    status text not null default 'NEW' check (status in ('NEW','IN_REVIEW','RESOLVED','REJECTED','EXPIRED')),
    unique (chat_id, message_id, reporter_id)
);
create index user_report_rate on user_report (chat_id, reporter_id, created_at desc);
create index user_report_inbox on user_report (chat_id, id desc);
create index user_report_pending on user_report (id) where delivered_at is null and status = 'NEW';

create table sanction_history (
    id bigint generated always as identity primary key,
    action_id bigint references moderation_actions (id) on delete set null,
    chat_id bigint not null,
    user_id bigint not null,
    kind text not null,
    source text not null,
    message_id bigint,
    reason varchar(160) not null,
    status text not null check (status in ('UNKNOWN','APPLIED','REJECTED','REVERSED','SUPERSEDED')),
    expected_until timestamptz,
    created_at timestamptz not null default now(),
    reversed_at timestamptz,
    reversed_by bigint
);
create index sanction_history_chat on sanction_history (chat_id, id desc);
create index sanction_history_target on sanction_history (chat_id, user_id, id desc);
create unique index sanction_delete_once on sanction_history (chat_id, message_id)
    where message_id is not null and status in ('APPLIED','UNKNOWN','SUPERSEDED');

create table backup_health_alert (
    component text primary key,
    delivered_state text,
    delivered_at timestamptz,
    observed_state text not null,
    observed_at timestamptz not null default now()
);
