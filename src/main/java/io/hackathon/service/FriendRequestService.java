package io.hackathon.service;

import io.hackathon.database.TransactionManager;
import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;
import io.hackathon.repository.FriendRequestRepository;
import io.hackathon.service.exception.FriendRequestException;
import io.hackathon.service.port.FriendshipGateway;
import io.hackathon.service.port.UserLookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * Бизнес-правила заявок в друзья.
 * Каждый публичный метод выполняется в одной транзакции
 * (управление — {@link TransactionManager}); репозиторий и шлюзы
 * получают один и тот же {@link Connection}.
 */
public class FriendRequestService {

    private final TransactionManager transactionManager;
    private final FriendRequestRepository friendRequestRepository;
    private final UserLookup userLookup;
    private final FriendshipGateway friendshipGateway;

    public FriendRequestService(TransactionManager transactionManager,
                                FriendRequestRepository friendRequestRepository,
                                UserLookup userLookup,
                                FriendshipGateway friendshipGateway) {
        this.transactionManager = transactionManager;
        this.friendRequestRepository = friendRequestRepository;
        this.userLookup = userLookup;
        this.friendshipGateway = friendshipGateway;
    }

    // ---------------------------------------------------------------
    // Отправка и входящие
    // ---------------------------------------------------------------

    public FriendRequest send(long currentUserId, long recipientId) {
        return transactionManager.execute(connection ->
            sendInTransaction(connection, currentUserId, recipientId));
    }

    public List<FriendRequest> getIncomingPending(long currentUserId) {
        return transactionManager.execute(connection -> {
            if (!userLookup.existsById(connection, currentUserId)) {
                throw new FriendRequestException(
                    FriendRequestException.Reason.CURRENT_USER_NOT_FOUND,
                    "Current user not found: id=" + currentUserId);
            }
            return friendRequestRepository.findIncomingPending(connection, currentUserId);
        });
    }

    // ---------------------------------------------------------------
    // Принятие / отклонение
    // ---------------------------------------------------------------

    public FriendRequest accept(long currentUserId, long requestId) {
        return transactionManager.execute(connection ->
            decideInTransaction(connection, currentUserId, requestId, FriendRequestStatus.ACCEPTED));
    }

    public FriendRequest reject(long currentUserId, long requestId) {
        return transactionManager.execute(connection ->
            decideInTransaction(connection, currentUserId, requestId, FriendRequestStatus.REJECTED));
    }

    /**
     * Общая логика принятия и отклонения заявки.
     *
     * @param targetStatus желаемый статус: {@link FriendRequestStatus#ACCEPTED}
     *                     или {@link FriendRequestStatus#REJECTED}
     */
    private FriendRequest decideInTransaction(Connection connection,
                                              long currentUserId,
                                              long requestId,
                                              FriendRequestStatus targetStatus) throws SQLException {
        // 1. Текущий пользователь существует
        if (!userLookup.existsById(connection, currentUserId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.CURRENT_USER_NOT_FOUND,
                "Current user not found: id=" + currentUserId);
        }

        // 2. ID заявки положительный
        if (requestId <= 0) {
            throw new FriendRequestException(
                FriendRequestException.Reason.INVALID_REQUEST_ID,
                "Request id must be positive: " + requestId);
        }

        // 3. Заявка существует
        FriendRequest request = friendRequestRepository.findById(connection, requestId)
            .orElseThrow(() -> new FriendRequestException(
                FriendRequestException.Reason.REQUEST_NOT_FOUND,
                "Friend request not found: id=" + requestId));

        // 4. Действует именно получатель.
        //    Проверяем ДО обработки повторного решения, иначе посторонний
        //    пользователь сможет «повторить» чужое действие.
        if (request.recipientId() != currentUserId) {
            throw new FriendRequestException(
                FriendRequestException.Reason.NOT_REQUEST_RECIPIENT,
                "User " + currentUserId + " is not the recipient of request " + requestId);
        }

        // 5-7. Обработка состояния
        FriendRequestStatus currentStatus = request.status();

        if (currentStatus == FriendRequestStatus.PENDING) {
            // 6. Переход из PENDING: обновляем статус
            friendRequestRepository.updateStatus(connection, requestId, targetStatus);

            // 7. Только при новом принятии создаём дружбу.
            //    Ошибка friendshipGateway.create выйдет из callback,
            //    TransactionManager откатит и updateStatus.
            if (targetStatus == FriendRequestStatus.ACCEPTED) {
                friendshipGateway.create(connection, request.senderId(), request.recipientId());
            }

            // 8. Возвращаем новый неизменяемый объект с обновлённым статусом
            return new FriendRequest(
                request.id(),
                request.senderId(),
                request.recipientId(),
                targetStatus);
        }

        // Повторные решения по уже закрытой заявке
        if (currentStatus == targetStatus) {
            // ACCEPTED + accept или REJECTED + reject — идемпотентно возвращаем как есть.
            // Здесь НЕЛЬЗЯ проверять/создавать дружбу: повторное принятие
            // не должно восстанавливать уже удалённую дружбу.
            return request;
        }

        // ACCEPTED + reject или REJECTED + accept — конфликт решения
        throw new FriendRequestException(
            FriendRequestException.Reason.DECISION_CONFLICT,
            "Request " + requestId + " is already " + currentStatus
                + ", cannot change decision to " + targetStatus);
    }

    // ---------------------------------------------------------------
    // Отправка (приватная часть)
    // ---------------------------------------------------------------

    private FriendRequest sendInTransaction(Connection connection,
                                            long currentUserId,
                                            long recipientId) throws SQLException {
        if (!userLookup.existsById(connection, currentUserId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.CURRENT_USER_NOT_FOUND,
                "Current user not found: id=" + currentUserId);
        }

        if (recipientId <= 0) {
            throw new FriendRequestException(
                FriendRequestException.Reason.INVALID_RECIPIENT_ID,
                "Recipient id must be positive: " + recipientId);
        }

        if (currentUserId == recipientId) {
            throw new FriendRequestException(
                FriendRequestException.Reason.SELF_REQUEST,
                "Cannot send friend request to yourself: id=" + currentUserId);
        }

        if (!userLookup.existsById(connection, recipientId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.RECIPIENT_NOT_FOUND,
                "Recipient not found: id=" + recipientId);
        }

        if (friendshipGateway.existsBetween(connection, currentUserId, recipientId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.ALREADY_FRIENDS,
                "Users " + currentUserId + " and " + recipientId + " are already friends");
        }

        Optional<FriendRequest> pending =
            friendRequestRepository.findPendingBetween(connection, currentUserId, recipientId);

        if (pending.isPresent()) {
            FriendRequest existing = pending.get();

            if (existing.senderId() == currentUserId) {
                return existing;
            }

            throw new FriendRequestException(
                FriendRequestException.Reason.REVERSE_REQUEST_EXISTS,
                "There is a pending friend request from " + recipientId
                    + " to " + currentUserId);
        }

        return friendRequestRepository.create(connection, currentUserId, recipientId);
    }
}
