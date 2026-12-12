package io.hackathon.database;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.hackathon.config.DatabaseConfig;

public final class DataSourceFactory {

    private DataSourceFactory() {}

    public static HikariDataSource create(DatabaseConfig databaseConfig) {
        HikariConfig config = new HikariConfig();

        config.setJdbcUrl(databaseConfig.jdbcUrl());
        config.setUsername(databaseConfig.username());
        config.setPassword(databaseConfig.password());

        config.setMaximumPoolSize(databaseConfig.maximumPoolSize());
        config.setMinimumIdle(2);

        config.setPoolName("HackathonDatabasePool");

        config.setConnectionTimeout(10_000);
        config.setValidationTimeout(5_000);

        return new HikariDataSource(config);
    }
}
