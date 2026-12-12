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
                .load();

        flyway.migrate();
    }
}