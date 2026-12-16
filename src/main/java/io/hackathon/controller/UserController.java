package io.hackathon.controller;

import com.fasterxml.jackson.databind.JsonNode;
import io.hackathon.common.exception.HttpException;
import io.hackathon.common.http.CurrentUserIdProvider;
import io.hackathon.common.http.RequestBodyReader;
import io.hackathon.database.TransactionManager;
import io.hackathon.repository.JdbcUserRepository;
import io.hackathon.server.HttpResponse;
import io.hackathon.server.Router;

import java.util.Map;
import java.util.UUID;

public final class UserController {
    private final TransactionManager transactions;
    private final JdbcUserRepository users;

    public UserController(TransactionManager transactions, JdbcUserRepository users) {
        this.transactions = transactions;
        this.users = users;
    }

    public void registerRoutes(Router router) {
        router.addRoute("POST", "/users", (exchange, match) -> {
            var body = RequestBodyReader.readJson(exchange, JsonNode.class);
            if (!body.isObject() || !body.has("login") || !body.get("login").isTextual()) {
                throw HttpException.badRequest("LOGIN_REQUIRED", "login must be a non-empty string");
            }
            String login = body.get("login").textValue().trim();
            if (login.isEmpty() || login.length() > 100) throw HttpException.badRequest("INVALID_LOGIN", "login length must be 1..100");
            UUID invitation = readInvitation(body);
            var user = transactions.execute(connection -> users.register(connection, login, invitation));
            HttpResponse.sendJson(exchange, 201, user);
        });
        router.addRoute("GET", "/users/me/referral-code", (exchange, match) -> {
            long id = CurrentUserIdProvider.requireCurrentUserId(exchange);
            var code = transactions.execute(connection -> users.referralCode(connection, id));
            HttpResponse.sendOk(exchange, Map.of("referralCode", code));
        });
        router.addRoute("GET", "/users/me/invitees", (exchange, match) -> {
            long id = CurrentUserIdProvider.requireCurrentUserId(exchange);
            var invitees = transactions.execute(connection -> users.invitees(connection, id));
            HttpResponse.sendOk(exchange, Map.of("invitees", invitees, "totalCount", invitees.size()));
        });
    }

    private static UUID readInvitation(JsonNode body) {
        if (body.isObject() && !body.has("referralCode")) return null;
        if (!body.isObject() || body.size() != 2 || !body.has("login") || !body.has("referralCode")) throw HttpException.badRequest("INVALID_REQUEST_BODY", "Expected login and optional referralCode");
        String value = body.get("referralCode").textValue();
        if (value != null) {
            try {
                UUID code = UUID.fromString(value);
                if (code.toString().equalsIgnoreCase(value)) {
                    return code;
                }
            } catch (IllegalArgumentException ignored) {
                // Report malformed and non-canonical input through the same API error.
            }
        }
        throw HttpException.badRequest("INVALID_REFERRAL_CODE", "Expected a UUID referral code");
    }
}
