package io.hackathon.service;

import io.hackathon.database.TransactionManager;
import io.hackathon.model.FriendRequest;
import io.hackathon.repository.FriendRequestRepository;
import io.hackathon.service.exception.FriendRequestException;
import io.hackathon.service.port.FriendshipGateway;
import io.hackathon.service.port.UserLookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;

/**
 * Бизнес-логика отправки заявки и чтения входящих.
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

    /**
     * Отправляет заявку в друзья. Повторная отправка тем же пользователем
     * возвращает уже существующую открытую заявку (идемпотентно).
     */
    public FriendRequest send(long currentUserId, long recipientId) {
        return transactionManager.execute(connection ->
            sendInTransaction(connection, currentUserId, recipientId));
    }

    /** Возвращает входящие открытые заявки текущего пользователя. */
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

    private FriendRequest sendInTransaction(Connection connection,
                                            long currentUserId,
                                            long recipientId) throws SQLException {
        // 1. Текущий пользователь существует
        if (!userLookup.existsById(connection, currentUserId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.CURRENT_USER_NOT_FOUND,
                "Current user not found: id=" + currentUserId);
        }

        // 2. ID получателя положительный
        if (recipientId <= 0) {
            throw new FriendRequestException(
                FriendRequestException.Reason.INVALID_RECIPIENT_ID,
                "Recipient id must be positive: " + recipientId);
        }

        // 3. Не заявка самому себе
        if (currentUserId == recipientId) {
            throw new FriendRequestException(
                FriendRequestException.Reason.SELF_REQUEST,
                "Cannot send friend request to yourself: id=" + currentUserId);
        }

        // 4. Получатель существует
        if (!userLookup.existsById(connection, recipientId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.RECIPIENT_NOT_FOUND,
                "Recipient not found: id=" + recipientId);
        }

        // 5. Пользователи ещё не друзья
        if (friendshipGateway.existsBetween(connection, currentUserId, recipientId)) {
            throw new FriendRequestException(
                FriendRequestException.Reason.ALREADY_FRIENDS,
                "Users " + currentUserId + " and " + recipientId + " are already friends");
        }

        // 6. Открытая заявка между участниками (в любом направлении)
        Optional<FriendRequest> pending =
            friendRequestRepository.findPendingBetween(connection, currentUserId, recipientId);

        if (pending.isPresent()) {
            FriendRequest existing = pending.get();

            // 7. Отправитель — текущий пользователь: повторная отправка, возвращаем как есть.
            if (existing.senderId() == currentUserId) {
                return existing;
            }

            // 8. Иначе — встречная заявка
            throw new FriendRequestException(
                FriendRequestException.Reason.REVERSE_REQUEST_EXISTS,
                "There is a pending friend request from " + recipientId
                    + " to " + currentUserId);
        }

        // 9. Открытой заявки нет — создаём новую (PENDING присваивает репозиторий)
        return friendRequestRepository.create(connection, currentUserId, recipientId);
    }
}
