package io.hackathon.service;

import io.hackathon.database.TransactionManager;
import io.hackathon.repository.FriendshipRepository;
import io.hackathon.service.exception.FriendshipException;
import io.hackathon.service.port.UserLookup;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/**
 * Бизнес-правила дружеских связей.
 * Каждый публичный метод выполняется в одной транзакции
 * (управление — {@link TransactionManager}); репозиторий и шлюз
 * пользователей получают один и тот же {@link java.sql.Connection}.
 *
 * <p>Созданием связи при принятии заявки управляет сервис заявок
 * через {@link io.hackathon.service.port.FriendshipGateway};
 * здесь только чтение списка и удаление.
 */
public class FriendshipService {

    private final TransactionManager transactionManager;
    private final FriendshipRepository friendshipRepository;
    private final UserLookup userLookup;

    public FriendshipService(TransactionManager transactionManager,
                             FriendshipRepository friendshipRepository,
                             UserLookup userLookup) {
        this.transactionManager = transactionManager;
        this.friendshipRepository = friendshipRepository;
        this.userLookup = userLookup;
    }

    public List<Long> getFriends(long currentUserId) {
        return transactionManager.execute(connection -> {
            requireCurrentUser(connection, currentUserId);
            return friendshipRepository.findFriendIds(connection, currentUserId);
        });
    }

    public List<FriendshipRepository.Friend> getFriendDetails(long currentUserId) {
        return transactionManager.execute(connection -> {
            requireCurrentUser(connection, currentUserId);
            return friendshipRepository.findFriends(connection, currentUserId);
        });
    }

    /**
     * Удаляет дружбу для обоих участников. Идемпотентно:
     * повторное удаление завершается успешно.
     * Реферальные связи (users.invited_by) не затрагиваются.
     */
    public void removeFriend(long currentUserId, long friendId) {
        transactionManager.execute(connection -> {
            requireCurrentUser(connection, currentUserId);

            if (friendId <= 0) {
                throw new FriendshipException(
                    FriendshipException.Reason.INVALID_FRIEND_ID,
                    "Friend id must be positive: " + friendId);
            }

            if (friendId == currentUserId) {
                throw new FriendshipException(
                    FriendshipException.Reason.SELF_REMOVAL,
                    "Cannot remove yourself from friends: id=" + currentUserId);
            }

            if (!userLookup.existsById(connection, friendId)) {
                throw new FriendshipException(
                    FriendshipException.Reason.FRIEND_NOT_FOUND,
                    "Friend not found: id=" + friendId);
            }

            friendshipRepository.deleteBetween(connection, currentUserId, friendId);
            return null;
        });
    }

    private void requireCurrentUser(Connection connection, long currentUserId)
            throws SQLException {
        if (!userLookup.existsById(connection, currentUserId)) {
            throw new FriendshipException(
                FriendshipException.Reason.CURRENT_USER_NOT_FOUND,
                "Current user not found: id=" + currentUserId);
        }
    }
}
