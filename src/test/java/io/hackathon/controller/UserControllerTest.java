package io.hackathon.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.sun.net.httpserver.HttpServer;
import io.hackathon.config.ServerConfig;
import io.hackathon.database.DatabaseMigrator;
import io.hackathon.database.TransactionManager;
import io.hackathon.repository.JdbcUserRepository;
import io.hackathon.server.HttpServerFactory;
import io.hackathon.server.JsonMapper;
import io.hackathon.server.Router;
import io.hackathon.service.port.UserLookup;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.postgresql.ds.PGSimpleDataSource;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserControllerTest {
    private final String schema = "user_test_" + UUID.randomUUID().toString().replace("-", "");
    private final PGSimpleDataSource db = new PGSimpleDataSource();
    private final JdbcUserRepository users = new JdbcUserRepository();
    private final HttpClient client = HttpClient.newHttpClient();
    private Connection admin;
    private HttpServer server;

    @BeforeAll
    void start() throws Exception {
        var env = System.getenv();
        db.setURL(env.getOrDefault("TEST_DB_URL", "jdbc:postgresql://localhost:5432/referral"));
        db.setUser(env.getOrDefault("TEST_DB_USERNAME", env.getOrDefault("DB_USERNAME", "postgres")));
        db.setPassword(env.getOrDefault("TEST_DB_PASSWORD", env.getOrDefault("DB_PASSWORD", "password")));
        admin = db.getConnection();
        try (var sql = admin.createStatement()) {
            sql.execute("CREATE SCHEMA " + schema);
        }
        db.setCurrentSchema(schema);
        DatabaseMigrator.migrate(db);
        var router = new Router();
        new UserController(new TransactionManager(db), users).registerRoutes(router);
        server = HttpServerFactory.create(new ServerConfig("127.0.0.1", 0), router, null);
        server.start();
    }

    @AfterAll
    void stop() throws Exception {
        if (server != null) {
            server.stop(0);
        }
        if (admin != null) {
            try (Connection connection = admin; var sql = connection.createStatement()) {
                sql.execute("DROP SCHEMA IF EXISTS " + schema + " CASCADE");
            }
        }
    }

    @Test
    void codeIsStableAndReusableAndListsOnlyDirectInvitees() throws Exception {
        var parent = register("{\"login\":\"parent\"}");
        long parentId = parent.required("id").asLong();
        String code = parent.required("referralCode").asText();
        assertEquals(code, get("/referral-code", parentId).required("referralCode").asText());
        var emptyInvitees = get("/invitees", parentId);
        assertEquals(0, emptyInvitees.required("totalCount").asInt());
        assertTrue(emptyInvitees.required("invitees").isArray());
        assertEquals(0, emptyInvitees.required("invitees").size());

        var first = register(withCode(code, "child" + System.nanoTime()));
        var second = register(withCode(code, "child" + System.nanoTime()));
        assertNotEquals(code, first.required("referralCode").asText());
        var grandchild = register(withCode(first.required("referralCode").asText(), "grandchild"));
        var list = get("/invitees", parentId);
        var invitees = list.required("invitees");
        assertTrue(invitees.isArray());
        assertEquals(2, list.required("totalCount").asInt());
        assertEquals(2, invitees.size());
        assertEquals(first.required("id"), invitees.get(0).required("id"));
        assertEquals("child", invitees.get(0).required("login").asText().substring(0, 5));
        assertEquals(second.required("id"), invitees.get(1).required("id"));
        var children = get("/invitees", first.required("id").asLong());
        assertEquals(1, children.required("totalCount").asInt());
        assertEquals(grandchild.required("id"), children.required("invitees").get(0).required("id"));
    }

    @Test
    void invalidRegistrationsLeaveNoUsers() throws Exception {
        long before = userCount();
        for (String body : new String[]{withCode(UUID.randomUUID().toString(), "invalid"), withCode("bad", "invalid"),
                "{\"referralCode\":null}", "{\"referralCode\":123}", "[]", "{\"id\":1}", "{"}) {
            assertEquals(400, request("/users", body, null).statusCode(), body);
        }
        assertEquals(before, userCount());
    }

    @Test
    void privateRoutesRequireAnExistingUser() throws Exception {
        for (String path : new String[]{"/users/me/invitees", "/users/me/referral-code"}) {
            for (String header : new String[]{null, "abc", "-1"}) {
                var response = request(path, null, header);
                assertEquals(401, response.statusCode());
                String expected = "-1".equals(header) ? "CURRENT_USER_NOT_FOUND" : "USER_ID_REQUIRED";
                assertEquals(expected, JsonMapper.getInstance().readTree(response.body()).at("/error/code").asText());
            }
        }
    }

    @Test
    void lookupParticipatesInCallersTransaction() throws Exception {
        UserLookup lookup = users;
        try (var writer = db.getConnection(); var observer = db.getConnection()) {
            writer.setAutoCommit(false);
            long id = users.register(writer, "transaction-user", null).id();
            assertTrue(lookup.existsById(writer, id));
            assertFalse(lookup.existsById(observer, id));
            writer.rollback();
            assertFalse(lookup.existsById(writer, id));
        }
    }

    private long userCount() throws Exception {
        try (var connection = db.getConnection(); var query = connection.createStatement();
             var rows = query.executeQuery("SELECT count(*) FROM users")) {
            rows.next();
            return rows.getLong(1);
        }
    }

    private String withCode(String code, String login) {
        return "{\"login\":\"" + login + "\",\"referralCode\":\"" + code + "\"}";
    }

    private JsonNode register(String body) throws Exception {
        return json(request("/users", body, null), 201);
    }

    private JsonNode get(String route, long userId) throws Exception {
        return json(request("/users/me" + route, null, Long.toString(userId)), 200);
    }

    private JsonNode json(HttpResponse<String> response, int expectedStatus) throws Exception {
        assertEquals(expectedStatus, response.statusCode(), response.body());
        return JsonMapper.getInstance().readTree(response.body());
    }

    private HttpResponse<String> request(String path, String body, String userId) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + path));
        if (body != null) {
            builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (userId != null) {
            builder.header("X-User-Id", userId);
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}





