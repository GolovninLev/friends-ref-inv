package io.hackathon.service.exception;

/**
 * Бизнес-ошибка сервиса дружеских связей.
 * HTTP-коды сюда не входят: сопоставление причин с ответами — задача API-слоя.
 */
public class FriendshipException extends RuntimeException {

    public enum Reason {
        CURRENT_USER_NOT_FOUND,
        INVALID_FRIEND_ID,
        SELF_REMOVAL,
        FRIEND_NOT_FOUND
    }

    private final Reason reason;

    public FriendshipException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
