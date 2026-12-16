package io.hackathon.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.ds.PGSimpleDataSource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Проверки настоящей V101 через Flyway на новой и существующей PostgreSQL-схеме.
 * Каждая проверка создаёт и удаляет собственную схему. Настройки TEST_DB_*
 * совпадают с остальными интеграционными тестами.
 */
@DisplayName("Миграция внешних ключей участников заявок")
class FriendRequestMigrationTest {

    private final String schemaName = "requests_fk_test_" + UUID.randomUUID().toString().replace("-", "");
    private PGSimpleDataSource dataSource;
    private Connection inspection;
    private boolean schemaCreated;

    @TempDir
    Path legacyMigrations;

    @BeforeEach
    void setUp() throws SQLException {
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
    }

    @AfterEach
    void tearDown() throws SQLException {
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

    @Test
    @DisplayName("Новая схема принимает корректную заявку и применяет V101 ровно один раз")
    void freshSchemaAcceptsValidRequests() throws Exception {
        DatabaseMigrator.migrate(dataSource);
        long sender = insertUser();
        long recipient = insertUser();
        insertRequest(sender, recipient, "PENDING");
        DomainData before = snapshot();
        List<String> history = migrationHistory();

        DatabaseMigrator.migrate(dataSource);

        assertEquals(before, snapshot());
        assertEquals(history, migrationHistory());
        assertEquals(1, successfulMigrationCount("101"));
        assertEquals(2, requestForeignKeyCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("База отклоняет вставку с несуществующим отправителем или получателем")
    void insertRejectsUnknownParticipant(boolean unknownSender) throws Exception {
        DatabaseMigrator.migrate(dataSource);
        long first = insertUser();
        long second = insertUser();
        DomainData before = snapshot();

        SQLException error = assertThrows(SQLException.class, () -> insertRequest(
            unknownSender ? Long.MAX_VALUE : first,
            unknownSender ? second : Long.MAX_VALUE,
            "PENDING"
        ));

        assertEquals("23503", error.getSQLState());
        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @ValueSource(strings = {"sender_id", "recipient_id"})
    @DisplayName("Обновление участника на несуществующего отклоняется без изменения заявки")
    void updateRejectsUnknownParticipant(String column) throws Exception {
        DatabaseMigrator.migrate(dataSource);
        long sender = insertUser();
        long recipient = insertUser();
        long id = insertRequest(sender, recipient, "PENDING");
        DomainData before = snapshot();

        SQLException error = assertThrows(SQLException.class, () -> {
            // Имя столбца задано только константами @ValueSource, значения — параметрами.
            try (PreparedStatement statement = inspection.prepareStatement(
                "UPDATE friend_requests SET " + column + " = ? WHERE id = ?"
            )) {
                statement.setLong(1, Long.MAX_VALUE);
                statement.setLong(2, id);
                statement.executeUpdate();
            }
        });

        assertEquals("23503", error.getSQLState());
        assertEquals(before, snapshot());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @DisplayName("Удаление участника не удаляет историю заявок каскадом")
    void referencedUserCannotBeDeleted(boolean deleteSender) throws Exception {
        DatabaseMigrator.migrate(dataSource);
        long sender = insertUser();
        long recipient = insertUser();
        insertRequest(sender, recipient, "REJECTED");
        DomainData before = snapshot();

        SQLException error = assertThrows(SQLException.class, () -> {
            try (PreparedStatement statement = inspection.prepareStatement("DELETE FROM users WHERE id = ?")) {
                statement.setLong(1, deleteSender ? sender : recipient);
                statement.executeUpdate();
            }
        });

        assertEquals("23503", error.getSQLState());
        assertEquals(before, snapshot());
    }

    @Test
    @DisplayName("V101 применяется после уже установленной V200 без потери данных")
    void upgradesSchemaAlreadyAtV200() throws Exception {
        migrateLegacySchema();
        long sender = insertUser();
        long friend = insertUser();
        long invited = insertUser();
        try (PreparedStatement statement = inspection.prepareStatement("UPDATE users SET invited_by = ? WHERE id = ?")) {
            statement.setLong(1, sender);
            statement.setLong(2, invited);
            statement.executeUpdate();
        }
        insertRequest(sender, friend, "ACCEPTED");
        insertRequest(sender, invited, "PENDING");
        insertRequest(friend, invited, "REJECTED");
        try (PreparedStatement statement = inspection.prepareStatement(
            "INSERT INTO friendships (user_id_low, user_id_high) VALUES (?, ?)"
        )) {
            statement.setLong(1, Math.min(sender, friend));
            statement.setLong(2, Math.max(sender, friend));
            statement.executeUpdate();
        }
        DomainData before = snapshot();
        assertEquals(0, successfulMigrationCount("101"));

        DatabaseMigrator.migrate(dataSource);

        assertEquals(before, snapshot());
        assertEquals(2, requestForeignKeyCount());
        assertEquals(1, successfulMigrationCount("101"));
        assertTrue(migrationHistory().indexOf("101") > migrationHistory().indexOf("200"));
        SQLException error = assertThrows(SQLException.class, () -> insertRequest(sender, Long.MAX_VALUE, "PENDING"));
        assertEquals("23503", error.getSQLState());
        assertEquals(before, snapshot());
        List<String> history = migrationHistory();

        DatabaseMigrator.migrate(dataSource);

        assertEquals(before, snapshot());
        assertEquals(history, migrationHistory());
    }

    @Test
    @DisplayName("При старой некорректной заявке V101 откатывается целиком и сохраняет данные")
    void invalidLegacyDataPreventsMigrationWithoutPartialChanges() throws Exception {
        migrateLegacySchema();
        long sender = insertUser();
        // Старый контракт ещё разрешает сохранить ссылку на отсутствующего пользователя.
        insertRequest(sender, Long.MAX_VALUE, "PENDING");
        DomainData before = snapshot();
        List<String> history = migrationHistory();

        FlywayException error = assertThrows(FlywayException.class, () -> DatabaseMigrator.migrate(dataSource));

        Throwable cause = error;
        while (cause != null && !(cause instanceof SQLException)) {
            cause = cause.getCause();
        }
        assertTrue(cause instanceof SQLException, "Ошибка должна быть нарушением FK, а не валидацией версий Flyway");
        assertEquals("23503", ((SQLException) cause).getSQLState());

        assertEquals(before, snapshot());
        assertEquals(history, migrationHistory());
        assertEquals(0, requestForeignKeyCount(), "Не должно остаться только одного из двух внешних ключей");
        assertEquals(0, successfulMigrationCount("101"));
    }

    private void migrateLegacySchema() throws Exception {
        // Копируем настоящие старые SQL без V101, воспроизводя уже запущенное приложение.
        for (String file : List.of("V001__create_users.sql", "V100__create_friend_requests.sql", "V200__create_friendships.sql")) {
            try (InputStream input = getClass().getClassLoader().getResourceAsStream("db/migration/" + file)) {
                assertNotNull(input, file);
                Files.copy(input, legacyMigrations.resolve(file));
            }
        }
        Flyway.configure().dataSource(dataSource)
            .locations("filesystem:" + legacyMigrations.toAbsolutePath())
            .validateMigrationNaming(true)
            .load().migrate();
        assertEquals(1, successfulMigrationCount("200"));
        assertEquals(0, requestForeignKeyCount());
    }

    private long insertUser() throws SQLException {
        try (Statement statement = inspection.createStatement();
             ResultSet result = statement.executeQuery("INSERT INTO users (login) VALUES ('migration-' || nextval(pg_get_serial_sequence('users','id'))) RETURNING id")) {
            assertTrue(result.next());
            return result.getLong("id");
        }
    }

    private long insertRequest(long sender, long recipient, String status) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement(
            "INSERT INTO friend_requests (sender_id, recipient_id, status) VALUES (?, ?, ?) RETURNING id"
        )) {
            statement.setLong(1, sender);
            statement.setLong(2, recipient);
            statement.setString(3, status);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getLong("id");
            }
        }
    }

    private long requestForeignKeyCount() throws SQLException {
        try (Statement statement = inspection.createStatement(); ResultSet result = statement.executeQuery(
            "SELECT COUNT(*) FROM pg_constraint WHERE conrelid = 'friend_requests'::regclass AND contype = 'f'"
        )) {
            assertTrue(result.next());
            return result.getLong(1);
        }
    }

    private long successfulMigrationCount(String version) throws SQLException {
        try (PreparedStatement statement = inspection.prepareStatement(
            "SELECT COUNT(*) FROM flyway_schema_history WHERE version = ? AND success"
        )) {
            statement.setString(1, version);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getLong(1);
            }
        }
    }

    private List<String> migrationHistory() throws SQLException {
        return queryStrings("SELECT version FROM flyway_schema_history WHERE success ORDER BY installed_rank");
    }

    private DomainData snapshot() throws SQLException {
        return new DomainData(
            queryStrings("SELECT row_to_json(t)::text FROM users t ORDER BY id"),
            queryStrings("SELECT row_to_json(t)::text FROM friend_requests t ORDER BY id"),
            queryStrings("SELECT row_to_json(t)::text FROM friendships t ORDER BY id")
        );
    }

    private List<String> queryStrings(String sql) throws SQLException {
        try (Statement statement = inspection.createStatement(); ResultSet result = statement.executeQuery(sql)) {
            List<String> values = new ArrayList<>();
            while (result.next()) {
                values.add(result.getString(1));
            }
            return values;
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private record DomainData(List<String> users, List<String> requests, List<String> friendships) {}
}
