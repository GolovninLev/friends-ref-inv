package io.hackathon.repository;

import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;


/**
 * Контракт хранилища заявок в друзья.
 *
 * <p>Все методы принимают {@link Connection} первым аргументом, чтобы
 * репозитории заявок и дружбы могли участвовать в одной транзакции.
 * Завершением транзакции (commit/rollback) управляет {@code TransactionManager};
 * сам репозиторий транзакцией не владеет.
 *
 * <p>Реализация работает поверх SQL и объявляет {@link SQLException}.
 */
public interface FriendRequestRepository {
    /**
     * Находит заявку по её идентификатору.
     *
     * @param connection соединение с БД
     * @param requestId  идентификатор заявки
     * @return заявка, если найдена; иначе {@link Optional#empty()}
     * @throws SQLException при ошибке доступа к БД
     */
    Optional<FriendRequest> findById(Connection connection, Long requestId) throws SQLException;

    /**
     * Ищет открытую ({@link FriendRequestStatus#PENDING}) заявку между двумя
     * пользователями в любом направлении.
     *
     * <p>По отправителю найденной заявки сервис отличает повторную отправку
     * от встречной.
     *
     * @param connection  соединение с БД
     * @param firstUserId  идентификатор одного пользователя
     * @param secondUserId идентификатор другого пользователя
     * @return открытая заявка, если существует; иначе {@link Optional#empty()}
     * @throws SQLException при ошибке доступа к БД
     */
    Optional<FriendRequest> findPendingBetween(Connection connection,
                                               Long firstUserId,
                                               Long secondUserId) throws SQLException;
    /**
     * Возвращает входящие открытые ({@link FriendRequestStatus#PENDING}) заявки
     * для указанного получателя.
     *
     * <p>Если заявок нет — возвращается пустой список (не {@code null}).
     *
     * @param connection  соединение с БД
     * @param recipientId идентификатор получателя
     * @return список входящих PENDING-заявок; возможно пустой
     * @throws SQLException при ошибке доступа к БД
     */
    List<FriendRequest> findIncomingPending(Connection connection, Long recipientId) throws SQLException;

    /**
     * Создаёт новую заявку со статусом {@link FriendRequestStatus#PENDING}
     * и возвращает её с присвоенным идентификатором.
     *
     * @param connection  соединение с БД
     * @param senderId    идентификатор отправителя
     * @param recipientId идентификатор получателя
     * @return сохранённая заявка с присвоенным {@code id} и статусом PENDING
     * @throws SQLException при ошибке доступа к БД
     */
    FriendRequest create(Connection connection, Long senderId, Long recipientId) throws SQLException;

    /**
     * Обновляет статус заявки по её идентификатору.
     *
     * @param connection соединение с БД
     * @param requestId  идентификатор заявки
     * @param status     новый статус
     * @throws SQLException при ошибке доступа к БД
     */
    void updateStatus(Connection connection, Long requestId, FriendRequestStatus status) throws SQLException;
}
