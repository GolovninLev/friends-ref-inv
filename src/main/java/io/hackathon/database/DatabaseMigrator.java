package io.hackathon.database;

import org.flywaydb.core.Flyway;

import javax.sql.DataSource;

public final class DatabaseMigrator {

    private static final String MIGRATIONS_LOCATION = "classpath:db/migration";

    private DatabaseMigrator() {}

    public static void migrate(DataSource dataSource) {
        Flyway flyway = Flyway.configure()
                .dataSource(dataSource)
                .locations(MIGRATIONS_LOCATION)
                .validateMigrationNaming(true)
                // Командные диапазоны допускают появление V101 после уже применённой V200.
                .outOfOrder(true)
                .load();

        flyway.migrate();
    }
}
