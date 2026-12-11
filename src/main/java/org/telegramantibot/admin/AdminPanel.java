package org.telegramantibot.admin;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.admin.PanelStore.Choice;
import org.telegramantibot.admin.PanelViews.View;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.moderation.ModerationGuard;
import org.telegramantibot.moderation.GroupReports;
import org.telegramantibot.moderation.Sanctions;
import org.telegramantibot.spam.PolicyRules;
import org.telegramantibot.storage.ActionStore.Action;
import org.telegramantibot.storage.ActionStore.Kind;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.TelegramException;

@Service
public class AdminPanel {
    private static final String STALE_PANEL = "Эта панель устарела. Используй /admin";
    private final OwnerAccess owner;
    private final TelegramSettings telegram;
    private final ModerationGuard guard;
    private final PanelStore panels;
    private final PanelViews views;
    private final PanelQueries data;
    private final OwnerOperations operations;
    private final OwnerNotifications notifications;
    private final BotApi api;
    private final Clock clock;
    private final PolicyRules rules;
    private final GroupReports reports;
    private final Sanctions sanctions;
    private final AdminMiniApp miniApp;
    private boolean commandsRegistered;

    public AdminPanel(OwnerAccess owner, TelegramSettings telegram, ModerationGuard guard, PanelStore panels,
                      PanelViews views, PanelQueries data, OwnerOperations operations, OwnerNotifications notifications,
                      BotApi api, Clock clock, PolicyRules rules, GroupReports reports,
                      Sanctions sanctions, AdminMiniApp miniApp) {
        this.owner = owner;
        this.telegram = telegram;
        this.guard = guard;
        this.panels = panels;
        this.views = views;
        this.data = data;
        this.operations = operations;
        this.notifications = notifications;
        this.api = api;
        this.clock = clock;
        this.rules = rules;
        this.reports = reports;
        this.sanctions = sanctions;
        this.miniApp = miniApp;
    }

    public boolean open(Action action, boolean fresh) {
        if (!telegram.online() || !owner.permits(action)) return false;
        long actor = action.user();
        var previous = panels.last(actor);
        if (fresh && miniApp.available()) {
            long message = api.send(actor, "Обзор, журнал и настройки группы. Ручная модерация доступна в /start.",
                    Map.of("reply_markup", Map.of("inline_keyboard", List.of(List.of(
                            Map.of("text", "Открыть управление", "web_app", Map.of("url", miniApp.url()))))),
                            "disable_notification", true));
            panels.activate(actor, message, miniApp.chat(), null, PanelStore.menu(List.of()));
            previous.filter(panel -> panel.message() > 0).ifPresent(panel -> clearPreviousKeyboard(actor, panel.message()));
            operations.screenVisited(actor, miniApp.chat(), "mini_app");
            registerCommands(actor);
            return true;
        }
        long group = previous.map(PanelStore.Panel::group).filter(guard::manages)
                .orElseGet(() -> telegram.chatIds().stream().filter(guard::enabled).sorted().findFirst()
                        .orElseGet(() -> telegram.chatIds().stream().filter(guard::manages).sorted().findFirst().orElse(0L)));
        View home = views.screen(group, "home", "");
        long previousMessage = previous.map(PanelStore.Panel::message).orElse(0L);
        if (fresh || previousMessage <= 0) {
            sendPanel(actor, group, home);
            if (previousMessage > 0) clearPreviousKeyboard(actor, previousMessage);
        } else {
            display(actor, group, home, "");
        }
        if (group != 0) operations.screenVisited(actor, group, "home");
        registerCommands(actor);
        return true;
    }

    String legacyConfirmation(long actor, long group, String action, long target) {
        operations.require(actor, group);
        try {
            View preview = "panic".equals(action) ? panicPreview(group)
                    : banPreview(actor, group, target, "ban".equals(action));
            if (panels.last(actor).filter(panel -> panel.message() > 0).isPresent()) {
                display(actor, group, preview, "");
            } else {
                sendPanel(actor, group, preview);
            }
            return null;
        } catch (OwnerOperations.Rejected exception) {
            return exception.getMessage();
        }
    }

    public boolean process(Action action) {
        if (action.kind() == Kind.PANEL_INPUT) {
            return valid(action) && input(action.user(), action.payload());
        }
        String[] parts = action.payload().split("\n", -1);
        if ((action.kind() != Kind.PANEL_CALLBACK && action.kind() != Kind.REPORT_CALLBACK)
                || parts.length != 3 || !parts[0].matches("[-A-Za-z0-9_:]{1,128}")) {
            return false;
        }
        if (!valid(action)) {
            boolean ownerPanel = action.kind() == Kind.PANEL_CALLBACK && action.chat() == action.user()
                    && owner.isOwner(action.user());
            acknowledge(parts[0], ownerPanel ? STALE_PANEL : "Доступ закрыт или кнопка устарела.");
            return false;
        }
        long message = parseLong(parts[1]);
        if (action.kind() == Kind.REPORT_CALLBACK) return reportCard(action.user(), message, parts);
        UUID token;
        try {
            token = UUID.fromString(parts[2]);
        } catch (IllegalArgumentException exception) {
            acknowledge(parts[0], STALE_PANEL);
            return false;
        }
        var claim = panels.claim(action.user(), message, token);
        acknowledge(parts[0], claim.isEmpty() ? STALE_PANEL : "");
        return claim.isPresent() && navigate(action.user(), message, claim.get());
    }

    private boolean reportCard(long actor, long message, String[] parts) {
        if (!parts[2].matches("[0-9a-f-]{36}:[vrbd]")) {
            acknowledge(parts[0], "Карточка устарела. Откройте /admin.");
            return false;
        }
        UUID token;
        try {
            token = UUID.fromString(parts[2].substring(0, 36));
        } catch (IllegalArgumentException ex) {
            acknowledge(parts[0], "Карточка устарела. Откройте /admin.");
            return false;
        }
        var report = reports.card(actor, message, token);
        if (report.isEmpty() || panels.last(actor).filter(panel -> panel.message() > 0).isEmpty()) {
            acknowledge(parts[0], "Откройте жалобы через /admin.");
            return false;
        }
        acknowledge(parts[0], "");
        var selected = report.get();
        String command = switch (parts[2].substring(37)) {
            case "r" -> "report_reject";
            case "b" -> "report_ban_preview";
            case "d" -> "report_delete_preview";
            default -> "report";
        };
        return navigate(actor, message, new Choice(command, Long.toString(selected.id()), selected.chat()));
    }

    private boolean valid(Action action) {
        return telegram.online() && owner.isOwner(action.user()) && action.chat() == action.user()
                && clock.instant().isBefore(action.createdAt().plusSeconds(120));
    }

    private boolean navigate(long actor, long message, Choice choice) {
        long chat = choice.group();
        String command = choice.command();
        String arg = choice.argument();
        if ("close".equals(command)) {
            var markup = panels.publish(actor, message, chat, null, List.of());
            api.call("editMessageReplyMarkup", Map.of("chat_id", actor, "message_id", message, "reply_markup", markup));
            return true;
        }
        if ("select".equals(command)) {
            long selected = parseLong(arg);
            operations.require(actor, selected);
            display(actor, selected, views.screen(selected, "home", ""), "Группа выбрана.");
            return true;
        }
        if (chat == 0 && "groups".equals(command)) {
            display(actor, 0, views.screen(0, "groups", ""), "");
            return true;
        }
        try {
            operations.require(actor, chat);
            switch (command) {
                case "set", "confirm_set" -> applySetting(actor, chat, arg, "confirm_set".equals(command));
                case "input" -> display(actor, chat, views.input(chat, arg), "");
                case "panic_on" -> {
                    operations.panic(actor, chat, true);
                    notifications.send(Key.PANIC_ALERT, "Включён Panic в группе " + data.title(chat) + ".");
                    display(actor, chat, views.screen(chat, "home", ""), "Автоматические санкции приостановлены.");
                }
                case "preview_panic" -> display(actor, chat, panicPreview(chat), "");
                case "confirm_panic" -> {
                    operations.panic(actor, chat, false);
                    display(actor, chat, views.screen(chat, "home", ""), "Защита возобновлена по настройкам группы.");
                }
                case "dry", "confirm_cleanup" -> {
                    boolean live = "confirm_cleanup".equals(command);
                    String status = operations.startCleanup(actor, chat, live, live ? Integer.parseInt(arg) : 0);
                    display(actor, chat, views.screen(chat, "cleanup", ""), status);
                }
                case "preview_cleanup" -> {
                    String limit = operations.cleanupPreview(actor, chat);
                    display(actor, chat, views.confirmation("Исключить удалённые аккаунты из «" + data.title(chat) + "»?\n\n"
                            + data.lastCleanupPreview(chat) + "\n\nБот заново проверит кандидатов. Максимум " + limit + " исключений.",
                            "confirm_cleanup", limit, "cleanup"), "");
                }
                case "preview_ban", "preview_unban" -> display(actor, chat,
                        banPreview(actor, chat, parseLong(arg), command.equals("preview_ban")), "");
                case "confirm_ban", "confirm_unban" -> {
                    boolean ban = "confirm_ban".equals(command);
                    operations.ban(actor, chat, parseLong(arg), ban);
                    display(actor, chat, views.screen(chat, "member", arg), ban ? "Участник заблокирован." : "Блокировка снята.");
                }
                case "allow", "unallow" -> {
                    boolean add = "allow".equals(command);
                    operations.whitelist(actor, chat, parseLong(arg), add);
                    display(actor, chat, views.screen(chat, "member", arg), add ? "Добавлено в whitelist." : "Удалено из whitelist.");
                }
                case "telegram_probe" -> {
                    boolean ok = api.call("getMe", Map.of()).path("id").asLong() > 0;
                    display(actor, chat, views.screen(chat, "diagnostics", ""), "Telegram API " + (ok ? "OK" : "UNKNOWN"));
                }
                case "raid_preview" -> display(actor, chat, views.confirmation("Включить усиление антирейда в «" + data.title(chat) + "»?",
                        "confirm_raid_start", "", "raid"), "");
                case "confirm_raid_start", "raid_stop" -> {
                    operations.manualRaid(actor, chat, "confirm_raid_start".equals(command));
                    display(actor, chat, views.screen(chat, "raid", ""), "");
                }
                case "rule_reaction", "confirm_rule_save" -> {
                    int separator = arg.indexOf('|');
                    long id = parseLong(arg.substring(0, separator));
                    String draft = arg.substring(separator + 1);
                    if ("rule_reaction".equals(command)) requireRuleInput(actor, chat, id, draft);
                    else saveRule(actor, chat, id, PolicyRules.parse(draft));
                }
                case "rule_remove_preview" -> display(actor, chat, views.confirmation("Отключить правило #" + parseLong(arg) + "?",
                        "confirm_rule_remove", arg, "rules"), "");
                case "confirm_rule_remove" -> display(actor, chat, views.screen(chat, "rules", ""), rules.remove(chat, actor, parseLong(arg))
                        ? "Правило отключено." : "Правило уже недоступно.");
                case "report_review", "report_reject", "report_delete_preview", "report_ban_preview", "confirm_report_delete", "confirm_report_ban" ->
                        updateReport(actor, chat, command, parseLong(arg));
                case "reverse_preview" -> {
                    var sanction = sanctions.find(chat, parseLong(arg)).filter(sanctions::reversible).orElseThrow(() -> new OwnerOperations.Rejected("Санкция недоступна."));
                    display(actor, chat, views.confirmation("Снять санкцию #" + sanction.id() + " для ID " + sanction.user()
                            + "? Бот проверит текущее состояние участника.", "confirm_reverse", arg, "sanctions"), "");
                }
                case "confirm_reverse" -> display(actor, chat, views.screen(chat, "sanctions", ""), sanctions.reverse(actor, chat, parseLong(arg)));
                default -> {
                    display(actor, chat, views.screen(chat, command, arg), "");
                    operations.screenVisited(actor, chat, command);
                }
            }
        } catch (OwnerOperations.Rejected exception) {
            return reportFailure(actor, chat, exception.getMessage());
        } catch (IllegalArgumentException exception) {
            return reportFailure(actor, chat, "Операция недоступна или её параметры изменились. Проверьте текущее состояние.");
        } catch (TelegramException exception) {
            return reportFailure(actor, chat, telegramError(exception));
        }
        return true;
    }

    private boolean input(long actor, String raw) {
        int newline = raw.indexOf('\n');
        if (newline != 36) return false;
        UUID revision;
        try {
            revision = UUID.fromString(raw.substring(0, newline));
        } catch (IllegalArgumentException exception) {
            return false;
        }
        var session = panels.consumeInput(actor, revision);
        if (session.isEmpty()) return false;
        long chat = session.get().group();
        String kind = session.get().input();
        String value = raw.substring(newline + 1).strip();
        try {
            operations.require(actor, chat);
            switch (kind) {
                case "member", "ban", "unban" -> {
                    long target = OwnerAccess.parseUserId(value);
                    if (target == 0) throw new OwnerOperations.Rejected("Введите числовой User ID.");
                    View view = "member".equals(kind) ? views.screen(chat, "member", Long.toString(target))
                            : banPreview(actor, chat, target, "ban".equals(kind));
                    display(actor, chat, view, "");
                }
                case "sample" -> display(actor, chat, views.screen(chat, "rules", ""), value);
                default -> {
                    if (kind.startsWith("rule_value:")) {
                        String[] parts = kind.split(":");
                        var type = PolicyRules.Kind.valueOf(parts[2]);
                        if ("?".equals(value)) throw new OwnerOperations.Rejected("Проверьте значение и отправьте его ещё раз.");
                        display(actor, chat, views.ruleActions(parseLong(parts[1]), type, value), "");
                    } else if (kind.startsWith("rule:")) {
                        requireRuleInput(actor, chat, parseLong(kind.substring(5)), value);
                    } else {
                        operations.setting(actor, chat, Key.valueOf(kind), value);
                        display(actor, chat, views.screen(chat, PanelViews.destination(kind), ""), "Настройка применена.");
                    }
                }
            }
        } catch (OwnerOperations.Rejected exception) {
            if (guard.manages(chat)) {
                display(actor, chat, views.input(chat, kind), exception.getMessage());
            }
            return false;
        } catch (TelegramException exception) {
            return reportFailure(actor, chat, telegramError(exception));
        }
        return true;
    }

    private void requireRuleInput(long actor, long chat, long id, String input) {
        PolicyRules.Draft draft;
        try {
            draft = PolicyRules.parse(input);
        } catch (IllegalArgumentException ex) {
            throw new OwnerOperations.Rejected("Проверьте тип, действие и значение. Используйте синтаксис из подсказки.");
        }
        if (draft.reaction().ordinal() >= PolicyRules.Reaction.WARNING.ordinal()) {
            display(actor, chat, views.confirmation("Сохранить правило?\n" + AdvancedViews.kindLabel(draft.kind()) + " · " + draft.value()
                    + "\nДействие при совпадении: " + AdvancedViews.reactionLabel(draft.reaction()), "confirm_rule_save", id + "|" + input, "rules"), "");
        } else {
            saveRule(actor, chat, id, draft);
        }
    }

    private void saveRule(long actor, long chat, long id, PolicyRules.Draft draft) {
        operations.require(actor, chat);
        long saved = rules.save(chat, actor, id, draft);
        if (saved == 0) throw new OwnerOperations.Rejected("Правило уже существует, удалено или достигнут лимит в 100 правил.");
        display(actor, chat, views.screen(chat, "rule", Long.toString(saved)), "Правило сохранено.");
    }

    private void updateReport(long actor, long chat, String command, long id) {
        var report = reports.find(chat, id).orElseThrow(() -> new OwnerOperations.Rejected("Жалоба недоступна."));
        if (!report.open()) throw new OwnerOperations.Rejected("Жалоба уже закрыта.");
        String notice = switch (command) {
            case "report_delete_preview", "report_ban_preview" -> {
                boolean ban = "report_ban_preview".equals(command);
                if (ban) operations.checkBan(actor, chat, report.target(), true);
                display(actor, chat, views.confirmation((ban ? "Заблокировать участника " + report.target() : "Удалить сообщение " + report.message())
                        + " по жалобе #" + id + "?", ban ? "confirm_report_ban" : "confirm_report_delete", Long.toString(id), "reports"), "");
                yield null;
            }
            case "confirm_report_delete" -> reports.delete(actor, report);
            case "confirm_report_ban" -> {
                operations.reportBan(actor, chat, report.target(), id);
                reports.update(actor, chat, id, "RESOLVED");
                yield "Ручная блокировка подтверждена Telegram.";
            }
            case "report_review" -> {
                reports.update(actor, chat, id, "IN_REVIEW");
                yield "Жалоба в работе.";
            }
            default -> {
                reports.update(actor, chat, id, "REJECTED");
                yield "Жалоба отклонена.";
            }
        };
        if (notice != null) display(actor, chat, views.screen(chat, "report", Long.toString(id)), notice);
    }

    private void applySetting(long actor, long chat, String arg, boolean confirm) {
        int separator = arg.indexOf('|');
        Key key = Key.valueOf(arg.substring(0, separator));
        String value = arg.substring(separator + 1);
        if (!confirm && (value.equals("true") && List.of(Key.AUTO_BAN, Key.ADVANCED_ENFORCE, Key.CAPTCHA_TIMEOUT_KICK).contains(key)
                || key == Key.OBSERVATION && value.equals("false"))) {
            String operation = switch (key) {
                case AUTO_BAN -> "Включить автобан для подтверждённого спама";
                case CAPTCHA_TIMEOUT_KICK -> "Исключать новичков, которые не ответили на CAPTCHA вовремя";
                default -> "Включить санкции защиты";
            };
            display(actor, chat, views.confirmation(operation + " в «" + data.title(chat) + "»?", "confirm_set", arg, "protect"), "");
            return;
        }
        operations.setting(actor, chat, key, value);
        String destination = key == Key.BACKUP_ALERT ? "backup" : OwnerOperations.NOTIFICATIONS.contains(key) ? "notifications"
                : key == Key.CLEANUP_SCHEDULE ? "cleanup" : PanelViews.destination(key.name());
        if (destination.equals("members")) destination = "protect";
        display(actor, chat, views.screen(chat, destination, ""), "Настройка применена.");
    }

    private View banPreview(long actor, long chat, long target, boolean ban) {
        operations.checkBan(actor, chat, target, ban);
        return views.confirmation((ban ? "🚫 Заблокировать" : "♻️ Разблокировать") + " участника ID " + target + "\nГруппа «"
                + data.title(chat) + "»\nПричина: ручное решение владельца.", ban ? "confirm_ban" : "confirm_unban",
                Long.toString(target), "members");
    }

    private View panicPreview(long chat) {
        return views.confirmation("Возобновить автоматические санкции в «" + data.title(chat) + "»?",
                "confirm_panic", "", "home");
    }

    private boolean reportFailure(long actor, long chat, String message) {
        try {
            display(actor, guard.manages(chat) ? chat : 0, views.screen(guard.manages(chat) ? chat : 0, "home", ""), message);
        } catch (TelegramException ignored) {
            // A transport failure may prevent the bot from showing the fallback.
        }
        return false;
    }

    private void display(long actor, long group, View view, String notice) {
        if (!owner.isOwner(actor)) throw new OwnerOperations.Rejected("Доступ запрещён.");
        long message = panels.last(actor).map(PanelStore.Panel::message).filter(id -> id > 0)
                .orElseThrow(() -> new OwnerOperations.Rejected("Откройте /admin."));
        var markup = panels.publish(actor, message, group, view.input(), view.keys());
        try {
            api.call("editMessageText", Map.of("chat_id", actor, "message_id", message, "text", panelText(view, notice),
                    "reply_markup", markup, "link_preview_options", Map.of("is_disabled", true)));
        } catch (TelegramException exception) {
            if (!"MESSAGE_NOT_MODIFIED".equals(exception.reason())) throw exception;
        }
    }

    private void sendPanel(long actor, long group, View view) {
        var menu = PanelStore.menu(view.keys());
        long message = api.send(actor, panelText(view, ""), Map.of("reply_markup", menu.markup(), "disable_notification", true,
                "link_preview_options", Map.of("is_disabled", true)));
        panels.activate(actor, message, group, view.input(), menu);
    }

    private void clearPreviousKeyboard(long actor, long message) {
        try {
            api.call("editMessageReplyMarkup", Map.of("chat_id", actor, "message_id", message,
                    "reply_markup", Map.of("inline_keyboard", List.of())));
        } catch (TelegramException ignored) {
            // The new session is already active. The old keyboard can no longer execute actions.
        }
    }

    private static String panelText(View view, String notice) {
        String text = (notice.isEmpty() ? "" : notice + "\n\n") + view.text();
        return text.length() > 3900 ? text.substring(0, 3890) + "…" : text;
    }

    private void acknowledge(String callback, String text) {
        try {
            api.requireTrue("answerCallbackQuery", text.isEmpty() ? Map.of("callback_query_id", callback)
                    : Map.of("callback_query_id", callback, "text", text));
        } catch (TelegramException ignored) {
            // Telegram can reject old callback IDs. The button token is still consumed once.
        }
    }

    private void registerCommands(long actor) {
        if (commandsRegistered) return;
        try {
            api.requireTrue("setMyCommands", Map.of("scope", Map.of("type", "chat", "chat_id", actor),
                    "commands", List.of(Map.of("command", "start", "description", "Открыть панель"),
                            Map.of("command", "admin", "description", "Управление ботом"),
                            Map.of("command", "status", "description", "Статус защиты"),
                            Map.of("command", "help", "description", "Справка"))));
            commandsRegistered = true;
        } catch (TelegramException ignored) {
            // Text commands remain usable if Telegram cannot change the shortcut list.
        }
    }

    private static String telegramError(TelegramException exception) {
        return exception.code() == 429 ? "Telegram просит подождать. Повторите после паузы."
                : "Telegram не подтвердил операцию. Проверьте текущее состояние перед повтором.";
    }

    private static long parseLong(String value) {
        return value.matches("-?[0-9]{1,16}") ? Long.parseLong(value) : 0;
    }
}
