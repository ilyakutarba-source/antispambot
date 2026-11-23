package org.telegramantibot.storage;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "workers.enabled", matchIfMissing = true)
public class RetentionJob {
    private final JdbcClient db;

    public RetentionJob(JdbcClient db) {
        this.db = db;
    }

    @Scheduled(fixedDelay = 3600000, initialDelay = 60000)
    public void prune() {
        db.sql("delete from admin_button where expires_at < now()").update();
        db.sql("delete from admin_event where created_at < now() - interval '90 days'").update();
        db.sql("delete from member_join_observation where joined_at < now() - interval '90 days'").update();
        db.sql("delete from raid_signal where observed_at < now() - interval '1 day'").update();
        db.sql("delete from content_inspection where inspected_at < now() - interval '2 days'").update();
        db.sql("delete from content_revision where revision_at < now() - interval '2 days'").update();
        db.sql("update user_report set status='EXPIRED' where status in ('NEW','IN_REVIEW') and created_at < now() - interval '7 days'").update();
        db.sql("delete from user_report where created_at < now() - interval '90 days'").update();
        db.sql("delete from owner_report_delivery where delivery_date < current_date-90").update();
        db.sql("delete from message_signals where seen_at < now() - interval '2 hours'").update();
        db.sql("delete from processed_updates where processed_at < now() - interval '14 days'").update();
        db.sql("delete from spam_violations where expires_at < now()").update();
        db.sql("delete from moderation_actions where finished_at < now() - interval '90 days'").update();
        db.sql("""
                delete from captcha_challenges c where finished_at < now() - interval '90 days'
                  and not exists (select 1 from moderation_actions a where a.challenge_id = c.id)
                """).update();
        db.sql("""
                delete from cleanup_candidates where run_id in
                    (select id from cleanup_runs where finished_at < now() - interval '90 days')
                """).update();
        db.sql("""
                delete from cleanup_runs r where finished_at < now() - interval '90 days'
                  and not exists (select 1 from cleanup_candidates c where c.run_id = r.id)
                """).update();
    }
}
