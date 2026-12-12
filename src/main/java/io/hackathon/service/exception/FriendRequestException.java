package io.hackathon.service.exception;

/**
 * Бизнес-ошибка сервиса заявок в друзья.
 */
public class FriendRequestException extends RuntimeException {

    public enum Reason {
        CURRENT_USER_NOT_FOUND,
        INVALID_RECIPIENT_ID,
        SELF_REQUEST,
        RECIPIENT_NOT_FOUND,
        ALREADY_FRIENDS,
        REVERSE_REQUEST_EXISTS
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
