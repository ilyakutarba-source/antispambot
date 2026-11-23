create table admin_setting (
    chat_id bigint not null,
    name text not null,
    value text not null,
    primary key (chat_id, name)
);

create table admin_panel (
    owner_id bigint primary key,
    message_id bigint not null,
    group_id bigint not null,
    revision uuid not null,
    input_kind text,
    expires_at timestamptz not null
);

create table admin_button (
    token uuid primary key,
    owner_id bigint not null references admin_panel on delete cascade,
    revision uuid not null,
    command text not null,
    argument text not null,
    expires_at timestamptz not null
);
create index admin_button_owner on admin_button (owner_id);

create table admin_event (
    id bigint generated always as identity primary key,
    chat_id bigint not null,
    kind text not null,
    detail text not null default '',
    created_at timestamptz not null default now()
);
create index admin_event_timeline on admin_event (chat_id, created_at desc);

create table member_join_observation (
    chat_id bigint not null,
    user_id bigint not null,
    joined_at timestamptz not null,
    primary key (chat_id,user_id,joined_at)
);
create index member_join_observation_timeline on member_join_observation (chat_id,joined_at);
insert into member_join_observation (chat_id,user_id,joined_at)
    select chat_id,user_id,joined_at from chat_members where joined_at is not null;

create table owner_report_delivery (owner_id bigint not null, chat_id bigint not null, delivery_date date not null,
    primary key (owner_id,chat_id,delivery_date));

alter table cleanup_runs add column confirmed_limit integer check (confirmed_limit between 1 and 100);
