package io.hackathon.service;

import io.hackathon.common.exception.DatabaseException;
import io.hackathon.database.TransactionManager;
import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;
import io.hackathon.repository.JdbcFriendRequestRepository;
import io.hackathon.service.exception.FriendRequestException;
import io.hackathon.service.exception.FriendRequestException.Reason;
import io.hackathon.service.port.FriendshipGateway;
import io.hackathon.service.port.UserLookup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static io.hackathon.model.FriendRequestStatus.ACCEPTED;
import static io.hackathon.model.FriendRequestStatus.PENDING;
import static io.hackathon.model.FriendRequestStatus.REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Проверки сервиса с настоящими TransactionManager, JDBC-репозиторием и PostgreSQL.
 * Запуск: {@code docker compose up -d db}, затем {@code mvn test}.
 * Параметры подключения: TEST_DB_URL, TEST_DB_USERNAME, TEST_DB_PASSWORD;
 * значения по умолчанию и DB_USERNAME / DB_PASSWORD соответствуют compose.yaml.
 *
 * <p>Пользователи и дружба задаются тестовыми заглушками, пока модули коллег
 * не подключены. Они не заменяют последующие проверки интеграции всей системы.
 *
 * <p>Каждый тест создаёт собственную схему со случайным именем и удаляет её
 * после проверки. Пользователю БД нужны права CREATE SCHEMA. Здесь нельзя
 * использовать TEMP TABLE: сервис сам открывает и закрывает свои соединения,
 * а фиксацию и откат мы проверяем через другое соединение.
 */
@DisplayName("Сервис отправки заявок и чтения входящих")
class FriendRequestServiceTest {

    private static final long CURRENT_USER = 1000L;
    private static final long RECIPIENT = 2000L;
    private static final long THIRD_USER = 3000L;
    private static final long FOURTH_USER = 4000L;
    private static final long UNKNOWN_USER = 9999L;

    private final Set<Long> users = Set.of(CURRENT_USER, RECIPIENT, THIRD_USER, FOURTH_USER);
    private final Set<Set<Long>> friendships = new HashSet<>();
    private final List<Connection> observedConnections = new ArrayList<>();
    private final String schemaName = "friend_requests_test_" + UUID.randomUUID().toString().replace("-", "");

    private Connection inspectionConnection;
    private boolean schemaCreated;
    private SQLException failureAfterInsert;
    private FriendRequestService service;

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
                CREATE TABLE friend_requests (
                    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
                    sender_id BIGINT NOT NULL,
                    recipient_id BIGINT NOT NULL,
                    status VARCHAR(20) NOT NULL
                        CHECK (status IN ('PENDING', 'ACCEPTED', 'REJECTED')),
                    CHECK (sender_id <> recipient_id)
                )
                """);
        }
        dataSource.setCurrentSchema(schemaName);

        UserLookup userLookup = (connection, userId) -> {
            observeTransactionConnection(connection);
            return users.contains(userId);
        };
        FriendshipGateway friendshipGateway = new FriendshipGateway() {
            @Override
            public boolean existsBetween(Connection connection, Long firstUserId,
                                         Long secondUserId) throws SQLException {
                observeTransactionConnection(connection);
                return friendships.contains(Set.of(firstUserId, secondUserId));
            }

            @Override
            public void create(Connection connection, Long firstUserId, Long secondUserId) {
                fail("Отправка и просмотр заявок не должны создавать дружбу");
            }
        };

        service = new FriendRequestService(
            new TransactionManager(dataSource),
            new ObservedRepository(),
            userLookup,
            friendshipGateway
        );
    }

    @AfterEach
    void tearDown() throws SQLException {
        if (inspectionConnection != null) {
            try {
                if (schemaCreated) {
                    try (Statement statement = inspectionConnection.createStatement()) {
                        statement.setQueryTimeout(5);
                        // Удаляем исключительно схему, созданную этим тестом.
                        statement.execute("DROP SCHEMA " + schemaName + " CASCADE");
                    }
                }
            } finally {
                inspectionConnection.close();
            }
        }
    }

    @Test
    @DisplayName("Отправка фиксирует одну PENDING-заявку в общей транзакции")
    void sendCreatesAndCommitsPendingRequestUsingOneConnection() throws SQLException {
        FriendRequest created = service.send(CURRENT_USER, RECIPIENT);

        assertTrue(created.id() > 0);
        assertEquals(new FriendRequest(created.id(), CURRENT_USER, RECIPIENT, PENDING), created);
        // Другое соединение видит результат только после настоящего commit.
        assertEquals(List.of(created), readStoredRequests());
        assertFalse(observedConnections.isEmpty());
        Connection transactionConnection = observedConnections.get(0);
        assertNotEquals(inspectionConnection, transactionConnection);
        for (Connection observed : observedConnections) {
            assertSame(transactionConnection, observed, "Все зависимости должны получить один Connection");
        }
        assertTrue(transactionConnection.isClosed(), "TransactionManager должен закрыть соединение");
        assertTrue(friendships.isEmpty());
    }

    @Test
    @DisplayName("Повторная отправка возвращает тот же ID и не создаёт дубликат")
    void repeatedSendReturnsExistingRequest() throws SQLException {
        FriendRequest first = service.send(CURRENT_USER, RECIPIENT);

        FriendRequest repeated = service.send(CURRENT_USER, RECIPIENT);

        assertEquals(first, repeated);
        assertEquals(List.of(first), readStoredRequests());
    }

    @Test
    @DisplayName("Встречная заявка отклоняется без изменения исходной")
    void sendRejectsReversePendingRequest() throws SQLException {
        insertFixture(RECIPIENT, CURRENT_USER, PENDING);

        assertSendRejected(Reason.REVERSE_REQUEST_EXISTS, CURRENT_USER, RECIPIENT);
    }

    @ParameterizedTest
    @EnumSource(value = FriendRequestStatus.class, names = {"ACCEPTED", "REJECTED"})
    @DisplayName("При отсутствии дружбы закрытая заявка не мешает новой и сохраняется в истории")
    void sendAfterClosedRequestCreatesNewId(FriendRequestStatus oldStatus) throws SQLException {
        long oldId = insertFixture(CURRENT_USER, RECIPIENT, oldStatus);

        FriendRequest created = service.send(CURRENT_USER, RECIPIENT);

        assertNotEquals(oldId, created.id().longValue());
        assertEquals(PENDING, created.status());
        assertEquals(
            List.of(new FriendRequest(oldId, CURRENT_USER, RECIPIENT, oldStatus), created),
            readStoredRequests()
        );
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, UNKNOWN_USER})
    @DisplayName("Неизвестный текущий пользователь не может отправить заявку")
    void sendRejectsUnknownCurrentUser(long currentUserId) throws SQLException {
        insertFixture(THIRD_USER, FOURTH_USER, PENDING);

        assertSendRejected(Reason.CURRENT_USER_NOT_FOUND, currentUserId, RECIPIENT);
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    @DisplayName("Неположительный ID получателя отклоняется")
    void sendRejectsInvalidRecipientId(long recipientId) throws SQLException {
        assertSendRejected(Reason.INVALID_RECIPIENT_ID, CURRENT_USER, recipientId);
    }

    @Test
    @DisplayName("Заявка самому себе отклоняется")
    void sendRejectsSelfRequest() throws SQLException {
        assertSendRejected(Reason.SELF_REQUEST, CURRENT_USER, CURRENT_USER);
    }

    @Test
    @DisplayName("Несуществующий получатель отклоняется")
    void sendRejectsMissingRecipient() throws SQLException {
        assertSendRejected(Reason.RECIPIENT_NOT_FOUND, CURRENT_USER, UNKNOWN_USER);
    }

    @Test
    @DisplayName("Действующая дружба запрещает новую заявку")
    void sendRejectsExistingFriendship() throws SQLException {
        insertFixture(CURRENT_USER, RECIPIENT, ACCEPTED);
        friendships.add(Set.of(CURRENT_USER, RECIPIENT));

        assertSendRejected(Reason.ALREADY_FRIENDS, CURRENT_USER, RECIPIENT);
        assertEquals(Set.of(Set.of(CURRENT_USER, RECIPIENT)), friendships);
    }

    @Test
    @DisplayName("Входящие содержат только собственные PENDING и не изменяют данные")
    void getIncomingPendingReturnsOnlyOwnOpenRequests() throws SQLException {
        insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        insertFixture(RECIPIENT, CURRENT_USER, ACCEPTED);
        insertFixture(THIRD_USER, CURRENT_USER, REJECTED);
        long firstId = insertFixture(THIRD_USER, CURRENT_USER, PENDING);
        insertFixture(RECIPIENT, THIRD_USER, PENDING);
        long secondId = insertFixture(FOURTH_USER, CURRENT_USER, PENDING);
        List<FriendRequest> before = readStoredRequests();

        List<FriendRequest> incoming = service.getIncomingPending(CURRENT_USER);

        assertEquals(
            List.of(
                new FriendRequest(firstId, THIRD_USER, CURRENT_USER, PENDING),
                new FriendRequest(secondId, FOURTH_USER, CURRENT_USER, PENDING)
            ),
            incoming
        );
        assertEquals(before, readStoredRequests());
        assertTrue(friendships.isEmpty());
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("При отсутствии входящих возвращается пустой список")
    void getIncomingPendingReturnsEmptyList() throws SQLException {
        insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        List<FriendRequest> before = readStoredRequests();

        assertEquals(List.of(), service.getIncomingPending(CURRENT_USER));

        assertEquals(before, readStoredRequests());
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L, UNKNOWN_USER})
    @DisplayName("Неизвестный текущий пользователь не может читать входящие")
    void getIncomingPendingRejectsUnknownCurrentUser(long currentUserId) throws SQLException {
        insertFixture(RECIPIENT, CURRENT_USER, PENDING);
        List<FriendRequest> before = readStoredRequests();

        FriendRequestException error = assertThrows(
            FriendRequestException.class,
            () -> service.getIncomingPending(currentUserId)
        );

        assertEquals(Reason.CURRENT_USER_NOT_FOUND, error.getReason());
        assertEquals(before, readStoredRequests());
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("SQL-ошибка после вставки откатывает запись и сохраняет прежние данные")
    void sendRollsBackWhenRepositoryFailsAfterInsert() throws SQLException {
        insertFixture(THIRD_USER, FOURTH_USER, PENDING);
        List<FriendRequest> before = readStoredRequests();
        failureAfterInsert = new SQLException("Тестовая ошибка после INSERT");

        DatabaseException error = assertThrows(
            DatabaseException.class,
            () -> service.send(CURRENT_USER, RECIPIENT)
        );

        assertSame(failureAfterInsert, error.getCause());
        assertEquals(before, readStoredRequests());
        assertTrue(friendships.isEmpty());
        assertSingleTransactionConnectionClosed();
    }

    private void assertSendRejected(Reason reason, long currentUserId, long recipientId) throws SQLException {
        List<FriendRequest> before = readStoredRequests();

        FriendRequestException error = assertThrows(
            FriendRequestException.class,
            () -> service.send(currentUserId, recipientId)
        );

        assertEquals(reason, error.getReason());
        assertEquals(before, readStoredRequests(), "Отказ не должен изменять сохранённые заявки");
        assertSingleTransactionConnectionClosed();
    }

    private void observeTransactionConnection(Connection connection) throws SQLException {
        assertFalse(connection.isClosed());
        assertFalse(connection.getAutoCommit(), "Зависимость должна вызываться внутри транзакции");
        observedConnections.add(connection);
    }

    private void assertSingleTransactionConnectionClosed() throws SQLException {
        assertFalse(observedConnections.isEmpty());
        Connection first = observedConnections.get(0);
        for (Connection observed : observedConnections) {
            assertSame(first, observed);
        }
        assertTrue(first.isClosed());
    }

    // Фикстуры фиксируются отдельным соединением и видны транзакциям сервиса.
    private long insertFixture(long senderId, long recipientId, FriendRequestStatus status) throws SQLException {
        try (PreparedStatement statement = inspectionConnection.prepareStatement("""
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

    // Независимое чтение проверяет результат commit/rollback после закрытия соединения сервиса.
    private List<FriendRequest> readStoredRequests() throws SQLException {
        try (Statement statement = inspectionConnection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                 "SELECT id, sender_id, recipient_id, status FROM friend_requests ORDER BY id"
             )) {
            List<FriendRequest> stored = new ArrayList<>();
            while (resultSet.next()) {
                stored.add(new FriendRequest(
                    resultSet.getLong("id"),
                    resultSet.getLong("sender_id"),
                    resultSet.getLong("recipient_id"),
                    FriendRequestStatus.valueOf(resultSet.getString("status"))
                ));
            }
            return stored;
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** Сохраняет настоящий SQL, добавляя наблюдение за соединением и управляемую ошибку. */
    private class ObservedRepository extends JdbcFriendRequestRepository {
        @Override
        public Optional<FriendRequest> findPendingBetween(Connection connection, Long firstUserId,
                                                         Long secondUserId) throws SQLException {
            observeTransactionConnection(connection);
            return super.findPendingBetween(connection, firstUserId, secondUserId);
        }

        @Override
        public FriendRequest create(Connection connection, Long senderId, Long recipientId) throws SQLException {
            observeTransactionConnection(connection);
            FriendRequest created = super.create(connection, senderId, recipientId);
            if (failureAfterInsert != null) {
                throw failureAfterInsert;
            }
            return created;
        }

        @Override
        public List<FriendRequest> findIncomingPending(Connection connection, Long recipientId) throws SQLException {
            observeTransactionConnection(connection);
            return super.findIncomingPending(connection, recipientId);
        }
    }
}
