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
     * Друг пользователя: ID и логин.
     */
    record Friend(long id, String login) {}

    /**
     * Друзья пользователя по обеим сторонам связи,
     * в порядке возрастания ID.
     */
    List<Friend> findFriends(Connection connection, Long userId) throws SQLException;

    /**
     * Удаляет связь пары независимо от порядка аргументов.
     * Возвращает true, если запись существовала.
     */
    boolean deleteBetween(Connection connection, Long firstUserId, Long secondUserId) throws SQLException;
}
