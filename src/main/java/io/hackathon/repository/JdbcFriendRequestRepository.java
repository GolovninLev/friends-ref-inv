package io.hackathon.repository;

import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * JDBC-реализация {@link FriendRequestRepository}.
 *
 * <p>Соединение получает аргументом и не закрывает его; транзакцией
 * (commit/rollback) управляет вызывающий код / {@code TransactionManager}.
 * Закрываются только собственные {@link PreparedStatement} и {@link ResultSet}.
 */
public class JdbcFriendRequestRepository implements FriendRequestRepository {

    private static final String SQL_FIND_BY_ID =
        "SELECT id, sender_id, recipient_id, status " +
            "FROM friend_requests WHERE id = ?";

    private static final String SQL_FIND_PENDING_BETWEEN =
        "SELECT id, sender_id, recipient_id, status " +
            "FROM friend_requests " +
            "WHERE status = ? AND (" +
            "    (sender_id = ? AND recipient_id = ?) OR " +
            "    (sender_id = ? AND recipient_id = ?)" +
            ")";

    private static final String SQL_FIND_INCOMING_PENDING =
        "SELECT id, sender_id, recipient_id, status " +
            "FROM friend_requests " +
            "WHERE recipient_id = ? AND status = ? " +
            "ORDER BY id";

    private static final String SQL_CREATE =
        "INSERT INTO friend_requests (sender_id, recipient_id, status) " +
            "VALUES (?, ?, ?) " +
            "RETURNING id, sender_id, recipient_id, status";

    private static final String SQL_UPDATE_STATUS =
        "UPDATE friend_requests SET status = ? WHERE id = ?";

    @Override
    public Optional<FriendRequest> findById(Connection connection, Long requestId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_FIND_BY_ID)) {
            statement.setLong(1, requestId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                    ? Optional.of(mapRow(resultSet))
                    : Optional.empty();
            }
        }
    }

    @Override
    public Optional<FriendRequest> findPendingBetween(Connection connection,
                                                      Long firstUserId,
                                                      Long secondUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_FIND_PENDING_BETWEEN)) {
            statement.setString(1, FriendRequestStatus.PENDING.name());
            statement.setLong(2, firstUserId);
            statement.setLong(3, secondUserId);
            statement.setLong(4, secondUserId);
            statement.setLong(5, firstUserId);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next()
                    ? Optional.of(mapRow(resultSet))
                    : Optional.empty();
            }
        }
    }

    @Override
    public List<FriendRequest> findIncomingPending(Connection connection, Long recipientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_FIND_INCOMING_PENDING)) {
            statement.setLong(1, recipientId);
            statement.setString(2, FriendRequestStatus.PENDING.name());
            try (ResultSet resultSet = statement.executeQuery()) {
                List<FriendRequest> result = new ArrayList<>();
                while (resultSet.next()) {
                    result.add(mapRow(resultSet));
                }
                return result;
            }
        }
    }

    @Override
    public FriendRequest create(Connection connection, Long senderId, Long recipientId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_CREATE)) {
            statement.setLong(1, senderId);
            statement.setLong(2, recipientId);
            statement.setString(3, FriendRequestStatus.PENDING.name());
            try (ResultSet resultSet = statement.executeQuery()) {
                resultSet.next();
                return mapRow(resultSet);
            }
        }
    }

    @Override
    public void updateStatus(Connection connection, Long requestId, FriendRequestStatus status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_UPDATE_STATUS)) {
            statement.setString(1, status.name());
            statement.setLong(2, requestId);
            statement.executeUpdate();
        }
    }

    /**
     * Преобразует текущую строку {@link ResultSet} в модель.
     * Перемещение к следующей строке — обязанность вызывающего кода.
     */
    private FriendRequest mapRow(ResultSet resultSet) throws SQLException {
        return new FriendRequest(
            resultSet.getLong("id"),
            resultSet.getLong("sender_id"),
            resultSet.getLong("recipient_id"),
            FriendRequestStatus.valueOf(resultSet.getString("status"))
        );
    }
}
