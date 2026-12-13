package io.hackathon.service.port;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * Потребность сервиса заявок в проверке существования пользователя.
 */
public interface UserLookup {

    boolean existsById(Connection connection, Long userId) throws SQLException;
}
