alter table spam_violations add column fingerprint char(64);
create index spam_violations_cooldown on spam_violations (chat_id, user_id, fingerprint, created_at);
