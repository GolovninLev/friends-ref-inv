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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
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
 * <p>Пользователи заданы заглушкой, а тестовый шлюз дружбы пишет в отдельную
 * таблицу этой же тестовой схемы. Так проверяется настоящая общая транзакция,
 * но это не заменяет последующую интеграцию с модулями коллег и их миграциями.
 *
 * <p>Каждый тест создаёт собственную схему со случайным именем и удаляет её
 * после проверки. Пользователю БД нужны права CREATE SCHEMA. Здесь нельзя
 * использовать TEMP TABLE: сервис сам открывает и закрывает свои соединения,
 * а фиксацию и откат мы проверяем через другое соединение.
 */
@DisplayName("Сервис заявок в друзья")
class FriendRequestServiceTest {

    private static final long CURRENT_USER = 1000L;
    private static final long RECIPIENT = 2000L;
    private static final long THIRD_USER = 3000L;
    private static final long FOURTH_USER = 4000L;
    private static final long UNKNOWN_USER = 9999L;

    private final Set<Long> users = Set.of(CURRENT_USER, RECIPIENT, THIRD_USER, FOURTH_USER);
    private final List<Connection> observedConnections = new ArrayList<>();
    private final String schemaName = "friend_requests_test_" + UUID.randomUUID().toString().replace("-", "");

    private Connection inspectionConnection;
    private boolean schemaCreated;
    private SQLException failureAfterInsert;
    private SQLException failureAfterStatusUpdate;
    private SQLException failureAfterFriendshipInsert;
    private boolean allowFriendshipCreation;
    private int friendshipCreateCalls;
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
            // Схема тестового шлюза, не контракт хранения модуля Григория.
            statement.execute("""
                CREATE TABLE friendships (
                    first_user_id BIGINT NOT NULL,
                    second_user_id BIGINT NOT NULL,
                    PRIMARY KEY (first_user_id, second_user_id),
                    CHECK (first_user_id < second_user_id)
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
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM friendships WHERE first_user_id = ? AND second_user_id = ?"
                )) {
                    statement.setLong(1, Math.min(firstUserId, secondUserId));
                    statement.setLong(2, Math.max(firstUserId, secondUserId));
                    try (ResultSet resultSet = statement.executeQuery()) {
                        return resultSet.next();
                    }
                }
            }

            @Override
            public void create(Connection connection, Long firstUserId, Long secondUserId) throws SQLException {
                friendshipCreateCalls++;
                if (!allowFriendshipCreation) {
                    fail("В этом сценарии создание дружбы не допускается");
                }
                observeTransactionConnection(connection);
                insertFriendship(connection, firstUserId, secondUserId);
                if (failureAfterFriendshipInsert != null) {
                    throw failureAfterFriendshipInsert;
                }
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
        assertTrue(readStoredFriendships().isEmpty());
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
        insertFriendship(inspectionConnection, CURRENT_USER, RECIPIENT);

        assertSendRejected(Reason.ALREADY_FRIENDS, CURRENT_USER, RECIPIENT);
        assertEquals(List.of(new Friendship(CURRENT_USER, RECIPIENT)), readStoredFriendships());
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
        assertTrue(readStoredFriendships().isEmpty());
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
        assertTrue(readStoredFriendships().isEmpty());
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("Получатель принимает PENDING: статус и дружба фиксируются вместе")
    void acceptCommitsStatusAndFriendshipUsingOneConnection() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        long otherId = insertFixture(THIRD_USER, FOURTH_USER, PENDING);
        allowFriendshipCreation = true;

        FriendRequest accepted = service.accept(RECIPIENT, id);

        assertEquals(new FriendRequest(id, CURRENT_USER, RECIPIENT, ACCEPTED), accepted);
        assertEquals(
            List.of(accepted, new FriendRequest(otherId, THIRD_USER, FOURTH_USER, PENDING)),
            readStoredRequests()
        );
        assertEquals(List.of(new Friendship(CURRENT_USER, RECIPIENT)), readStoredFriendships());
        assertEquals(1, friendshipCreateCalls);
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("Получатель отклоняет PENDING без создания дружбы и изменения соседних данных")
    void rejectCommitsOnlyRequestDecision() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        long otherId = insertFixture(THIRD_USER, FOURTH_USER, ACCEPTED);
        insertFriendship(inspectionConnection, THIRD_USER, FOURTH_USER);

        FriendRequest rejected = service.reject(RECIPIENT, id);

        assertEquals(new FriendRequest(id, CURRENT_USER, RECIPIENT, REJECTED), rejected);
        assertEquals(
            List.of(rejected, new FriendRequest(otherId, THIRD_USER, FOURTH_USER, ACCEPTED)),
            readStoredRequests()
        );
        assertEquals(List.of(new Friendship(THIRD_USER, FOURTH_USER)), readStoredFriendships());
        assertEquals(0, friendshipCreateCalls);
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("Повторное принятие не вызывает создание второй дружбы")
    void repeatedAcceptLeavesExistingFriendshipUnchanged() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, ACCEPTED);
        insertFriendship(inspectionConnection, CURRENT_USER, RECIPIENT);
        List<FriendRequest> before = readStoredRequests();

        FriendRequest accepted = service.accept(RECIPIENT, id);

        assertEquals(before.get(0), accepted);
        assertEquals(before, readStoredRequests());
        assertEquals(List.of(new Friendship(CURRENT_USER, RECIPIENT)), readStoredFriendships());
        assertEquals(0, friendshipCreateCalls);
    }

    @Test
    @DisplayName("Повторное отклонение возвращает прежнее решение без изменений")
    void repeatedRejectLeavesDecisionUnchanged() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, REJECTED);
        List<FriendRequest> before = readStoredRequests();

        FriendRequest rejected = service.reject(RECIPIENT, id);

        assertEquals(before.get(0), rejected);
        assertEquals(before, readStoredRequests());
        assertTrue(readStoredFriendships().isEmpty());
        assertEquals(0, friendshipCreateCalls);
    }

    @Test
    @DisplayName("Повторное принятие старой заявки не восстанавливает удалённую дружбу")
    void repeatedAcceptDoesNotRestoreDeletedFriendship() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        allowFriendshipCreation = true;
        FriendRequest accepted = service.accept(RECIPIENT, id);
        assertEquals(List.of(new Friendship(CURRENT_USER, RECIPIENT)), readStoredFriendships());
        try (PreparedStatement statement = inspectionConnection.prepareStatement(
            "DELETE FROM friendships WHERE first_user_id = ? AND second_user_id = ?"
        )) {
            statement.setLong(1, CURRENT_USER);
            statement.setLong(2, RECIPIENT);
            assertEquals(1, statement.executeUpdate());
        }

        FriendRequest repeated = service.accept(RECIPIENT, id);

        assertEquals(accepted, repeated);
        assertEquals(List.of(accepted), readStoredRequests());
        assertTrue(readStoredFriendships().isEmpty());
        assertEquals(1, friendshipCreateCalls, "Повторное принятие не должно вызывать шлюз создания");
    }

    @ParameterizedTest
    @EnumSource(value = FriendRequestStatus.class, names = {"ACCEPTED", "REJECTED"})
    @DisplayName("Закрытое решение нельзя заменить противоположным")
    void oppositeDecisionIsRejected(FriendRequestStatus status) throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, status);
        if (status == ACCEPTED) {
            insertFriendship(inspectionConnection, CURRENT_USER, RECIPIENT);
        }

        assertDecisionRejected(Reason.DECISION_CONFLICT, status == REJECTED, RECIPIENT, id);
    }

    @ParameterizedTest
    @CsvSource({
        "true, PENDING, 1000", "false, PENDING, 1000",
        "true, PENDING, 3000", "false, PENDING, 3000",
        "true, ACCEPTED, 1000", "false, ACCEPTED, 1000",
        "true, ACCEPTED, 3000", "false, ACCEPTED, 3000",
        "true, REJECTED, 1000", "false, REJECTED, 1000",
        "true, REJECTED, 3000", "false, REJECTED, 3000"
    })
    @DisplayName("Отправитель и посторонний не могут принимать, отклонять или повторять чужое решение")
    void onlyRecipientCanDecide(boolean accept, FriendRequestStatus status, long currentUserId) throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, status);

        assertDecisionRejected(Reason.NOT_REQUEST_RECIPIENT, accept, currentUserId, id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Неизвестный текущий пользователь не может принять или отклонить заявку")
    void decisionRejectsUnknownCurrentUser(boolean accept) throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);

        assertDecisionRejected(Reason.CURRENT_USER_NOT_FOUND, accept, UNKNOWN_USER, id);
    }

    @ParameterizedTest
    @CsvSource({"true, 0", "false, 0", "true, -1", "false, -1"})
    @DisplayName("Принятие и отклонение запрещают неположительный ID заявки")
    void decisionRejectsInvalidRequestId(boolean accept, long requestId) throws SQLException {
        insertFixture(CURRENT_USER, RECIPIENT, PENDING);

        assertDecisionRejected(Reason.INVALID_REQUEST_ID, accept, RECIPIENT, requestId);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Принятие и отклонение возвращают ошибку для отсутствующей заявки")
    void decisionRejectsMissingRequest(boolean accept) throws SQLException {
        insertFixture(CURRENT_USER, RECIPIENT, PENDING);

        assertDecisionRejected(Reason.REQUEST_NOT_FOUND, accept, RECIPIENT, Long.MAX_VALUE);
    }

    @Test
    @DisplayName("Ошибка после вставки дружбы откатывает и дружбу, и статус заявки")
    void acceptRollsBackStatusAndFriendshipWhenGatewayFailsAfterInsert() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        insertFixture(THIRD_USER, FOURTH_USER, ACCEPTED);
        insertFriendship(inspectionConnection, THIRD_USER, FOURTH_USER);
        List<FriendRequest> requestsBefore = readStoredRequests();
        List<Friendship> friendshipsBefore = readStoredFriendships();
        allowFriendshipCreation = true;
        failureAfterFriendshipInsert = new SQLException("Тестовая ошибка после вставки дружбы");

        DatabaseException error = assertThrows(DatabaseException.class, () -> service.accept(RECIPIENT, id));

        assertSame(failureAfterFriendshipInsert, error.getCause());
        assertEquals(requestsBefore, readStoredRequests());
        assertEquals(friendshipsBefore, readStoredFriendships());
        assertEquals(1, friendshipCreateCalls);
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("Ошибка после обновления статуса откатывает заявку и не вызывает создание дружбы")
    void acceptRollsBackWhenStatusUpdateFails() throws SQLException {
        long id = insertFixture(CURRENT_USER, RECIPIENT, PENDING);
        List<FriendRequest> before = readStoredRequests();
        failureAfterStatusUpdate = new SQLException("Тестовая ошибка после UPDATE");

        DatabaseException error = assertThrows(DatabaseException.class, () -> service.accept(RECIPIENT, id));

        assertSame(failureAfterStatusUpdate, error.getCause());
        assertEquals(before, readStoredRequests());
        assertTrue(readStoredFriendships().isEmpty());
        assertEquals(0, friendshipCreateCalls);
        assertSingleTransactionConnectionClosed();
    }

    @Test
    @DisplayName("После отклонения через сервис можно отправить новую заявку с новым ID")
    void sendAfterRejectCreatesNewRequestAndPreservesHistory() throws SQLException {
        FriendRequest first = service.send(CURRENT_USER, RECIPIENT);
        FriendRequest rejected = service.reject(RECIPIENT, first.id());

        FriendRequest next = service.send(CURRENT_USER, RECIPIENT);

        assertNotEquals(first.id(), next.id());
        assertEquals(REJECTED, rejected.status());
        assertEquals(PENDING, next.status());
        assertEquals(List.of(rejected, next), readStoredRequests());
        assertTrue(readStoredFriendships().isEmpty());
    }

    private void assertDecisionRejected(Reason reason, boolean accept, long currentUserId,
                                        long requestId) throws SQLException {
        List<FriendRequest> requestsBefore = readStoredRequests();
        List<Friendship> friendshipsBefore = readStoredFriendships();

        FriendRequestException error = assertThrows(FriendRequestException.class, () -> {
            if (accept) {
                service.accept(currentUserId, requestId);
            } else {
                service.reject(currentUserId, requestId);
            }
        });

        assertEquals(reason, error.getReason());
        assertEquals(requestsBefore, readStoredRequests());
        assertEquals(friendshipsBefore, readStoredFriendships());
        assertEquals(0, friendshipCreateCalls);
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

    private void insertFriendship(Connection connection, long firstUserId, long secondUserId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO friendships (first_user_id, second_user_id) VALUES (?, ?)"
        )) {
            statement.setLong(1, Math.min(firstUserId, secondUserId));
            statement.setLong(2, Math.max(firstUserId, secondUserId));
            assertEquals(1, statement.executeUpdate());
        }
    }

    private List<Friendship> readStoredFriendships() throws SQLException {
        try (Statement statement = inspectionConnection.createStatement();
             ResultSet resultSet = statement.executeQuery(
                 "SELECT first_user_id, second_user_id FROM friendships ORDER BY first_user_id, second_user_id"
             )) {
            List<Friendship> result = new ArrayList<>();
            while (resultSet.next()) {
                result.add(new Friendship(resultSet.getLong("first_user_id"), resultSet.getLong("second_user_id")));
            }
            return result;
        }
    }

    private record Friendship(long firstUserId, long secondUserId) {}

    /** Сохраняет настоящий SQL, добавляя наблюдение за соединением и управляемую ошибку. */
    private class ObservedRepository extends JdbcFriendRequestRepository {
        @Override
        public Optional<FriendRequest> findById(Connection connection, Long requestId) throws SQLException {
            observeTransactionConnection(connection);
            return super.findById(connection, requestId);
        }

        @Override
        public void updateStatus(Connection connection, Long requestId, FriendRequestStatus status) throws SQLException {
            observeTransactionConnection(connection);
            super.updateStatus(connection, requestId, status);
            if (failureAfterStatusUpdate != null) {
                throw failureAfterStatusUpdate;
            }
        }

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
