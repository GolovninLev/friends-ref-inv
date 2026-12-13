package io.hackathon.service.port;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Потребность сервиса заявок в работе с дружбой.
 */
public interface FriendshipGateway {

    boolean existsBetween(Connection connection, Long firstUserId, Long secondUserId) throws SQLException;

    void create(Connection connection, Long firstUserId, Long secondUserId) throws SQLException;
}
