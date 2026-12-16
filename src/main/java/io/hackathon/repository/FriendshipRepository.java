package io.hackathon.repository;

import io.hackathon.service.port.FriendshipGateway;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Потребность модуля дружбы в хранилище.
 * Расширяет {@link FriendshipGateway}: те же операции создания и проверки
 * связи используются сервисом заявок в общей транзакции принятия.
 */
public interface FriendshipRepository extends FriendshipGateway {

    /**
     * ID всех друзей пользователя по обеим сторонам связи,
     * в порядке возрастания ID.
     */
    List<Long> findFriendIds(Connection connection, Long userId) throws SQLException;
    List<Friend> findFriends(Connection connection, Long userId) throws SQLException;
    record Friend(long id, String login) {}

    /**
     * Удаляет связь пары независимо от порядка аргументов.
     * Возвращает true, если запись существовала.
     */
    boolean deleteBetween(Connection connection, Long firstUserId, Long secondUserId) throws SQLException;
}
