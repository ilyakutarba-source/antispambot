alter table admin_panel
    add column session_id uuid not null default gen_random_uuid(),
    add column created_at timestamptz not null default now();

alter table admin_button add column session_id uuid;
update admin_button b set session_id=p.session_id from admin_panel p
    where b.owner_id=p.owner_id and b.revision=p.revision;
