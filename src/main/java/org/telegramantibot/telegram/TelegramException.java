package org.telegramantibot.telegram;

public final class TelegramException extends RuntimeException {
    private final int code;
    private final long retryAfter;
    private final String reason;

    public TelegramException(String method, int code, long retryAfter) {
        this(method, code, retryAfter, "");
    }

    TelegramException(String method, int code, long retryAfter, String reason) {
        super(method + " failed (code " + code + ")" + (reason.isEmpty() ? "" : ": " + reason));
        this.code = code;
        this.retryAfter = retryAfter;
        this.reason = reason;
    }

    static String knownReason(String value) {
        String text = value.toLowerCase(java.util.Locale.ROOT);
        if (text.contains("message is not modified")) return "MESSAGE_NOT_MODIFIED";
        if (text.contains("message to edit not found")) return "MESSAGE_TO_EDIT_NOT_FOUND";
        if (text.contains("message to delete not found")) return "MESSAGE_TO_DELETE_NOT_FOUND";
        if (text.contains("message can't be edited") || text.contains("message can not be edited")) return "MESSAGE_CANNOT_EDIT";
        if (text.contains("user is deactivated") || text.contains("input_user_deactivated")) {
            return "ACCOUNT_DEACTIVATED";
        }
        if (text.contains("not enough rights") || text.contains("chat_admin_required")) {
            return "INSUFFICIENT_RIGHTS";
        }
        if (text.contains("user not found") || text.contains("member not found")) {
            return "MEMBER_NOT_FOUND";
        }
        return "";
    }

    public int code() {
        return code;
    }

    public String reason() {
        return reason;
    }

    public long delaySeconds(int attempt) {
        return Math.max(retryAfter, 1L << Math.min(attempt, 8));
    }

    public boolean retryable() {
        return code == 0 || code == 429 || code >= 500;
    }
}
