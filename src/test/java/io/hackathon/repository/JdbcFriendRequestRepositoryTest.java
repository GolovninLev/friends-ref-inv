package io.hackathon.repository;

import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Optional;
import java.util.Properties;

import static io.hackathon.model.FriendRequestStatus.ACCEPTED;
import static io.hackathon.model.FriendRequestStatus.PENDING;
import static io.hackathon.model.FriendRequestStatus.REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Интеграционные тесты на настоящей PostgreSQL: перед запуском выполнить
 * {@code docker compose up -d db}, затем {@code mvn test}.
 *
 * <p>По умолчанию используются параметры локальной БД из compose.yaml.
 * Переопределение: TEST_DB_URL, TEST_DB_USERNAME, TEST_DB_PASSWORD.
 * Логин и пароль также учитывают DB_USERNAME и DB_PASSWORD из Compose.
 * Недоступная БД считается ошибкой теста, а не причиной пропуска.
 *
 * <p>Каждый тест получает отдельное соединение и временную таблицу,
 * которая удаляется при закрытии соединения. Постоянные таблицы не изменяются.
 * Эта тестовая схема не заменяет будущую миграцию и проверки внешних ключей.
 */
@DisplayName("JDBC-репозиторий заявок в друзья")
class JdbcFriendRequestRepositoryTest {

    private final FriendRequestRepository repository = new JdbcFriendRequestRepository();
    private Connection connection;

    @BeforeEach
    void setUp() throws SQLException {
        Properties properties = new Properties();
        properties.setProperty("user", env("TEST_DB_USERNAME", env("DB_USERNAME", "postgres")));
        properties.setProperty("password", env("TEST_DB_PASSWORD", env("DB_PASSWORD", "password")));
        properties.setProperty("connectTimeout", "5");
        properties.setProperty("socketTimeout", "10");

        connection = DriverManager.getConnection(
            env("TEST_DB_URL", "jdbc:postgresql://localhost:5432/referral"),
            properties
        );

        // Создаём таблицу до начала транзакции: rollback не должен её удалять.
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                CREATE TEMP TABLE friend_requests (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    sender_id BIGINT NOT NULL,
                    recipient_id BIGINT NOT NULL,
                    status VARCHAR(20) NOT NULL
                        CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED')),
                    CHECK (sender_id <> recipient_id)
                )
                """);
        }
        connection.setAutoCommit(false);
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (connection != null) {
            try {
                connection.rollback();
            } finally {
                connection.close();
            }
        }
    }

    @Test
    @DisplayName("Создание возвращает ID и сохраняет участников и PENDING")
    void createPersistsPendingRequest() throws SQLException {
        long senderId = 3_000_000_001L;
        long recipientId = 4_000_000_002L;

        FriendRequest created = repository.create(connection, senderId, recipientId);

        assertNotNull(created.id());
        assertTrue(created.id() > 0);
        assertEquals(new FriendRequest(created.id(), senderId, recipientId, PENDING), created);
        assertStoredRequest(created.id(), senderId, recipientId, PENDING);
        assertEquals(1, countRequests());
    }

    @Test
    @DisplayName("Разные заявки получают разные ID и сохраняются отдельно")
    void createAssignsDistinctIds() throws SQLException {
        FriendRequest first = repository.create(connection, 1L, 2L);
        FriendRequest second = repository.create(connection, 1L, 3L);

        assertNotEquals(first.id(), second.id());
        assertStoredRequest(first.id(), 1L, 2L, PENDING);
        assertStoredRequest(second.id(), 1L, 3L, PENDING);
        assertEquals(2, countRequests());
    }

    @Test
    @DisplayName("Поиск по ID читает все поля нужной заявки")
    void findByIdReturnsStoredRequest() throws SQLException {
        insertFixture(3L, 4L, PENDING);
        long id = insertFixture(1L, 2L, REJECTED);

        assertEquals(
            Optional.of(new FriendRequest(id, 1L, 2L, REJECTED)),
            repository.findById(connection, id)
        );
    }

    @Test
    @DisplayName("Для отсутствующего ID возвращается пустой Optional")
    void findByIdReturnsEmptyForMissingRequest() throws SQLException {
        insertFixture(1L, 2L, PENDING);

        assertTrue(repository.findById(connection, -1L).isEmpty());
    }

    @ParameterizedTest
    @CsvSource({"1, 2", "2, 1"})
    @DisplayName("Открытая заявка находится при обоих порядках участников")
    void findPendingBetweenFindsBothDirections(long firstUserId, long secondUserId) throws SQLException {
        insertFixture(3L, 4L, PENDING);
        long id = insertFixture(1L, 2L, PENDING);

        assertEquals(
            Optional.of(new FriendRequest(id, 1L, 2L, PENDING)),
            repository.findPendingBetween(connection, firstUserId, secondUserId)
        );
    }

    @ParameterizedTest
    @EnumSource(value = FriendRequestStatus.class, names = {"ACCEPTED", "REJECTED"})
    @DisplayName("Закрытые заявки исключаются из поиска в обоих направлениях")
    void findPendingBetweenExcludesClosedRequests(FriendRequestStatus status) throws SQLException {
        insertFixture(1L, 2L, status);
        insertFixture(2L, 1L, status);
        insertFixture(3L, 4L, PENDING);

        assertTrue(repository.findPendingBetween(connection, 1L, 2L).isEmpty());
        assertTrue(repository.findPendingBetween(connection, 2L, 1L).isEmpty());
    }

    @Test
    @DisplayName("Заявки с другими участниками не попадают в поиск пары")
    void findPendingBetweenExcludesOtherPairs() throws SQLException {
        insertFixture(1L, 3L, PENDING);
        insertFixture(4L, 2L, PENDING);

        assertTrue(repository.findPendingBetween(connection, 1L, 2L).isEmpty());
    }

    @Test
    @DisplayName("Входящие содержат только PENDING нужного получателя")
    void findIncomingPendingFiltersRecipientAndStatus() throws SQLException {
        insertFixture(1L, 2L, PENDING); // Исходящая заявка текущего пользователя.
        insertFixture(3L, 1L, ACCEPTED);
        insertFixture(4L, 1L, REJECTED);
        long firstId = insertFixture(2L, 1L, PENDING);
        insertFixture(5L, 6L, PENDING);
        long secondId = insertFixture(6L, 1L, PENDING);

        assertEquals(
            List.of(
                new FriendRequest(firstId, 2L, 1L, PENDING),
                new FriendRequest(secondId, 6L, 1L, PENDING)
            ),
            repository.findIncomingPending(connection, 1L)
        );
    }

    @Test
    @DisplayName("При отсутствии входящих возвращается пустой список")
    void findIncomingPendingReturnsEmptyList() throws SQLException {
        insertFixture(1L, 2L, PENDING);

        assertEquals(List.of(), repository.findIncomingPending(connection, 1L));
    }

    @ParameterizedTest
    @EnumSource(value = FriendRequestStatus.class, names = {"ACCEPTED", "REJECTED"})
    @DisplayName("Обновление сохраняет решение и не затрагивает соседнюю заявку")
    void updateStatusChangesOnlyTargetRequest(FriendRequestStatus status) throws SQLException {
        long id = insertFixture(1L, 2L, PENDING);
        long otherId = insertFixture(3L, 4L, PENDING);

        repository.updateStatus(connection, id, status);

        assertStoredRequest(id, 1L, 2L, status);
        assertStoredRequest(otherId, 3L, 4L, PENDING);
        assertEquals(2, countRequests());
    }

    @Test
    @DisplayName("Создание использует внешнюю транзакцию и откатывается")
    void createCanBeRolledBack() throws SQLException {
        repository.create(connection, 1L, 2L);
        assertEquals(1, countRequests());

        connection.rollback();

        assertEquals(0, countRequests());
        assertFalse(connection.isClosed());
        assertFalse(connection.getAutoCommit());
    }

    @Test
    @DisplayName("Изменение статуса использует внешнюю транзакцию и откатывается")
    void updateStatusCanBeRolledBack() throws SQLException {
        long id = insertFixture(1L, 2L, PENDING);
        connection.commit(); // Фиксируем только исходные тестовые данные.

        repository.updateStatus(connection, id, ACCEPTED);
        assertStoredRequest(id, 1L, 2L, ACCEPTED);
        connection.rollback();

        assertStoredRequest(id, 1L, 2L, PENDING);
        assertFalse(connection.isClosed());
        assertFalse(connection.getAutoCommit());
    }

    // Данные для поиска вставляем напрямую, независимо от repository.create.
    private long insertFixture(long senderId, long recipientId, FriendRequestStatus status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
            INSERT INTO friend_requests (sender_id, recipient_id, status)
            VALUES (?, ?, ?) RETURNING id
            """)) {
            statement.setLong(1, senderId);
            statement.setLong(2, recipientId);
            statement.setString(3, status.name());
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next());
                return resultSet.getLong("id");
            }
        }
    }

    // Проверяем фактические данные напрямую, независимо от методов чтения репозитория.
    private void assertStoredRequest(long id, long senderId, long recipientId,
                                     FriendRequestStatus status) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "SELECT id, sender_id, recipient_id, status FROM friend_requests WHERE id = ?"
        )) {
            statement.setLong(1, id);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertTrue(resultSet.next(), "Заявка должна быть сохранена в таблице");
                assertEquals(id, resultSet.getLong("id"));
                assertEquals(senderId, resultSet.getLong("sender_id"));
                assertEquals(recipientId, resultSet.getLong("recipient_id"));
                assertEquals(status.name(), resultSet.getString("status"));
                assertFalse(resultSet.next());
            }
        }
    }

    private long countRequests() throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT COUNT(*) FROM friend_requests")) {
            assertTrue(resultSet.next());
            return resultSet.getLong(1);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
