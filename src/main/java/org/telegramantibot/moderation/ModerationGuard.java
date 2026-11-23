package org.telegramantibot.moderation;

import java.util.Map;
import org.springframework.stereotype.Component;
import org.telegramantibot.admin.OwnerAccess;
import org.telegramantibot.admin.AdminPreferences;
import org.telegramantibot.admin.AdminPreferences.Key;
import org.telegramantibot.config.CleanupSettings;
import org.telegramantibot.config.ModerationSettings;
import org.telegramantibot.config.TelegramSettings;
import org.telegramantibot.storage.ChatSettings;
import org.telegramantibot.storage.MemberStore;
import org.telegramantibot.storage.SettingsRepository;
import org.telegramantibot.telegram.BotApi;
import org.telegramantibot.telegram.BotApi.Member;
import org.telegramantibot.telegram.PollingHealth;
import org.telegramantibot.telegram.TelegramException;

@Component
public class ModerationGuard {
    private final ModerationSettings settings;
    private final CleanupSettings cleanupSettings;
    private final TelegramSettings telegram;
    private final SettingsRepository chats;
    private final MemberStore members;
    private final BotApi api;
    private final OwnerAccess owner;
    private final PollingHealth health;
    private final AdminPreferences preferences;
    private volatile long botId;

    public ModerationGuard(ModerationSettings settings, CleanupSettings cleanupSettings, TelegramSettings telegram,
                           SettingsRepository chats, MemberStore members, BotApi api, OwnerAccess owner,
                           PollingHealth health, AdminPreferences preferences) {
        this.settings = settings;
        this.cleanupSettings = cleanupSettings;
        this.telegram = telegram;
        this.chats = chats;
        this.members = members;
        this.api = api;
        this.owner = owner;
        this.health = health;
        this.preferences = preferences;
    }

    public boolean enabled(long chat) {
        return settings.enabled() && inScope(chat) && settings.chatIds().contains(chat) && owner.ownerId() > 0;
    }

    public boolean captchaEnabled(long chat) {
        return enabled(chat) && preferences.flag(chat, Key.CAPTCHA, settings.captchaEnabled());
    }

    public boolean spamEnabled(long chat) {
        return enabled(chat) && preferences.flag(chat, Key.SPAM, settings.spamRestrictions());
    }

    public boolean spamBanEnabled(long chat) {
        return spamEnabled(chat) && preferences.flag(chat, Key.AUTO_BAN, settings.spamBans());
    }

    public boolean observation(long chat) {
        return !enabled(chat) || preferences.flag(chat, Key.OBSERVATION, false);
    }

    public int captchaSeconds(long chat) {
        return preferences.number(chat, Key.CAPTCHA_SECONDS, settings.captchaSeconds());
    }

    public boolean captchaTimeoutKickEnabled(long chat) {
        return captchaEnabled(chat) && preferences.flag(chat, Key.CAPTCHA_TIMEOUT_KICK, false);
    }

    public boolean cleanupEnabled(long chat) {
        var selected = cleanupSettings.liveChatIds();
        return inScope(chat) && selected.contains(chat) && owner.ownerId() > 0;
    }

    private boolean inScope(long chat) {
        return telegram.online() && chat < 0 && telegram.chatIds().contains(chat);
    }

    public boolean manages(long chat) {
        return inScope(chat);
    }

    public boolean panic(long chat) {
        return chats.findById(chat).map(ChatSettings::panic).orElse(false);
    }

    public boolean automatic(long chat, long user) {
        return !observation(chat) && permitsAutomaticAction(chat, user);
    }

    public boolean automaticCleanup(long chat, long user) {
        return cleanupEnabled(chat) && permitsAutomaticAction(chat, user) && telegramAvailable();
    }

    public boolean telegramAvailable() {
        return health.available();
    }

    private boolean permitsAutomaticAction(long chat, long user) {
        return owner.ownerId() > 0 && !trusted(chat, user) && !panic(chat);
    }

    public boolean trusted(long chat, long user) {
        return owner.isOwner(user) || members.whitelisted(chat, user);
    }

    public boolean protectedTarget(Member member) {
        return member.admin() || member.bot();
    }

    public boolean trustedJoin(long chat, long user) {
        return captchaEnabled(chat) && !observation(chat) && !panic(chat) && trusted(chat, user);
    }

    public boolean canRestrict(long chat) {
        Member self = api.member(chat, botId());
        return self.admin() && (self.canRestrict() || "creator".equals(self.status()));
    }

    public boolean canInvite(long chat) {
        Member self = api.member(chat, botId());
        return self.admin() && (self.canInvite() || "creator".equals(self.status()));
    }

    public boolean canDelete(long chat) {
        long self = botId();
        var result = api.call("getChatMember", BotApi.target(chat, self));
        var member = Member.from(result);
        return result.path("user").path("id").asLong() == self && member.admin()
                && ("creator".equals(member.status()) || result.path("can_delete_messages").asBoolean());
    }

    public long botId() {
        if (botId == 0) {
            botId = api.call("getMe", Map.of()).path("id").asLong();
            if (botId <= 0) {
                throw new TelegramException("getMe", 0, 0);
            }
        }
        return botId;
    }

    public String botUsername() {
        return api.call("getMe", Map.of()).path("username").asText();
    }
}
