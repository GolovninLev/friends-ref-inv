package io.hackathon.common.http;

import com.sun.net.httpserver.HttpExchange;
import io.hackathon.common.exception.HttpException;

public final class CurrentUserIdProvider {

    private static final String USER_ID_HEADER = "X-User-Id";

    private CurrentUserIdProvider() {
    }

    public static Long requireCurrentUserId(
            HttpExchange exchange
    ) {
        String userId = exchange.getRequestHeaders()
                .getFirst(USER_ID_HEADER);

        if (userId == null || userId.isBlank()) {
            throw HttpException.unauthorized(
                    "USER_ID_REQUIRED",
                    "X-User-Id header is required"
            );
        }

        try {
            return Long.parseLong(userId.trim());
        } catch (NumberFormatException e) {
            throw HttpException.unauthorized(
                    "USER_ID_REQUIRED",
                    "X-User-Id header is required"
            );
        }
    }
}