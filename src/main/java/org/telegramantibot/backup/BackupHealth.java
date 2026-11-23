package org.telegramantibot.backup;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.OwnerNotifications;

@Service
public class BackupHealth {
    public record Snapshot(String postgres, String mtproto, String restore, Instant created, long postgresBytes,
                           long sessionBytes, long freeBytes, String backup, Instant attempted, Instant restored) {}
    private static final long MIN_FREE = 512L * 1024 * 1024;
    private static final DateTimeFormatter MINSK = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm").withZone(ZoneId.of("Europe/Minsk"));
    private final Path report;
    private final Clock clock;
    private final JdbcClient db;
    private final AdminPreferences audit;
    private final OwnerNotifications notifications;
    private final int staleHours;

    public BackupHealth(@Value("${advanced.backup-status:/var/lib/antibot/mtproto/backup-health.tsv}") String report,
                        @Value("${advanced.backup-stale-hours:48}") int staleHours, Clock clock,
                        JdbcClient db, AdminPreferences audit, OwnerNotifications notifications) {
        this.report = Path.of(report);
        this.staleHours = Math.max(1, staleHours);
        this.clock = clock;
        this.db = db;
        this.audit = audit;
        this.notifications = notifications;
    }

    public Snapshot read() {
        if (!Files.isRegularFile(report, LinkOption.NOFOLLOW_LINKS)) return unknown();
        try (var source = Files.newInputStream(report, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = source.readNBytes(513);
            if (data.length > 512) return unknown();
            return parse(new String(data, java.nio.charset.StandardCharsets.US_ASCII), clock.instant(), staleHours);
        } catch (IOException | RuntimeException exception) {
            return unknown();
        }
    }

    static Snapshot parse(String data, Instant now, int staleHours) {
        String[] parts = data.strip().split("\t", -1);
        boolean scheduled = parts.length == 11 && "2".equals(parts[0]);
        if (!scheduled && (parts.length != 8 || !"1".equals(parts[0]))) return unknown();
        if (!List.of("VERIFIED", "DAMAGED", "MISSING").contains(parts[6])
                || !List.of("VERIFIED", "UNVERIFIED", "STALE", "RESTORE_FAILED").contains(parts[7])) return unknown();
        String backup = scheduled ? parts[8] : null;
        if (scheduled && !List.of("VERIFIED", "UNKNOWN", "LOW_DISK", "SOURCE_UNAVAILABLE", "POSTGRES_FAILED",
                "MTPROTO_FAILED", "INTEGRITY_FAILED", "INTERRUPTED").contains(backup)) return unknown();
        try {
            long checked = Long.parseLong(parts[1]);
            long created = Long.parseLong(parts[2]);
            long pg = Long.parseLong(parts[3]);
            long session = Long.parseLong(parts[4]);
            long free = Long.parseLong(parts[5]);
            long attempted = scheduled ? Long.parseLong(parts[9]) : 0;
            long restored = scheduled ? Long.parseLong(parts[10]) : 0;
            if (checked < now.getEpochSecond() - 3 * 3600 || checked > now.getEpochSecond() + 60
                    || created < 0 || created > checked || pg < 0 || session < 0 || free < 0
                    || attempted < 0 || attempted > checked || restored < 0 || restored > checked) return unknown();
            String common = parts[6];
            if ("VERIFIED".equals(common)) {
                long reserve = scheduled ? MIN_FREE : 64L * 1024 * 1024;
                common = created == 0 ? "UNKNOWN" : free < reserve ? "LOW_DISK"
                        : now.getEpochSecond() - created > staleHours * 3600L ? "STALE" : "VERIFIED";
            }
            return new Snapshot(pg == 0 && "VERIFIED".equals(common) ? "MISSING" : common,
                    session == 0 && "VERIFIED".equals(common) ? "MISSING" : common,
                    scheduled || "VERIFIED".equals(parts[6]) ? parts[7] : "UNVERIFIED",
                    instant(created), pg, session, free, backup, instant(attempted), instant(restored));
        } catch (NumberFormatException exception) {
            return unknown();
        }
    }

    private static Instant instant(long seconds) { return seconds == 0 ? null : Instant.ofEpochSecond(seconds); }

    private static Snapshot unknown() {
        return new Snapshot("UNKNOWN", "UNKNOWN", "UNVERIFIED", null, 0, 0, -1, null, null, null);
    }

    public String summary() {
        Snapshot state = read();
        return "PostgreSQL: " + state.postgres() + " · " + size(state.postgresBytes())
                + "\nMTProto: " + state.mtproto() + " · " + size(state.sessionBytes())
                + "\nПоследний подтверждённый архив: " + when(state.created())
                + (state.backup() == null ? "" : "\nПоследний запуск: " + state.backup() + " · " + when(state.attempted()))
                + "\nПробное восстановление: " + state.restore() + (state.restored() == null ? "" : " · " + when(state.restored()))
                + "\nСвободно: " + (state.freeBytes() < 0 ? "UNKNOWN" : size(state.freeBytes()));
    }

    public void check() {
        Snapshot state = read();
        alert("PostgreSQL", state.postgres(), state.created());
        alert("MTProto", state.mtproto(), state.created());
        alert("Восстановление", state.restore(), state.created());
        if (state.backup() != null) alert("Ежедневный backup", state.backup(), state.created());
    }

    private void alert(String component, String state, Instant created) {
        String previous = db.sql("""
                insert into backup_health_alert(component,observed_state) values (:component,:state)
                on conflict(component) do nothing returning component
                """).param("component", component).param("state", state).query(String.class).optional().orElse("");
        if (previous.isEmpty()) {
            boolean changed = db.sql("update backup_health_alert set observed_state=:state,observed_at=now() where component=:component and observed_state<>:state")
                    .param("state", state).param("component", component).update() == 1;
            if (changed) audit.event(0, "BACKUP_HEALTH", component + " " + state);
        } else {
            audit.event(0, "BACKUP_HEALTH", component + " " + state);
        }
        boolean send = db.sql("""
                select (delivered_state is distinct from :state or (:state<>'VERIFIED' and delivered_at<now()-interval '24 hours'))
                    and (:state<>'VERIFIED' or delivered_state is not null)
                from backup_health_alert where component=:component
                """).param("state", state).param("component", component).query(Boolean.class).single();
        if (send && audit.flag(0, Key.BACKUP_ALERT, false) && notifications.send(Key.BACKUP_ALERT,
                ("VERIFIED".equals(state) ? "✅ Резервное копирование восстановлено" : "⚠️ Резервные копии · " + state)
                        + "\nКомпонент: " + component + "\nПоследний подтверждённый архив: " + when(created)
                        + recommendation(state))) {
            db.sql("update backup_health_alert set delivered_state=:state,delivered_at=now() where component=:component")
                    .param("state", state).param("component", component).update();
        }
    }

    private static String recommendation(String state) {
        return switch (state) {
            case "VERIFIED" -> "";
            case "LOW_DISK" -> "\nПроверьте свободное место в хранилище AntiBot.";
            case "POSTGRES_FAILED" -> "\nПроверьте доступность PostgreSQL и журнал pg_dump.";
            case "MTPROTO_FAILED" -> "\nПроверьте доступность контейнера и состояние SQLite-сессии.";
            case "RESTORE_FAILED" -> "\nПроверьте результат изолированного восстановления.";
            default -> "\nПроверьте журнал заданий и целостность архива.";
        };
    }

    private static String size(long bytes) { return bytes >= 1024 * 1024 ? (bytes / (1024 * 1024)) + " МиБ" : bytes + " Б"; }
    private static String when(Instant instant) { return instant == null ? "UNKNOWN" : MINSK.format(instant) + " Минск"; }
}
