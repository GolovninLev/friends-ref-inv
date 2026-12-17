package io.hackathon.integration;

import com.fasterxml.jackson.databind.JsonNode;
import io.hackathon.server.JsonMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Сквозная проверка настоящего Main, всех контроллеров и репозиториев через HTTP.
 * Перед запуском нужна PostgreSQL: docker compose up -d db. Настройки TEST_DB_*
 * совпадают с остальными интеграционными тестами; новых зависимостей нет.
 *
 * <p>Приложение само применяет миграции в собственной схеме со случайным именем.
 * Все пользователи создаются через API. После тестов процесс останавливается,
 * тестовая схема и временный лог удаляются. Существующие схемы не изменяются.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@DisplayName("Интеграция заявок с пользователями и дружбой через Main")
class FriendRequestsIntegrationTest {

    private static final String HOST = "127.0.0.1";

    private final String schemaName = "requests_integration_" + UUID.randomUUID().toString().replace("-", "");
    private final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private PGSimpleDataSource dataSource;
    private Connection inspection;
    private boolean schemaCreated;
    private Path applicationLog;
    private Process application;
    private String baseUrl;

    @BeforeAll
    void start() throws Exception {
        dataSource = new PGSimpleDataSource();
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
        applicationLog = Files.createTempFile("friend-requests-integration-", ".log");

        // Миграции здесь не вызываем: их применение входит в запуск Main.
        startApplication();
    }

    @AfterAll
    void stop() throws Exception {
        try {
            stopApplication();
        } finally {
            try {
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
            } finally {
                if (applicationLog != null) {
                    Files.deleteIfExists(applicationLog);
                }
            }
        }
    }

    @Test
    @DisplayName("Приглашение, заявка, дружба и удаление работают вместе без потери реферальной связи")
    void invitationAndFriendshipLifecycle() throws Exception {
        User inviter = register(null);
        User invited = register(inviter.referralCode());
        assertInviter(invited.id(), inviter.id());
        assertFriends(inviter.id());
        assertFriends(invited.id());

        JsonNode pending = send(inviter.id(), invited.id());
        long requestId = pending.required("id").longValue();
        assertEquals("pending", pending.required("status").textValue());
        assertEquals(pending, send(inviter.id(), invited.id()));
        assertEquals(1, countRequestsBetween(inviter.id(), invited.id()));
        assertStoredStatus(requestId, "PENDING");
        assertEquals(0, countFriendshipsBetween(inviter.id(), invited.id()));
        assertEquals(JsonMapper.getInstance().valueToTree(List.of(pending)), getIncoming(invited.id()));
        assertTrue(getIncoming(inviter.id()).isEmpty());

        JsonNode accepted = decide(invited.id(), requestId, "accept");
        assertEquals("accepted", accepted.required("status").textValue());
        assertEquals(requestId, accepted.required("id").longValue());
        assertStoredStatus(requestId, "ACCEPTED");
        assertFriends(inviter.id(), invited.id());
        assertFriends(invited.id(), inviter.id());
        assertEquals(1, countFriendshipsBetween(inviter.id(), invited.id()));
        assertEquals(accepted, decide(invited.id(), requestId, "accept"));
        assertEquals(1, countFriendshipsBetween(inviter.id(), invited.id()));

        assertEquals(204, request("DELETE", "/friends/" + inviter.id(), invited.id(), null).statusCode());
        assertEquals(204, request("DELETE", "/friends/" + inviter.id(), invited.id(), null).statusCode());
        assertFriends(inviter.id());
        assertFriends(invited.id());
        assertEquals(accepted, decide(invited.id(), requestId, "accept"));
        assertEquals(0, countFriendshipsBetween(inviter.id(), invited.id()));
        assertStoredStatus(requestId, "ACCEPTED");
        assertInviter(invited.id(), inviter.id());
        assertEquals(invited.referralCode(), json(request("GET", "/users/me/referral-code", invited.id(), null), 200)
            .required("referralCode").textValue());
        JsonNode invitees = json(request("GET", "/users/me/invitees", inviter.id(), null), 200);
        assertTrue(invitees.required("invitees").isArray());
        assertEquals(1, invitees.required("totalCount").asInt());
        assertEquals(invited.id(), invitees.required("invitees").get(0).required("id").longValue());
    }

    @Test
    @DisplayName("Отклонение сохраняет историю и разрешает новую заявку между реальными пользователями")
    void rejectionAllowsNewRequest() throws Exception {
        User sender = register(null);
        User recipient = register(null);
        long firstId = send(sender.id(), recipient.id()).required("id").longValue();

        JsonNode rejected = decide(recipient.id(), firstId, "reject");
        assertEquals("rejected", rejected.required("status").textValue());
        assertEquals(rejected, decide(recipient.id(), firstId, "reject"));
        assertError(request("POST", "/friend-requests/" + firstId + "/accept", recipient.id(), null),
            409, "DECISION_CONFLICT");

        JsonNode next = send(sender.id(), recipient.id());
        long nextId = next.required("id").longValue();
        assertNotEquals(firstId, nextId);
        assertEquals("pending", next.required("status").textValue());
        assertEquals(JsonMapper.getInstance().valueToTree(List.of(next)), getIncoming(recipient.id()));
        assertStoredStatus(firstId, "REJECTED");
        assertStoredStatus(nextId, "PENDING");
        assertEquals(2, countRequestsBetween(sender.id(), recipient.id()));
        assertEquals(0, countFriendshipsBetween(sender.id(), recipient.id()));
    }

    @Test
    @DisplayName("Сборка использует настоящих пользователей и сохраняет данные при запрещённых действиях")
    void accessChecksUseRealUsers() throws Exception {
        User sender = register(null);
        User recipient = register(null);
        User outsider = register(null);
        long id = send(sender.id(), recipient.id()).required("id").longValue();

        assertError(request("POST", "/friend-requests/" + id + "/accept", outsider.id(), null),
            403, "NOT_REQUEST_RECIPIENT");
        assertError(request("POST", "/friend-requests", recipient.id(),
            JsonMapper.getInstance().writeValueAsString(Map.of("recipientId", sender.id()))),
            409, "REVERSE_REQUEST_EXISTS");
        assertError(request("POST", "/friend-requests", sender.id(),
            JsonMapper.getInstance().writeValueAsString(Map.of("recipientId", Long.MAX_VALUE))),
            404, "RECIPIENT_NOT_FOUND");
        assertError(request("GET", "/friend-requests/incoming", Long.MAX_VALUE, null),
            401, "CURRENT_USER_NOT_FOUND");

        assertStoredStatus(id, "PENDING");
        assertEquals(1, countRequestsBetween(sender.id(), recipient.id()));
        assertEquals(0, countRequestsBetween(sender.id(), Long.MAX_VALUE));
        assertEquals(0, countFriendshipsBetween(sender.id(), recipient.id()));
        assertFriends(sender.id());
        assertFriends(recipient.id());
    }

    @Test
    @DisplayName("После перезапуска Main сохраняются коды, открытые заявки, решения и дружба")
    void dataSurvivesApplicationRestart() throws Exception {
        User sender = register(null);
        User friend = register(null);
        User pendingRecipient = register(null);
        User rejectedRecipient = register(null);
        long acceptedId = send(sender.id(), friend.id()).required("id").longValue();
        JsonNode accepted = decide(friend.id(), acceptedId, "accept");
        JsonNode pending = send(sender.id(), pendingRecipient.id());
        long rejectedId = send(sender.id(), rejectedRecipient.id()).required("id").longValue();
        JsonNode rejected = decide(rejectedRecipient.id(), rejectedId, "reject");
        List<String> migrationsBeforeRestart = appliedMigrationVersions();

        stopApplication();
        startApplication();

        assertEquals(sender.referralCode(), json(request("GET", "/users/me/referral-code", sender.id(), null), 200)
            .required("referralCode").textValue());
        assertEquals(JsonMapper.getInstance().valueToTree(List.of(pending)), getIncoming(pendingRecipient.id()));
        assertTrue(getIncoming(rejectedRecipient.id()).isEmpty());
        assertFriends(sender.id(), friend.id());
        assertFriends(friend.id(), sender.id());
        assertEquals(accepted, decide(friend.id(), acceptedId, "accept"));
        assertEquals(rejected, decide(rejectedRecipient.id(), rejectedId, "reject"));
        assertStoredStatus(acceptedId, "ACCEPTED");
        assertStoredStatus(pending.required("id").longValue(), "PENDING");
        assertStoredStatus(rejectedId, "REJECTED");
        assertEquals(1, countFriendshipsBetween(sender.id(), friend.id()));
        assertEquals(migrationsBeforeRestart, appliedMigrationVersions());
    }

    private List<String> appliedMigrationVersions() throws SQLException {
        try (Statement statement = inspection.createStatement(); ResultSet result = statement.executeQuery(
            "SELECT version FROM flyway_schema_history WHERE success AND version IS NOT NULL ORDER BY installed_rank"
        )) {
            List<String> versions = new ArrayList<>();
            while (result.next()) {
                versions.add(result.getString("version"));
            }
            assertFalse(versions.isEmpty());
            return versions;
        }
    }

    private void startApplication() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0, 0, InetAddress.getByName(HOST))) {
            port = socket.getLocalPort();
        }
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        ProcessBuilder builder = new ProcessBuilder(java, "-cp", classpath, "io.hackathon.Main");
        builder.environment().put("DB_URL", dataSource.getURL());
        builder.environment().put("DB_USERNAME", dataSource.getUser());
        builder.environment().put("DB_PASSWORD", dataSource.getPassword());
        builder.environment().put("DB_POOL_SIZE", "2");
        builder.environment().put("SERVER_HOST", HOST);
        builder.environment().put("SERVER_PORT", Integer.toString(port));
        application = builder.redirectErrorStream(true).redirectOutput(applicationLog.toFile()).start();
        baseUrl = "http://" + HOST + ":" + port;

        HttpRequest health = HttpRequest.newBuilder(URI.create(baseUrl + "/health"))
            .timeout(Duration.ofSeconds(1)).build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        IOException lastError = null;
        while (application.isAlive() && System.nanoTime() < deadline) {
            try {
                if (client.send(health, HttpResponse.BodyHandlers.ofString()).statusCode() == 200) {
                    return;
                }
            } catch (IOException error) {
                lastError = error;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Main не запустился:\n" + Files.readString(applicationLog), lastError);
    }

    private void stopApplication() throws InterruptedException {
        if (application != null) {
            application.destroy();
            if (!application.waitFor(10, TimeUnit.SECONDS)) {
                application.destroyForcibly();
                assertTrue(application.waitFor(5, TimeUnit.SECONDS), "Не удалось остановить Main");
            }
            application = null;
        }
    }

    private User register(String referralCode) throws Exception {
        String body = JsonMapper.getInstance().writeValueAsString(
            referralCode == null ? Map.of("login", "user-" + System.nanoTime()) : Map.of("login", "user-" + System.nanoTime(), "referralCode", referralCode)
        );
        // Проверяем существующий контракт модуля пользователей, не меняя его в этой задаче.
        JsonNode user = json(request("POST", "/users", null, body), 201);
        return new User(user.required("id").longValue(), user.required("referralCode").textValue());
    }

    private JsonNode send(long senderId, long recipientId) throws Exception {
        JsonNode response = json(request("POST", "/friend-requests", senderId,
            JsonMapper.getInstance().writeValueAsString(Map.of("recipientId", recipientId))), 200);
        assertEquals(senderId, response.required("senderId").longValue());
        assertEquals(recipientId, response.required("recipientId").longValue());
        return response;
    }

    private JsonNode decide(long recipientId, long requestId, String action) throws Exception {
        return json(request("POST", "/friend-requests/" + requestId + "/" + action, recipientId, null), 200);
    }

    private JsonNode getIncoming(long userId) throws Exception {
        return json(request("GET", "/friend-requests/incoming", userId, null), 200);
    }

    private void assertFriends(long userId, long... friendIds) throws Exception {
        List<Long> expected = new ArrayList<>();
        for (long id : friendIds) {
            expected.add(id);
        }
        JsonNode friends = json(request("GET", "/friends", userId, null), 200);
        assertTrue(friends.isArray());
        List<Long> actual = new ArrayList<>();
        for (JsonNode friend : friends) {
            assertTrue(friend.required("id").isIntegralNumber());
            actual.add(friend.required("id").longValue());
        }
        assertEquals(expected, actual);
    }

    private HttpResponse<String> request(String method, String path, Long userId, String body) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(5));
        if (userId != null) {
            builder.header("X-User-Id", Long.toString(userId));
        }
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode json(HttpResponse<String> response, int status) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JsonMapper.getInstance().readTree(response.body());
    }

    private void assertError(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(code, json(response, status).required("error").required("code").textValue());
    }

    private void assertStoredStatus(long requestId, String status) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement("SELECT status FROM friend_requests WHERE id = ?")) {
            statement.setLong(1, requestId);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(status, result.getString("status"));
                assertFalse(result.next());
            }
        }
    }

    private void assertInviter(long userId, long inviterId) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement("SELECT invited_by FROM users WHERE id = ?")) {
            statement.setLong(1, userId);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(inviterId, result.getLong("invited_by"));
                assertFalse(result.wasNull());
            }
        }
    }

    private long countRequestsBetween(long senderId, long recipientId) throws SQLException {
        return count("SELECT COUNT(*) FROM friend_requests WHERE sender_id = ? AND recipient_id = ?", senderId, recipientId);
    }

    private long countFriendshipsBetween(long first, long second) throws SQLException {
        return count("SELECT COUNT(*) FROM friendships WHERE user_id_low = ? AND user_id_high = ?",
            Math.min(first, second), Math.max(first, second));
    }

    private long count(String sql, long first, long second) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement(sql)) {
            statement.setLong(1, first);
            statement.setLong(2, second);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getLong(1);
            }
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private record User(long id, String referralCode) {}
}

