package io.hackathon.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.hackathon.config.ServerConfig;
import io.hackathon.database.DatabaseMigrator;
import io.hackathon.database.TransactionManager;
import io.hackathon.model.FriendRequest;
import io.hackathon.model.FriendRequestStatus;
import io.hackathon.repository.JdbcFriendRequestRepository;
import io.hackathon.server.HttpServerFactory;
import io.hackathon.server.JsonMapper;
import io.hackathon.server.Router;
import io.hackathon.service.FriendRequestService;
import io.hackathon.service.port.FriendshipGateway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static io.hackathon.model.FriendRequestStatus.ACCEPTED;
import static io.hackathon.model.FriendRequestStatus.PENDING;
import static io.hackathon.model.FriendRequestStatus.REJECTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * HTTP -> Router -> Controller -> Service -> JDBC -> PostgreSQL.
 * Требуется локальная БД: docker compose up -d db. Настройки TEST_DB_* — как
 * в остальных интеграционных тестах. Используется настоящая миграция V100.
 * Схема со случайным именем принадлежит только этому классу и удаляется после
 * проверок. Модули пользователей и дружбы представлены тестовыми адаптерами.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@DisplayName("HTTP API заявок в друзья")
class FriendRequestControllerTest {

    private static final long SENDER = 1000L;
    private static final long RECIPIENT = 2000L;
    private static final long OTHER = 3000L;
    private static final Set<Long> USERS = Set.of(SENDER, RECIPIENT, OTHER);

    private final String schemaName = "friend_requests_api_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private Connection inspection;
    private boolean schemaCreated;
    private boolean failAfterFriendshipInsert;
    private HttpServer server;
    private ExecutorService executor;
    private String baseUrl;

    @BeforeAll
    void startServer() throws Exception {
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setURL(env("TEST_DB_URL", "jdbc:postgresql://localhost:5432/referral"));
        dataSource.setUser(env("TEST_DB_USERNAME", env("DB_USERNAME", "postgres")));
        dataSource.setPassword(env("TEST_DB_PASSWORD", env("DB_PASSWORD", "password")));
        dataSource.setConnectTimeout(5);
        dataSource.setSocketTimeout(10);
        inspection = dataSource.getConnection();
        try (Statement statement = inspection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schemaName);
            schemaCreated = true;
        }
        inspection.setSchema(schemaName);
        dataSource.setCurrentSchema(schemaName);
        DatabaseMigrator.migrate(dataSource);
        try (Statement statement = inspection.createStatement()) {
            statement.execute("""
                CREATE TABLE friendships (
                    first_user_id BIGINT NOT NULL,
                    second_user_id BIGINT NOT NULL,
                    PRIMARY KEY (first_user_id, second_user_id),
                    CHECK (first_user_id < second_user_id)
                )
                """);
        }

        FriendshipGateway gateway = new FriendshipGateway() {
            @Override
            public boolean existsBetween(Connection connection, Long first, Long second) throws SQLException {
                try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM friendships WHERE first_user_id = ? AND second_user_id = ?"
                )) {
                    statement.setLong(1, Math.min(first, second));
                    statement.setLong(2, Math.max(first, second));
                    try (ResultSet result = statement.executeQuery()) {
                        return result.next();
                    }
                }
            }

            @Override
            public void create(Connection connection, Long first, Long second) throws SQLException {
                insertFriendship(connection, first, second);
                if (failAfterFriendshipInsert) {
                    throw new SQLException("internal-sensitive-detail: test SQL failure");
                }
            }
        };
        FriendRequestService service = new FriendRequestService(
            new TransactionManager(dataSource), new JdbcFriendRequestRepository(),
            (connection, userId) -> USERS.contains(userId), gateway
        );
        Router router = new Router();
        new FriendRequestController(service).registerRoutes(router);
        executor = Executors.newFixedThreadPool(2);
        server = HttpServerFactory.create(new ServerConfig("127.0.0.1", 0), router, executor);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @BeforeEach
    void resetFixtures() throws SQLException {
        failAfterFriendshipInsert = false;
        // Только таблицы собственной схемы; история Flyway остаётся на месте.
        try (Statement statement = inspection.createStatement()) {
            statement.execute("TRUNCATE TABLE friend_requests, friendships RESTART IDENTITY");
        }
    }

    @AfterAll
    void stopServer() throws Exception {
        try {
            if (server != null) {
                server.stop(0);
            }
            if (executor != null) {
                executor.shutdownNow();
                assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS));
            }
        } finally {
            if (inspection != null) {
                try {
                    if (schemaCreated) {
                        try (Statement statement = inspection.createStatement()) {
                            statement.setQueryTimeout(5);
                            statement.execute("DROP SCHEMA " + schemaName + " CASCADE");
                        }
                    }
                } finally {
                    inspection.close();
                }
            }
        }
    }

    @Test
    @DisplayName("POST создаёт PENDING и возвращает DTO с числовыми ID и строчным статусом")
    void sendReturnsPendingDto() throws Exception {
        HttpResponse<String> response = post("/friend-requests", SENDER, "{\"recipientId\":2000}");
        long id = json(response).path("id").longValue();
        assertTrue(id > 0);
        assertDto(response, id, "pending");
        assertEquals(new DatabaseState(List.of(new FriendRequest(id, SENDER, RECIPIENT, PENDING)), List.of()), snapshot());
    }

    @Test
    @DisplayName("Повторный POST возвращает прежнюю заявку без дубликата")
    void repeatedSendReturnsSameResponse() throws Exception {
        HttpResponse<String> first = post("/friend-requests", SENDER, "{\"recipientId\":2000}");
        DatabaseState before = snapshot();

        HttpResponse<String> repeated = post("/friend-requests", SENDER, "{\"recipientId\":2000}");

        assertEquals(200, repeated.statusCode());
        assertEquals(json(first), json(repeated));
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("Встречная заявка возвращает 409 без изменений в БД")
    void reverseRequestReturnsConflict() throws Exception {
        seedRequest(RECIPIENT, SENDER, PENDING);
        DatabaseState before = snapshot();

        assertError(post("/friend-requests", SENDER, "{\"recipientId\":2000}"), 409, "REVERSE_REQUEST_EXISTS");

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("GET возвращает только собственные входящие PENDING")
    void incomingReturnsOnlyOwnPendingRequests() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        seedRequest(OTHER, RECIPIENT, REJECTED);
        seedRequest(RECIPIENT, OTHER, PENDING);
        DatabaseState before = snapshot();

        HttpResponse<String> response = request("GET", "/friend-requests/incoming", "2000", null, null);

        assertEquals(200, response.statusCode());
        assertJsonContentType(response);
        assertTrue(json(response).isArray());
        assertEquals(1, json(response).size());
        assertEquals(id, json(response).get(0).path("id").longValue());
        assertEquals(SENDER, json(response).get(0).path("senderId").longValue());
        assertEquals("pending", json(response).get(0).path("status").textValue());
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("GET без входящих возвращает пустой JSON-массив")
    void incomingReturnsEmptyArray() throws Exception {
        HttpResponse<String> response = request("GET", "/friend-requests/incoming", "1000", null, null);

        assertEquals(200, response.statusCode());
        assertEquals(JsonMapper.getInstance().readTree("[]"), json(response));
    }

    @Test
    @DisplayName("Принятие возвращает accepted и фиксирует дружбу")
    void acceptReturnsAcceptedAndCreatesFriendship() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);

        assertDto(post("/friend-requests/" + id + "/accept", RECIPIENT, null), id, "accepted");

        assertEquals(new DatabaseState(
            List.of(new FriendRequest(id, SENDER, RECIPIENT, ACCEPTED)),
            List.of(new Friendship(SENDER, RECIPIENT))
        ), snapshot());
    }

    @Test
    @DisplayName("Отклонение возвращает rejected без дружбы")
    void rejectReturnsRejectedWithoutFriendship() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);

        assertDto(post("/friend-requests/" + id + "/reject", RECIPIENT, null), id, "rejected");

        assertEquals(new DatabaseState(List.of(new FriendRequest(id, SENDER, RECIPIENT, REJECTED)), List.of()), snapshot());
    }

    @ParameterizedTest
    @CsvSource({"accept, accepted", "reject, rejected"})
    @DisplayName("Повторное решение возвращает 200 и не изменяет данные")
    void repeatedDecisionIsIdempotent(String action, String status) throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        HttpResponse<String> first = post("/friend-requests/" + id + "/" + action, RECIPIENT, null);
        assertDto(first, id, status);
        DatabaseState before = snapshot();

        HttpResponse<String> repeated = post("/friend-requests/" + id + "/" + action, RECIPIENT, null);

        assertDto(repeated, id, status);
        assertEquals(json(first), json(repeated));
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("Повторное принятие после удаления дружбы не восстанавливает её")
    void acceptDoesNotRestoreDeletedFriendship() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        assertDto(post("/friend-requests/" + id + "/accept", RECIPIENT, null), id, "accepted");
        try (Statement statement = inspection.createStatement()) {
            assertEquals(1, statement.executeUpdate("DELETE FROM friendships"));
        }
        DatabaseState before = snapshot();

        assertDto(post("/friend-requests/" + id + "/accept", RECIPIENT, null), id, "accepted");

        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @CsvSource({"ACCEPTED, reject", "REJECTED, accept"})
    @DisplayName("Противоположное решение возвращает 409")
    void oppositeDecisionReturnsConflict(FriendRequestStatus status, String action) throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, status);
        DatabaseState before = snapshot();

        assertError(post("/friend-requests/" + id + "/" + action, RECIPIENT, null), 409, "DECISION_CONFLICT");

        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "reject"})
    @DisplayName("Посторонний пользователь получает 403 без изменения заявки")
    void otherUserCannotDecide(String action) throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        DatabaseState before = snapshot();

        assertError(post("/friend-requests/" + id + "/" + action, OTHER, null), 403, "NOT_REQUEST_RECIPIENT");

        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @CsvSource({"accept, abc", "reject, abc", "accept, 9223372036854775808", "reject, 9223372036854775808", "accept, 0", "reject, -1"})
    @DisplayName("Некорректный ID в маршруте возвращает 400")
    void invalidPathIdReturnsBadRequest(String action, String id) throws Exception {
        assertError(post("/friend-requests/" + id + "/" + action, RECIPIENT, null), 400, "INVALID_REQUEST_ID");
        assertTrue(snapshot().requests().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"accept", "reject"})
    @DisplayName("Отсутствующая заявка возвращает 404")
    void missingRequestReturnsNotFound(String action) throws Exception {
        assertError(post("/friend-requests/9999/" + action, RECIPIENT, null), 404, "REQUEST_NOT_FOUND");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "abc", "9223372036854775808"})
    @DisplayName("Все маршруты требуют корректный X-User-Id до чтения тела")
    void allRoutesRequireCurrentUserHeader(String header) throws Exception {
        assertError(request("POST", "/friend-requests", header, "{", "application/json"), 401, "USER_ID_REQUIRED");
        assertError(request("GET", "/friend-requests/incoming", header, null, null), 401, "USER_ID_REQUIRED");
        assertError(request("POST", "/friend-requests/1/accept", header, null, null), 401, "USER_ID_REQUIRED");
        assertError(request("POST", "/friend-requests/1/reject", header, null, null), 401, "USER_ID_REQUIRED");
        assertTrue(snapshot().requests().isEmpty());
    }

    @Test
    @DisplayName("Неизвестный пользователь получает 401 на всех маршрутах")
    void unknownCurrentUserReturnsUnauthorized() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        DatabaseState before = snapshot();
        assertError(post("/friend-requests", 9999L, "{\"recipientId\":2000}"), 401, "CURRENT_USER_NOT_FOUND");
        assertError(request("GET", "/friend-requests/incoming", "9999", null, null), 401, "CURRENT_USER_NOT_FOUND");
        assertError(post("/friend-requests/" + id + "/accept", 9999L, null), 401, "CURRENT_USER_NOT_FOUND");
        assertError(post("/friend-requests/" + id + "/reject", 9999L, null), 401, "CURRENT_USER_NOT_FOUND");
        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"recipientId\":null}"})
    @DisplayName("Отсутствующий получатель возвращает 400")
    void missingRecipientReturnsBadRequest(String body) throws Exception {
        assertError(post("/friend-requests", SENDER, body), 400, "RECIPIENT_ID_REQUIRED");
        assertTrue(snapshot().requests().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "null", "true", "1", "\"text\""})
    @DisplayName("Тело должно быть JSON-объектом")
    void nonObjectBodyIsRejected(String body) throws Exception {
        assertError(post("/friend-requests", SENDER, body), 400, "INVALID_REQUEST_BODY");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2000.5", "2000.0", "\"2000\"", "true", "[]", "{}", "9223372036854775808"})
    @DisplayName("Получатель должен быть целым числом long без неявного преобразования")
    void invalidRecipientTypeIsRejected(String value) throws Exception {
        assertError(post("/friend-requests", SENDER, "{\"recipientId\":" + value + "}"), 400, "INVALID_RECIPIENT_ID");
        assertTrue(snapshot().requests().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{\"recipientId\":2000} {}", "{\"recipientId\":2000} false"})
    @DisplayName("Повреждённый JSON и лишние значения после объекта возвращают 400")
    void invalidJsonIsRejected(String body) throws Exception {
        assertError(post("/friend-requests", SENDER, body), 400, "INVALID_JSON");
        assertTrue(snapshot().requests().isEmpty());
    }

    @Test
    @DisplayName("Пустое тело возвращает 400")
    void emptyBodyIsRejected() throws Exception {
        assertError(post("/friend-requests", SENDER, ""), 400, "EMPTY_REQUEST_BODY");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"text/plain", "application/xml"})
    @DisplayName("Для отправки заявки требуется Content-Type application/json")
    void invalidContentTypeIsRejected(String contentType) throws Exception {
        assertError(request("POST", "/friend-requests", "1000", "{\"recipientId\":2000}", contentType), 400, "INVALID_CONTENT_TYPE");
    }

    @Test
    @DisplayName("Тело больше 1 MiB отклоняется без записи в БД")
    void oversizedBodyIsRejected() throws Exception {
        assertError(post("/friend-requests", SENDER, " ".repeat(1024 * 1024 + 1)), 400, "REQUEST_BODY_TOO_LARGE");
        assertTrue(snapshot().requests().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(longs = {0L, -1L})
    @DisplayName("Неположительный получатель возвращает 400")
    void nonPositiveRecipientIsRejected(long recipientId) throws Exception {
        assertError(post("/friend-requests", SENDER, "{\"recipientId\":" + recipientId + "}"), 400, "INVALID_RECIPIENT_ID");
    }

    @Test
    @DisplayName("Заявка самому себе возвращает 400")
    void selfRequestIsRejected() throws Exception {
        assertError(post("/friend-requests", SENDER, "{\"recipientId\":1000}"), 400, "SELF_REQUEST");
    }

    @Test
    @DisplayName("Отсутствующий получатель возвращает 404")
    void unknownRecipientReturnsNotFound() throws Exception {
        assertError(post("/friend-requests", SENDER, "{\"recipientId\":9999}"), 404, "RECIPIENT_NOT_FOUND");
    }

    @Test
    @DisplayName("Существующая дружба возвращает 409")
    void existingFriendshipReturnsConflict() throws Exception {
        insertFriendship(inspection, SENDER, RECIPIENT);
        DatabaseState before = snapshot();

        assertError(post("/friend-requests", SENDER, "{\"recipientId\":2000}"), 409, "ALREADY_FRIENDS");

        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("Отправителя нельзя передать через тело запроса")
    void extraFieldsAreRejected() throws Exception {
        assertError(post("/friend-requests", SENDER, "{\"recipientId\":2000,\"senderId\":3000}"), 400, "INVALID_REQUEST_BODY");
        assertTrue(snapshot().requests().isEmpty());
    }

    @Test
    @DisplayName("Ошибка БД возвращает безопасный 500 и откатывает принятие целиком")
    void databaseFailureRollsBackAndDoesNotLeakDetails() throws Exception {
        long id = seedRequest(SENDER, RECIPIENT, PENDING);
        DatabaseState before = snapshot();
        failAfterFriendshipInsert = true;

        HttpResponse<String> response = post("/friend-requests/" + id + "/accept", RECIPIENT, null);

        assertError(response, 500, "INTERNAL_SERVER_ERROR");
        assertFalse(response.body().contains("internal-sensitive-detail"));
        assertEquals(before, snapshot());
    }

    private HttpResponse<String> post(String path, long userId, String body) throws Exception {
        return request("POST", path, Long.toString(userId), body, body == null ? null : "application/json; charset=UTF-8");
    }

    private HttpResponse<String> request(String method, String path, String userId,
                                         String body, String contentType) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5));
        if (userId != null) {
            builder.header("X-User-Id", userId);
        }
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode json(HttpResponse<String> response) throws Exception {
        return JsonMapper.getInstance().readTree(response.body());
    }

    private void assertJsonContentType(HttpResponse<String> response) {
        assertEquals("application/json; charset=UTF-8", response.headers().firstValue("Content-Type").orElse(""));
    }

    private void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertJsonContentType(response);
        JsonNode error = json(response).path("error");
        assertEquals(code, error.path("code").textValue());
        assertFalse(error.path("message").asText().isBlank());
    }

    private void assertDto(HttpResponse<String> response, long id, String status) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        assertJsonContentType(response);
        JsonNode body = json(response);
        assertTrue(body.isObject());
        assertEquals(4, body.size());
        for (String field : List.of("id", "senderId", "recipientId")) {
            assertTrue(body.path(field).isIntegralNumber(), field);
        }
        assertEquals(id, body.path("id").longValue());
        assertEquals(SENDER, body.path("senderId").longValue());
        assertEquals(RECIPIENT, body.path("recipientId").longValue());
        assertEquals(status, body.path("status").textValue());
    }

    private long seedRequest(long sender, long recipient, FriendRequestStatus status) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement(
            "INSERT INTO friend_requests (sender_id, recipient_id, status) VALUES (?, ?, ?) RETURNING id"
        )) {
            statement.setLong(1, sender);
            statement.setLong(2, recipient);
            statement.setString(3, status.name());
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getLong("id");
            }
        }
    }

    private void insertFriendship(Connection connection, long first, long second) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
            "INSERT INTO friendships (first_user_id, second_user_id) VALUES (?, ?)"
        )) {
            statement.setLong(1, Math.min(first, second));
            statement.setLong(2, Math.max(first, second));
            statement.executeUpdate();
        }
    }

    private DatabaseState snapshot() throws SQLException {
        List<FriendRequest> requests = new ArrayList<>();
        List<Friendship> friendships = new ArrayList<>();
        try (Statement statement = inspection.createStatement(); ResultSet result = statement.executeQuery(
            "SELECT id, sender_id, recipient_id, status FROM friend_requests ORDER BY id"
        )) {
            while (result.next()) {
                requests.add(new FriendRequest(result.getLong("id"), result.getLong("sender_id"),
                    result.getLong("recipient_id"), FriendRequestStatus.valueOf(result.getString("status"))));
            }
        }
        try (Statement statement = inspection.createStatement(); ResultSet result = statement.executeQuery(
            "SELECT first_user_id, second_user_id FROM friendships ORDER BY first_user_id, second_user_id"
        )) {
            while (result.next()) {
                friendships.add(new Friendship(result.getLong("first_user_id"), result.getLong("second_user_id")));
            }
        }
        return new DatabaseState(requests, friendships);
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private record Friendship(long first, long second) {}
    private record DatabaseState(List<FriendRequest> requests, List<Friendship> friendships) {}
}
