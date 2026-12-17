package io.hackathon.repository;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/**
 * JDBC-реализация {@link FriendshipRepository}.
 *
 * <p>Соединение получает аргументом и не закрывает его; транзакцией
 * (commit/rollback) управляет вызывающий код / {@code TransactionManager}.
 * Закрываются только собственные {@link PreparedStatement} и {@link ResultSet}.
 *
 * <p>Пара хранится одной записью с user_id_low &lt; user_id_high,
 * поэтому дубликат связи невозможен в любом направлении.
 */
public class JdbcFriendshipRepository implements FriendshipRepository {

    private static final String SQL_EXISTS_BETWEEN =
        "SELECT 1 FROM friendships " +
            "WHERE user_id_low = ? AND user_id_high = ?";

    private static final String SQL_CREATE =
        "INSERT INTO friendships (user_id_low, user_id_high) " +
            "VALUES (?, ?)";

    private static final String SQL_FIND_FRIENDS =
        "SELECT u.id, u.login " +
            "FROM friendships f " +
            "JOIN users u ON u.id = CASE " +
            "    WHEN f.user_id_low = ? THEN f.user_id_high " +
            "    ELSE f.user_id_low " +
            "END " +
            "WHERE f.user_id_low = ? OR f.user_id_high = ? " +
            "ORDER BY u.id";

    private static final String SQL_DELETE_BETWEEN =
        "DELETE FROM friendships " +
            "WHERE user_id_low = ? AND user_id_high = ?";

    @Override
    public boolean existsBetween(Connection connection, Long firstUserId, Long secondUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_EXISTS_BETWEEN)) {
            statement.setLong(1, Math.min(firstUserId, secondUserId));
            statement.setLong(2, Math.max(firstUserId, secondUserId));
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    @Override
    public void create(Connection connection, Long firstUserId, Long secondUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_CREATE)) {
            statement.setLong(1, Math.min(firstUserId, secondUserId));
            statement.setLong(2, Math.max(firstUserId, secondUserId));
            statement.executeUpdate();
        }
    }

    @Override
    public List<Friend> findFriends(Connection connection, Long userId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_FIND_FRIENDS)) {
            statement.setLong(1, userId);
            statement.setLong(2, userId);
            statement.setLong(3, userId);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<Friend> result = new ArrayList<>();
                while (resultSet.next()) {
                    result.add(new Friend(
                        resultSet.getLong("id"),
                        resultSet.getString("login")
                    ));
                }
                return result;
            }
        }
    }

    @Override
    public boolean deleteBetween(Connection connection, Long firstUserId, Long secondUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_DELETE_BETWEEN)) {
            statement.setLong(1, Math.min(firstUserId, secondUserId));
            statement.setLong(2, Math.max(firstUserId, secondUserId));
            return statement.executeUpdate() > 0;
        }
    }
}
