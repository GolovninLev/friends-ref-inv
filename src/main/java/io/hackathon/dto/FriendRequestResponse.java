package io.hackathon.dto;

import io.hackathon.model.FriendRequest;

import java.util.Locale;

/**
 * Ответ API по заявке. Статус отдаём в нижнем регистре: pending / accepted / rejected.
 */
public record FriendRequestResponse(
    Long id,
    Long senderId,
    Long recipientId,
    String status
) {

    public static FriendRequestResponse from(FriendRequest request) {
        return new FriendRequestResponse(
            request.id(),
            request.senderId(),
            request.recipientId(),
            request.status().name().toLowerCase(Locale.ROOT)
        );
    }
}
