package org.telegramantibot.admin;

import static org.telegramantibot.admin.AdminPreferences.Key.*;
import static org.telegramantibot.admin.PanelViews.*;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;
import org.telegramantibot.admin.PanelStore.Button;
import org.telegramantibot.admin.PanelViews.View;
import org.telegramantibot.backup.BackupHealth;
import org.telegramantibot.moderation.AdvancedProtection;
import org.telegramantibot.moderation.GroupReports;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.spam.PolicyRules;

@Component
public class AdvancedViews {
    private static final DateTimeFormatter MINSK = DateTimeFormatter.ofPattern("dd.MM HH:mm").withZone(ZoneId.of("Europe/Minsk"));
    private final AdminPreferences prefs;
    private final AdvancedProtection protection;
    private final PolicyRules rules;
    private final GroupReports reports;
    private final Sanctions sanctions;
    private final BackupHealth backup;
    private final JdbcClient db;
    private final OwnerAccess owner;
    private final Clock clock;
    private final ModerationGuard guard;
    private final PanelQueries data;

    public AdvancedViews(AdminPreferences prefs, AdvancedProtection protection, PolicyRules rules, GroupReports reports,
                         Sanctions sanctions, BackupHealth backup, JdbcClient db, OwnerAccess owner, Clock clock,
                         ModerationGuard guard, PanelQueries data) {
        this.prefs = prefs;
        this.protection = protection;
        this.rules = rules;
        this.reports = reports;
        this.sanctions = sanctions;
        this.backup = backup;
        this.db = db;
        this.owner = owner;
        this.clock = clock;
        this.guard = guard;
        this.data = data;
    }

    String enforcementLabel(long chat) { return "Расширенные правила: " + enforcement(chat); }

    private String enforcement(long chat) {
        if (guard.panic(chat)) return "санкции приостановлены";
        return protection.enforces(chat) && !guard.observation(chat) && guard.telegramAvailable()
                ? "применяют выбранные действия" : "только записывают в журнал";
    }

    private String featureMode(long chat, AdminPreferences.Key feature) {
        return prefs.flag(chat, feature, false) ? enforcement(chat) : "выключено";
    }

    String dashboard(long chat) {
        var archive = backup.read();
        boolean available = "VERIFIED".equals(archive.postgres()) && "VERIFIED".equals(archive.mtproto());
        String backupState = !available ? "требуется проверка" : "верифицирована · " + date(archive.created());
        if (available && (!List.of("VERIFIED", "UNKNOWN").contains(archive.backup() == null ? "UNKNOWN" : archive.backup())
                || !"VERIFIED".equals(archive.restore()))) backupState += " · есть предупреждение";
        return "Новых жалоб: " + reports.newCount(chat) + (prefs.flag(chat, REPORTS, false) ? "" : " · приём выключен")
                + "\nРезервная копия: " + backupState + "\nПроверка участников: " + PanelQueries.healthLabel(data.cleanup(chat).status());
    }

    Optional<View> screen(long chat, String screen, String arg) {
        return Optional.ofNullable(switch (screen) {
            case "raid" -> raid(chat);
            case "raid_history" -> view("🚨 История антирейда\n" + events(chat, List.of("RAID_START", "RAID_EXTEND", "RAID_END")), nav("raid"));
            case "probation" -> probation(chat);
            case "links" -> view("🔗 Проверка ссылок\nРежим: " + featureMode(chat, LINKS) + "\nПроверяет адрес и домен, не открывая ссылку.",
                    row(toggle("Расширенный анализ", LINKS, prefs.flag(chat, LINKS, false)), button("Политика новичков", "probation")),
                    row(button("Разрешённые домены", "rule_list", "allow,0"), button("Запрещённые домены", "rule_list", "deny,0")),
                    row(button("Добавить правило", "rule_types", "0"), button("Проверить ссылку или текст", "input", "sample")),
                    row(button("Срабатывания", "policy_events", "links")), nav("protect"));
            case "rules" -> view("🚫 Чёрный список\nРежим: " + featureMode(chat, BLACKLIST),
                    row(toggle("Правила", BLACKLIST, prefs.flag(chat, BLACKLIST, false)), button("Добавить правило", "rule_types", "0")),
                    row(button("Фразы", "rule_list", "phrases,0"), button("Домены", "rule_list", "deny,0")),
                    row(button("Проверить текст", "input", "sample"), button("Срабатывания", "policy_events", "rules")), nav("protect"));
            case "rule_types" -> ruleTypes(Long.parseLong(arg));
            case "rule_list" -> ruleList(chat, arg);
            case "rule" -> rules.find(chat, Long.parseLong(arg)).filter(PolicyRules.Rule::enabled).map(this::rule).orElse(view("Правило недоступно.", nav("rules")));
            case "policy_events" -> view("🧾 Последние срабатывания\n" + events(chat,
                    List.of("POLICY_FLAG", "EDITED_FLAG", "POLICY_REVIEW_PENDING", "POLICY_WARNING")),
                    nav(List.of("links", "probation").contains(arg) ? arg : "rules"));
            case "reports" -> inbox(chat, page(arg));
            case "report" -> reports.find(chat, Long.parseLong(arg)).map(this::report).orElse(view("Жалоба недоступна.", nav("reports")));
            case "sanctions" -> reversals(chat, page(arg));
            case "sanction" -> sanctions.find(chat, Long.parseLong(arg)).map(this::sanction).orElse(view("Санкция недоступна.", nav("sanctions")));
            case "backup" -> view("💾 Резервные копии\n" + backupText(backup.read()),
                    row(button("Проверить состояние", "backup"), button("История", "backup_history")),
                    row(toggle("Уведомления", BACKUP_ALERT, prefs.flag(0, BACKUP_ALERT, false)), button("Технические детали", "backup_details")), nav("overview"));
            case "backup_details" -> view("💾 Технические детали\n" + backup.summary(), nav("backup"));
            case "backup_history" -> view("💾 История резервных копий\n" + events(0, List.of("BACKUP_HEALTH")), nav("backup"));
            default -> null;
        });
    }

    Optional<View> input(String kind) {
        if (kind.startsWith("rule_value:")) {
            String[] parts = kind.split(":");
            var type = PolicyRules.Kind.valueOf(parts[2]);
            String description = switch (type) {
                case DOMAIN, ALLOW_DOMAIN, SUBDOMAINS -> "Допустимый формат — example.org, без https:// и пути.";
                case WORD -> "Отправьте одно слово.";
                case PHRASE, PHRASE_LINK -> "Отправьте фразу одним сообщением.";
            };
            return Optional.of(new View("Шаг 2 из 3. " + kindLabel(type) + "\n" + description, kind,
                    List.of(row(button("⬅️ Назад", "rule_types", parts[1]), button("Отмена", "rules")))));
        }
        String text = switch (kind) {
            case "RAID_WINDOW" -> "Окно антирейда в секундах от 15 до 900.";
            case "RAID_THRESHOLD" -> "Порог уникальных участников от 3 до 100.";
            case "RAID_MINUTES" -> "Длительность усиления в минутах от 1 до 180.";
            case "RAID_CAP" -> "Максимальная длительность в минутах от 1 до 360.";
            case "PROBATION_RATE" -> "Порог сообщений от 2 до 50. Для решения нужны дополнительные сигналы.";
            case "sample" -> "Отправьте пример до 500 символов без личных данных. Проверка только показывает сигналы и действия правил.";
            default -> kind.matches("rule:[0-9]{1,16}") ? "Отправьте тип, действие и значение в одной строке.\n"
                    + "Например: PHRASE LOG_ONLY гарантированный доход\n"
                    + "Типы: WORD, PHRASE, DOMAIN, SUBDOMAINS, ALLOW_DOMAIN, PHRASE_LINK\n"
                    + "Действия: LOG_ONLY, WARNING, DELETE_MESSAGE, TEMPORARY_RESTRICTION, ESCALATE_FOR_REVIEW" : null;
        };
        return text == null ? Optional.empty() : Optional.of(new View("✏️ " + text, kind,
                List.of(nav(kind.startsWith("rule:") || "sample".equals(kind) ? "rules" : PanelViews.destination(kind)))));
    }

    private View raid(long chat) {
        boolean enabled = prefs.flag(chat, RAID, false);
        boolean active = protection.raidActive(chat);
        String duration = active ? protection.raid(chat).map(r -> " до " + date(r.until())).orElse("") : "";
        return view("🚨 Антирейд\nУсиление " + state(active) + duration + "\nРежим: " + featureMode(chat, RAID)
                        + "\nПорог: " + prefs.number(chat, RAID_THRESHOLD, 8) + " · окно: " + prefs.number(chat, RAID_WINDOW, 120) + " с"
                        + "\nУсиление: " + prefs.number(chat, RAID_MINUTES, 15) + " мин · максимум: " + prefs.number(chat, RAID_CAP, 60) + " мин",
                row(toggle("Антирейд", RAID, enabled), button("История", "raid_history")),
                row(button("Порог", "input", "RAID_THRESHOLD"), button("Окно", "input", "RAID_WINDOW")),
                row(button("Длительность", "input", "RAID_MINUTES"), button("Максимум", "input", "RAID_CAP")),
                row(button("Включить усиление", "raid_preview"), button("Остановить усиление", "raid_stop")), nav("protect"));
    }

    private View probation(long chat) {
        boolean enabled = prefs.flag(chat, PROBATION, false);
        int hours = protection.hours(chat);
        int count = enabled ? db.sql("""
                select count(*) from chat_members m where m.chat_id=:chat and m.present and m.joined_at>:cutoff
                    and m.status not in ('creator','administrator') and m.user_id<>:owner
                    and not exists(select 1 from whitelist w where w.chat_id=m.chat_id and w.user_id=m.user_id)
                """).param("chat", chat).param("owner", owner.ownerId())
                .param("cutoff", java.sql.Timestamp.from(clock.instant().minusSeconds(hours * 3600L))).query(Integer.class).single() : 0;
        return view("👤 Новички\nРежим: " + featureMode(chat, PROBATION) + "\nНа испытательном сроке: " + count + "\nДлительность: " + hours
                        + " ч · порог сообщений: " + prefs.number(chat, PROBATION_RATE, 4),
                row(toggle("Испытательный срок", PROBATION, enabled), toggle("Проверка ссылок", PROBATION_LINKS, prefs.flag(chat, PROBATION_LINKS, true))),
                row(set("6 ч", PROBATION_HOURS, "6"), set("12 ч", PROBATION_HOURS, "12")),
                row(set("24 ч", PROBATION_HOURS, "24"), set("48 ч", PROBATION_HOURS, "48")),
                row(button("Лимит сообщений", "input", "PROBATION_RATE"), button("Срабатывания", "policy_events", "probation")), nav("protect"));
    }

    private View ruleList(long chat, String arg) {
        String[] parts = arg.split(",", 2);
        int page = page(parts[1]);
        return listing("Сохранённые правила", rules.list(chat, page, parts[0]), page, "rule_list", parts[0] + ",", "rules",
                r -> button("#" + r.id() + " · " + shortened(r.value()), "rule", Long.toString(r.id())));
    }

    private View rule(PolicyRules.Rule rule) {
        return view("🚫 Правило #" + rule.id() + "\n" + kindLabel(rule.kind()) + " · " + rule.value() + "\nДействие: " + reactionLabel(rule.reaction()),
                row(button("Изменить", "rule_types", Long.toString(rule.id())), button("Удалить", "rule_remove_preview", Long.toString(rule.id()))), nav("rules"));
    }

    private View ruleTypes(long id) {
        var choices = new ArrayList<List<Button>>();
        for (var kind : PolicyRules.Kind.values()) {
            choices.add(row(button(kindLabel(kind), "input", "rule_value:" + id + ":" + kind.name())));
        }
        choices.add(nav("rules"));
        return new View("Шаг 1 из 3. Выберите тип правила", null, choices);
    }

    View ruleActions(long id, PolicyRules.Kind type, String value) {
        var choices = new ArrayList<List<Button>>();
        if (type == PolicyRules.Kind.ALLOW_DOMAIN) {
            choices.add(row(button("Разрешить домен", "rule_reaction", id + "|" + type + " LOG_ONLY " + value)));
        } else {
            for (var reaction : PolicyRules.Reaction.values()) {
                choices.add(row(button(reactionLabel(reaction), "rule_reaction", id + "|" + type + " " + reaction + " " + value)));
            }
        }
        choices.add(row(button("⬅️ Назад", "input", "rule_value:" + id + ":" + type.name()), button("Отмена", "rules")));
        return new View("Шаг 3 из 3. Выберите действие\n" + kindLabel(type) + " · " + value, null, choices);
    }

    public static String kindLabel(PolicyRules.Kind kind) {
        return switch (kind) {
            case WORD -> "Слово целиком";
            case PHRASE -> "Фраза";
            case DOMAIN -> "Точный домен";
            case SUBDOMAINS -> "Поддомены";
            case PHRASE_LINK -> "Фраза и ссылка";
            case ALLOW_DOMAIN -> "Разрешённый домен";
        };
    }

    public static String reactionLabel(PolicyRules.Reaction reaction) {
        return switch (reaction) {
            case LOG_ONLY -> "Записать в журнал";
            case ESCALATE_FOR_REVIEW -> "Отметить для проверки";
            case WARNING -> "Предупредить";
            case DELETE_MESSAGE -> "Удалить сообщение";
            case TEMPORARY_RESTRICTION -> "Временно ограничить";
        };
    }

    private View inbox(long chat, int page) {
        var list = listing("🚩 Жалобы\n" + data.title(chat) + "\nНовых: " + reports.newCount(chat),
                reports.inbox(chat, page), page, "reports", "", "home",
                r -> button("#" + r.id() + " · " + reportStatus(r.status()) + " · " + r.reason(), "report", Long.toString(r.id())));
        var rows = new ArrayList<>(list.keys());
        rows.addFirst(row(toggle("Приём /report", REPORTS, prefs.flag(chat, REPORTS, false))));
        return new View(list.text(), null, rows);
    }

    private View report(GroupReports.Report report) {
        String id = Long.toString(report.id());
        String text = "🚩 Жалоба #" + id + " · " + reportStatus(report.status()) + "\n" + data.title(report.chat())
                + "\nПричина: " + report.reason() + "\nПолучена: " + date(report.created())
                + "\nСообщение: " + GroupReports.messageReference(report) + "\nОтправитель жалобы: " + report.reporter()
                + "\nАвтор сообщения: " + (report.target() == 0 ? "неизвестен" : report.target());
        if (!report.open()) return view(text, nav("reports"));
        return view(text, row(button("Взять в работу", "report_review", id), button("Отклонить", "report_reject", id)),
                row(button("Удалить", "report_delete_preview", id), button("Заблокировать", "report_ban_preview", id)), nav("reports"));
    }

    private View reversals(long chat, int page) {
        return listing("🔓 История санкций", sanctions.list(chat, page), page, "sanctions", "", "members",
                s -> button("#" + s.id() + " · " + s.kind() + " · " + s.status(), "sanction", Long.toString(s.id())));
    }

    private static String reportStatus(String status) {
        return switch (status) {
            case "NEW" -> "новая";
            case "IN_REVIEW" -> "в работе";
            case "RESOLVED" -> "решена";
            case "REJECTED" -> "отклонена";
            default -> "срок истёк";
        };
    }

    private static String backupText(BackupHealth.Snapshot state) {
        return "Последняя исправная копия: " + (state.created() == null ? "неизвестно" : date(state.created()))
                + "\nPostgreSQL: " + backupStatus(state.postgres()) + "\nСессия Telegram: " + backupStatus(state.mtproto())
                + "\nПробное восстановление: " + backupStatus(state.restore())
                + (state.restored() == null ? "" : " · " + date(state.restored()))
                + (state.backup() == null ? "" : "\nПоследний запуск: " + backupStatus(state.backup()));
    }

    private static String backupStatus(String status) {
        return switch (status) {
            case "VERIFIED" -> "проверено";
            case "STALE" -> "проверка устарела";
            case "LOW_DISK" -> "мало места";
            case "MISSING" -> "копия отсутствует";
            case "DAMAGED" -> "копия повреждена";
            case "UNVERIFIED", "UNKNOWN" -> "нет подтверждения";
            default -> "ошибка";
        };
    }

    private View sanction(Sanctions.Entry sanction) {
        String text = "Санкция #" + sanction.id() + " · " + sanction.status() + "\n" + sanction.kind() + " · " + sanction.source()
                + "\nУчастник: " + sanction.user() + "\n" + sanction.reason() + "\n" + date(sanction.created());
        return sanctions.reversible(sanction) ? view(text, row(button("Снять санкцию", "reverse_preview", Long.toString(sanction.id()))), nav("sanctions"))
                : view(text, nav("sanctions"));
    }

    private String events(long chat, List<String> kinds) {
        var rows = db.sql("select created_at,kind,detail from admin_event where chat_id=:chat and kind in (:kinds) order by id desc limit 10")
                .param("chat", chat).param("kinds", kinds).query((r, n) -> date(r.getTimestamp(1).toInstant()) + " · " + r.getString(2) + " · " + r.getString(3)).list();
        return rows.isEmpty() ? "Записей пока нет." : String.join("\n", rows);
    }

    private static <T> View listing(String text, List<T> values, int page, String screen, String prefix, String back, Function<T, Button> label) {
        var keys = new ArrayList<List<Button>>();
        values.stream().limit(5).forEach(item -> keys.add(row(label.apply(item))));
        var pagination = new ArrayList<Button>();
        if (page > 0) pagination.add(button("←", screen, prefix + (page - 1)));
        if (values.size() > 5) pagination.add(button("→", screen, prefix + (page + 1)));
        if (!pagination.isEmpty()) keys.add(pagination);
        keys.add(nav(back));
        return new View(text, null, keys);
    }

    private static int page(String arg) { return arg.isEmpty() ? 0 : Integer.parseInt(arg); }
    private static String date(Instant at) { return MINSK.format(at) + " Минск"; }
    private static String shortened(String text) { return text.length() <= 30 ? text : text.substring(0, 29) + "…"; }
}
