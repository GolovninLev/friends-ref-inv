package io.hackathon.dto;

/**
 * Тело POST /friend-requests.
 * {@code Long} (а не {@code long}) — чтобы отличить отсутствующее поле
 * (или {@code null}) от числового значения и вернуть 400 RECIPIENT_ID_REQUIRED.
 */
public record SendFriendRequestRequest(Long recipientId) {
}
