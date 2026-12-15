package com.evora.config;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public final class PostgresDataSourceFactory {
    private PostgresDataSourceFactory() {
    }

    public static HikariDataSource create(String jdbcUrl, String username, String password, int poolSize) {
        HikariConfig hikariConfig = new HikariConfig();
        hikariConfig.setJdbcUrl(jdbcUrl);
        hikariConfig.setUsername(username);
        hikariConfig.setPassword(password);
        int boundedPool = Math.max(2, poolSize);
        hikariConfig.setMaximumPoolSize(boundedPool);
        hikariConfig.setMinimumIdle(Math.min(2, boundedPool));
        hikariConfig.setPoolName("evora-postgres-pool");
        hikariConfig.setAutoCommit(true);
        hikariConfig.setConnectionTimeout(10_000);
        hikariConfig.setIdleTimeout(60_000);
        hikariConfig.setMaxLifetime(600_000);
        return new HikariDataSource(hikariConfig);
    }
}
