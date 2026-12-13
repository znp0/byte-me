package org.example.config;

import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.autoconfigure.flyway.FlywayProperties;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.util.Assert;

@Configuration
@Profile("prod")
public class ProductionDatabaseConfiguration {
    @Bean
    FlywayMigrationStrategy migrateWithSeparateAccount(DataSourceProperties runtime, FlywayProperties migration) {
        return flyway -> {
            Assert.hasText(runtime.getUsername(), "Missing runtime database user");
            Assert.hasText(runtime.getPassword(), "Missing runtime database password");
            Assert.hasText(migration.getUser(), "Missing Flyway user");
            Assert.hasText(migration.getPassword(), "Missing Flyway password");
            Assert.isTrue(!runtime.getUsername().equalsIgnoreCase(migration.getUser()),
                    "Flyway and the application must use separate database users");
            flyway.migrate();
        };
    }
}
