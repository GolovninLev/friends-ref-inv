package io.hackathon.repository;

import io.hackathon.common.exception.HttpException;
import io.hackathon.service.port.UserLookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class JdbcUserRepository implements UserLookup {
    public record RegisteredUser(long id, UUID referralCode) {}
    public record Invitee(long id) {}

    @Override
    public boolean existsById(Connection connection, Long userId) throws SQLException {
        if (userId == null) {
            return false;
        }
        try (var query = connection.prepareStatement("SELECT 1 FROM users WHERE id = ?")) {
            query.setLong(1, userId);
            try (var rows = query.executeQuery()) {
                return rows.next();
            }
        }
    }

    public RegisteredUser register(Connection connection, UUID invitation) throws SQLException {
        Long inviterId = invitation == null ? null : findInviter(connection, invitation);
        try (var insert = connection.prepareStatement(
                "INSERT INTO users (invited_by) VALUES (?) RETURNING id, referral_code")) {
            insert.setObject(1, inviterId, Types.BIGINT);
            try (var rows = insert.executeQuery()) {
                rows.next();
                return new RegisteredUser(rows.getLong("id"), rows.getObject("referral_code", UUID.class));
            }
        }
    }

    private long findInviter(Connection connection, UUID code) throws SQLException {
        try (var query = connection.prepareStatement("SELECT id FROM users WHERE referral_code = ?")) {
            query.setObject(1, code);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw HttpException.badRequest("INVALID_REFERRAL_CODE", "Unknown referral code");
                }
                return rows.getLong("id");
            }
        }
    }

    public UUID referralCode(Connection connection, long userId) throws SQLException {
        try (var query = connection.prepareStatement("SELECT referral_code FROM users WHERE id = ?")) {
            query.setLong(1, userId);
            try (var rows = query.executeQuery()) {
                if (!rows.next()) {
                    throw unknownUser();
                }
                return rows.getObject("referral_code", UUID.class);
            }
        }
    }

    public List<Invitee> invitees(Connection connection, long userId) throws SQLException {
        if (!existsById(connection, userId)) {
            throw unknownUser();
        }
        try (var query = connection.prepareStatement("SELECT id FROM users WHERE invited_by = ? ORDER BY id")) {
            query.setLong(1, userId);
            try (var rows = query.executeQuery()) {
                var users = new ArrayList<Invitee>();
                while (rows.next()) {
                    users.add(new Invitee(rows.getLong("id")));
                }
                return users;
            }
        }
    }

    private static HttpException unknownUser() {
        return HttpException.unauthorized("CURRENT_USER_NOT_FOUND", "Current user does not exist");
    }
}
