package com.crmji.shared;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

@Configuration
@EnableConfigurationProperties(DataSourceProperties.class)
public class DbConfig {
    @Bean @Primary
    DataSource dataSource(DataSourceProperties p, @Value("${crm.db.pool-size:10}") int pool) {
        HikariDataSource h = p.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        h.setMaximumPoolSize(pool);
        h.setPoolName("crm-app");
        return new TenantAwareDataSource(h);
    }
}
