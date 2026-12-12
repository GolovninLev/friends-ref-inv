package io.hackathon.config;

import java.io.IOException;
import java.io.InputStream;
import java.util.Properties;

public record AppConfig(
        ServerConfig server,
        DatabaseConfig database
) {

    public static AppConfig load() {
        Properties properties = new Properties();

        try (InputStream input = AppConfig.class
                .getClassLoader()
                .getResourceAsStream("application.properties")) {

            if (input == null) {
                throw new IllegalStateException(
                        "application.properties not found"
                );
            }

            properties.load(input);

        } catch (IOException exception) {
            throw new IllegalStateException(
                    "Failed to load application.properties",
                    exception
            );
        }

        ServerConfig serverConfig = new ServerConfig(
                getValue(
                        properties,
                        "server.host",
                        "SERVER_HOST",
                        "0.0.0.0"
                ),

                getIntValue(
                        properties,
                        "server.port",
                        "SERVER_PORT",
                        8080
                )
        );

        DatabaseConfig databaseConfig = new DatabaseConfig(
                getValue(
                        properties,
                        "database.url",
                        "DB_URL",
                        "jdbc:postgresql://localhost:5432/referral"
                ),

                getValue(
                        properties,
                        "database.username",
                        "DB_USERNAME",
                        "postgres"
                ),

                getValue(
                        properties,
                        "database.password",
                        "DB_PASSWORD",
                        ""
                ),

                getIntValue(
                        properties,
                        "database.pool-size",
                        "DB_POOL_SIZE",
                        10
                )
        );

        validate(serverConfig, databaseConfig);

        return new AppConfig(serverConfig, databaseConfig);
    }

    private static String getValue(
            Properties properties,
            String propertyKey,
            String environmentKey,
            String defaultValue
    ) {
        String environmentValue = System.getenv(environmentKey);

        if (environmentValue != null && !environmentValue.isBlank()) {
            return environmentValue;
        }

        return properties.getProperty(propertyKey, defaultValue);
    }

    private static int getIntValue(
            Properties properties,
            String propertyKey,
            String environmentKey,
            int defaultValue
    ) {
        String value = getValue(
                properties,
                propertyKey,
                environmentKey,
                String.valueOf(defaultValue)
        );

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            throw new IllegalStateException(
                    "Invalid integer configuration: " + propertyKey,
                    exception
            );
        }
    }

    private static void validate(
            ServerConfig server,
            DatabaseConfig database
    ) {
        if (server.port() < 1 || server.port() > 65535) {
            throw new IllegalStateException("Invalid server port");
        }

        if (database.maximumPoolSize() < 1) {
            throw new IllegalStateException("Invalid database pool size");
        }

        if (database.jdbcUrl().isBlank()) {
            throw new IllegalStateException("Database URL must not be blank");
        }
    }
}