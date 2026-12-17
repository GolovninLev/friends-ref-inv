package io.hackathon.service;

import io.hackathon.common.exception.DatabaseException;
import io.hackathon.database.TransactionManager;
import io.hackathon.repository.FriendshipRepository.Friend;
import io.hackathon.repository.JdbcFriendshipRepository;
import io.hackathon.service.exception.FriendshipException;
import io.hackathon.service.exception.FriendshipException.Reason;
import io.hackathon.service.port.UserLookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Проверки сервиса дружбы с настоящими TransactionManager, JDBC-репозиторием
 * и PostgreSQL. Запуск: {@code docker compose up -d db}, затем {@code mvn test}.
 * Параметры подключения: TEST_DB_URL, TEST_DB_USERNAME, TEST_DB_PASSWORD;
 * значения по умолчанию и DB_USERNAME / DB_PASSWORD соответствуют compose.yaml.
 *
 * <p>Существование пользователей проверяется заглушкой UserLookup, а таблица
 * users с логинами нужна запросу списка друзей. Обе таблицы создаются
 * в отдельной тестовой схеме без внешних ключей: контракт хранения модуля
 * пользователей здесь не проверяется. Каждый тест удаляет свою схему после
 * проверки. Пользователю БД нужны права CREATE SCHEMA.
 */
@DisplayName("Сервис дружеских связей")
class FriendshipServiceTest {

    private static final long CURRENT_USER = 1000L;
    private static final long FRIEND = 2000L;
    private static final long THIRD_USER = 3000L;
    private static final long UNKNOWN_USER = 9999L;

    private static final Friend FRIEND_DETAILS = new Friend(FRIEND, "user2000");
    private static final Friend THIRD_DETAILS = new Friend(THIRD_USER, "user3000");
    private static final Friend CURRENT_DETAILS = new Friend(CURRENT_USER, "user1000");

    private final Set<Long> users = Set.of(CURRENT_USER, FRIEND, THIRD_USER);
    private final String schemaName = "friendships_test_" + UUID.randomUUID().toString().replace("-", "");

    private Connection inspectionConnection;
    private boolean schemaCreated;
    private TransactionManager transactionManager;
    private JdbcFriendshipRepository friendshipRepository;
    private FriendshipService service;

    @BeforeEach
    void setUp() throws SQLException {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setURL(env("TEST_DB_URL", "jdbc:postgresql://localhost:5432/referral"));
        dataSource.setUser(env("TEST_DB_USERNAME", env("DB_USERNAME", "postgres")));
        dataSource.setPassword(env("TEST_DB_PASSWORD", env("DB_PASSWORD", "password")));
        dataSource.setConnectTimeout(5);
        dataSource.setSocketTimeout(10);

        inspectionConnection = dataSource.getConnection();
        try (Statement statement = inspectionConnection.createStatement()) {
            // schemaName состоит только из фиксированного префикса и UUID без дефисов.
            statement.execute("CREATE SCHEMA " + schemaName);
            schemaCreated = true;
        }
        inspectionConnection.setSchema(schemaName);
        try (Statement statement = inspectionConnection.createStatement()) {
            statement.execute("""
                CREATE TABLE users (
                    id BIGINT PRIMARY KEY,
                    login VARCHAR(100) NOT NULL
                )
                """);
            statement.execute("""
                INSERT INTO users (id, login) VALUES
                    (1000, 'user1000'),
                    (2000, 'user2000'),
                    (3000, 'user3000')
                """);
            statement.execute("""
                CREATE TABLE friendships (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    user_id_low BIGINT NOT NULL,
                    user_id_high BIGINT NOT NULL,
                    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                    CHECK (user_id_low < user_id_high),
                    UNIQUE (user_id_low, user_id_high)
                )
                """);
        }
        dataSource.setCurrentSchema(schemaName);

        UserLookup userLookup = (connection, userId) -> users.contains(userId);
        friendshipRepository = new JdbcFriendshipRepository();
        transactionManager = new TransactionManager(dataSource);
        service = new FriendshipService(transactionManager, friendshipRepository, userLookup);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (inspectionConnection != null) {
            try (Statement statement = inspectionConnection.createStatement()) {
                if (schemaCreated) {
                    statement.execute("DROP SCHEMA " + schemaName + " CASCADE");
                }
            } finally {
                inspectionConnection.close();
            }
        }
    }

    @Test
    @DisplayName("Список друзей пуст, если связей нет")
    void getFriendsEmpty() {
        assertEquals(List.of(), service.getFriends(CURRENT_USER));
    }

    @Test
    @DisplayName("Дружба видна с обеих сторон ровно по одному разу, с логинами")
    void getFriendsBothSides() {
        seedFriendship(FRIEND, CURRENT_USER);
        seedFriendship(CURRENT_USER, THIRD_USER);

        assertEquals(List.of(FRIEND_DETAILS, THIRD_DETAILS), service.getFriends(CURRENT_USER));
        assertEquals(List.of(CURRENT_DETAILS), service.getFriends(FRIEND));
        assertEquals(List.of(CURRENT_DETAILS), service.getFriends(THIRD_USER));
    }

    @Test
    @DisplayName("Повторный запрос списка возвращает те же данные")
    void getFriendsRepeatable() {
        seedFriendship(CURRENT_USER, FRIEND);

        assertEquals(service.getFriends(CURRENT_USER), service.getFriends(CURRENT_USER));
    }

    @Test
    @DisplayName("Несуществующий пользователь не получает список друзей")
    void getFriendsUnknownUser() {
        FriendshipException exception = assertThrows(FriendshipException.class,
            () -> service.getFriends(UNKNOWN_USER));
        assertEquals(Reason.CURRENT_USER_NOT_FOUND, exception.getReason());
    }

    @Test
    @DisplayName("Удаление разрывает связь у обоих участников")
    void removeFriendBothSides() {
        seedFriendship(CURRENT_USER, FRIEND);

        service.removeFriend(FRIEND, CURRENT_USER);

        assertEquals(List.of(), service.getFriends(CURRENT_USER));
        assertEquals(List.of(), service.getFriends(FRIEND));
    }

    @Test
    @DisplayName("Повторное удаление завершается успешно")
    void removeFriendIdempotent() {
        seedFriendship(CURRENT_USER, FRIEND);

        service.removeFriend(CURRENT_USER, FRIEND);
        service.removeFriend(CURRENT_USER, FRIEND);
        service.removeFriend(FRIEND, CURRENT_USER);

        assertEquals(List.of(), service.getFriends(CURRENT_USER));
    }

    @Test
    @DisplayName("Удаление несуществующей связи не является ошибкой")
    void removeFriendWithoutFriendship() {
        service.removeFriend(CURRENT_USER, FRIEND);
    }

    @Test
    @DisplayName("Нельзя удалить себя из друзей")
    void removeFriendSelf() {
        FriendshipException exception = assertThrows(FriendshipException.class,
            () -> service.removeFriend(CURRENT_USER, CURRENT_USER));
        assertEquals(Reason.SELF_REMOVAL, exception.getReason());
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    @DisplayName("Неположительный ID друга отклоняется")
    void removeFriendNonPositiveId(long friendId) {
        FriendshipException exception = assertThrows(FriendshipException.class,
            () -> service.removeFriend(CURRENT_USER, friendId));
        assertEquals(Reason.INVALID_FRIEND_ID, exception.getReason());
    }

    @Test
    @DisplayName("Нельзя удалить несуществующего пользователя")
    void removeFriendUnknownFriend() {
        FriendshipException exception = assertThrows(FriendshipException.class,
            () -> service.removeFriend(CURRENT_USER, UNKNOWN_USER));
        assertEquals(Reason.FRIEND_NOT_FOUND, exception.getReason());
    }

    @Test
    @DisplayName("Удаление от имени несуществующего пользователя отклоняется")
    void removeFriendUnknownCurrentUser() {
        FriendshipException exception = assertThrows(FriendshipException.class,
            () -> service.removeFriend(UNKNOWN_USER, FRIEND));
        assertEquals(Reason.CURRENT_USER_NOT_FOUND, exception.getReason());
    }

    @Test
    @DisplayName("Дубликат пары запрещён ограничением уникальности")
    void duplicatePairRejected() {
        seedFriendship(CURRENT_USER, FRIEND);

        assertThrows(DatabaseException.class,
            () -> seedFriendship(FRIEND, CURRENT_USER));
    }

    private void seedFriendship(long firstUserId, long secondUserId) {
        transactionManager.execute(connection -> {
            friendshipRepository.create(connection, firstUserId, secondUserId);
            return null;
        });
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
