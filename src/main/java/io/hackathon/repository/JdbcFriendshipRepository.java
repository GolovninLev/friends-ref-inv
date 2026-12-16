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

    private static final String SQL_FIND_FRIEND_IDS =
        "SELECT user_id_high AS friend_id FROM friendships WHERE user_id_low = ? " +
            "UNION " +
            "SELECT user_id_low AS friend_id FROM friendships WHERE user_id_high = ? " +
            "ORDER BY friend_id";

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
    public List<Long> findFriendIds(Connection connection, Long userId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_FIND_FRIEND_IDS)) {
            statement.setLong(1, userId);
            statement.setLong(2, userId);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<Long> result = new ArrayList<>();
                while (resultSet.next()) {
                    result.add(resultSet.getLong("friend_id"));
                }
                return result;
            }
        }
    }

    @Override
    public List<Friend> findFriends(Connection connection, Long userId) throws SQLException {
        String sql = "SELECT u.id, u.login FROM users u JOIN (SELECT user_id_high id FROM friendships WHERE user_id_low = ? UNION SELECT user_id_low id FROM friendships WHERE user_id_high = ?) f ON f.id = u.id ORDER BY u.id";
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, userId); statement.setLong(2, userId);
            try (ResultSet rs = statement.executeQuery()) {
                List<Friend> result = new ArrayList<>();
                while (rs.next()) result.add(new Friend(rs.getLong("id"), rs.getString("login")));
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
