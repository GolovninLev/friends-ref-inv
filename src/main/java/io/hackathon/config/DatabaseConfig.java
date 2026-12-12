package io.hackathon.config;

public record DatabaseConfig(
        String jdbcUrl,
        String username,
        String password,
        int maximumPoolSize
) {
}