package io.hackathon.service.exception;

/**
 * Бизнес-ошибка сервиса заявок в друзья.
 * HTTP-коды сюда не входят: сопоставление причин с ответами — задача API-слоя.
 */
public class FriendRequestException extends RuntimeException {

    public enum Reason {
        CURRENT_USER_NOT_FOUND,
        INVALID_RECIPIENT_ID,
        SELF_REQUEST,
        RECIPIENT_NOT_FOUND,
        ALREADY_FRIENDS,
        REVERSE_REQUEST_EXISTS,
        INVALID_REQUEST_ID,
        REQUEST_NOT_FOUND,
        NOT_REQUEST_RECIPIENT,
        DECISION_CONFLICT
    }

    private final Reason reason;

    public FriendRequestException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason getReason() {
        return reason;
    }
}
