package org.telegramantibot.cleanup;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

@Service
public class CleanupReportService {
    public record Run(long id, long chat, boolean dryRun, LocalDate scheduled, Integer confirmedLimit) {}

    private final JdbcClient db;

    public CleanupReportService(JdbcClient db) {
        this.db = db;
    }

    public Optional<Long> request(long chat, boolean dryRun) {
        return request(chat, dryRun, null);
    }

    public Optional<Long> request(long chat, boolean dryRun, LocalDate scheduledFor) {
        return request(chat, dryRun, scheduledFor, null);
    }

    public Optional<Long> requestConfirmed(long chat, int limit) {
        return request(chat, false, null, limit);
    }

    private Optional<Long> request(long chat, boolean dryRun, LocalDate scheduledFor, Integer confirmedLimit) {
        return db.sql("""
                insert into cleanup_runs (chat_id,dry_run,status,scheduled_for,confirmed_limit)
                select :chat,:dry,'QUEUED',:scheduled,:limit
                where pg_try_advisory_xact_lock(40120251)
                  and not exists (select 1 from cleanup_runs where retry_at > now() or status in ('QUEUED','RUNNING'))
                on conflict do nothing returning id
                """).param("chat", chat).param("dry", dryRun).param("scheduled", scheduledFor)
                .param("limit", confirmedLimit).query(Long.class).optional();
    }

    public Optional<Run> next() {
        return db.sql("""
                select id,chat_id,dry_run,scheduled_for,confirmed_limit from cleanup_runs
                where status in ('QUEUED','RUNNING')
                  and not exists (select 1 from cleanup_runs where retry_at > now())
                order by id limit 1
                """).query((rs, row) -> new Run(rs.getLong(1), rs.getLong(2), rs.getBoolean(3),
                rs.getObject(4, LocalDate.class), rs.getObject(5, Integer.class))).optional();
    }

    public void begin(long run, boolean dryRun) {
        db.sql("update cleanup_runs set status='RUNNING',dry_run=:dry where id=:id")
                .param("id", run).param("dry", dryRun).update();
    }

    public void finish(long run, String state, int observed, Integer total, String detail, Instant retry) {
        db.sql("""
                update cleanup_runs set status=:state,observed=:observed,reported_total=:total,
                    detail=:detail,finished_at=now(),retry_at=:retry where id=:id
                """).param("id", run).param("state", state).param("observed", observed).param("total", total)
                .param("detail", detail).param("retry", retry == null ? null : Timestamp.from(retry)).update();
    }

    public void candidate(long run, long user, String status, String detail) {
        db.sql("""
                insert into cleanup_candidates (run_id,user_id,status,detail) values (:run,:usr,:state,:detail)
                on conflict (run_id,user_id) do update set status=excluded.status,detail=excluded.detail
                """).param("run", run).param("usr", user).param("state", status).param("detail", detail).update();
    }

    public Optional<String> candidateStatus(long run, long user) {
        return db.sql("select status from cleanup_candidates where run_id=:run and user_id=:usr")
                .param("run", run).param("usr", user).query(String.class).optional();
    }

    public int usedBudget(long run) {
        return db.sql("""
                select count(*) from cleanup_candidates where run_id=:run and
                    status in ('IN_PROGRESS','REMOVED','FAILED','RATE_LIMITED','STILL_PRESENT','UNVERIFIED')
                """).param("run", run).query(Integer.class).single();
    }

    public void closeInterruptedCandidates(long run) {
        db.sql("""
                update cleanup_candidates set status='UNVERIFIED', detail='interrupted_before_verification'
                where run_id=:run and status='IN_PROGRESS'
                """).param("run", run).update();
    }

    public String summary(long chat) {
        return latestId(chat).map(this::summaryFor).orElse("Проверок ещё не было.");
    }

    private Optional<Long> latestId(long chat) {
        return db.sql("select id from cleanup_runs where chat_id=:chat order by id desc limit 1")
                .param("chat", chat).query(Long.class).optional();
    }

    private String summaryFor(long run) {
        return db.sql("select * from cleanup_runs where id=:run")
                .param("run", run).query((rs, row) -> {
                    Integer total = rs.getObject("reported_total", Integer.class);
                    int observed = rs.getInt("observed");
                    return "Запуск #" + rs.getLong("id") + " — " + rs.getString("status")
                            + ", dry-run " + rs.getBoolean("dry_run")
                            + "\nПросмотрено: " + observed + ". Оценка недоступных: "
                            + (total == null ? "неизвестна" : Math.max(0, total - observed) + " из " + total)
                            + ".\n" + rs.getString("detail");
                }).optional().orElse("Проверок ещё не было.");
    }

    public String status(long runId) {
        return db.sql("select status from cleanup_runs where id=:id").param("id", runId).query(String.class).single();
    }

    public String details(long chat) {
        return latestId(chat).map(this::detailsFor).orElse("Проверок ещё не было.");
    }

    public String detailsFor(long run) {
        var outcomes = db.sql("""
                select c.status || ' ' || count(*) from cleanup_candidates c
                where c.run_id=:run
                group by c.status order by c.status
                """).param("run", run).query(String.class).list();
        String header = summaryFor(run);
        return outcomes.isEmpty() ? header : header + "\n" + String.join(", ", outcomes);
    }
}
