package io.brightwater.memberapi;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class DatabaseConfig {
    @Bean
    DataSource dataSource(
            @Value("${DATABASE_URL:}") String databaseUrl,
            @Value("${spring.datasource.url}") String localUrl,
            @Value("${spring.datasource.username}") String localUser,
            @Value("${spring.datasource.password}") String localPassword) {
        HikariConfig config = new HikariConfig();
        if (databaseUrl.isBlank()) {
            config.setJdbcUrl(localUrl);
            config.setUsername(localUser);
            config.setPassword(localPassword);
        } else {
            URI uri = URI.create(databaseUrl);
            if (!("postgres".equals(uri.getScheme()) || "postgresql".equals(uri.getScheme()))
                    || uri.getHost() == null || uri.getRawUserInfo() == null) {
                throw new IllegalArgumentException("DATABASE_URL must be a PostgreSQL connection URL");
            }
            String[] credentials = uri.getRawUserInfo().split(":", 2);
            int port = uri.getPort() < 0 ? 5432 : uri.getPort();
            String query = uri.getRawQuery() == null ? "" : "?" + uri.getRawQuery();
            config.setJdbcUrl("jdbc:postgresql://" + uri.getHost() + ":" + port + uri.getRawPath() + query);
            config.setUsername(decode(credentials[0]));
            config.setPassword(credentials.length == 2 ? decode(credentials[1]) : "");
        }
        config.setMaximumPoolSize(10);
        return new HikariDataSource(config);
    }

    private static String decode(String value) {
        return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
    }
}
