package br.com.scriptping.aggregation;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationAutoConfiguration;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import static org.assertj.core.api.Assertions.assertThat;

class AggregateMigrationInitializerTests {
    @Test
    void exposesLegacyHistoryWithoutCopyBeforeDatabaseDependentBeansAreInitialized() {
        var source = new DriverManagerDataSource(
                "jdbc:h2:mem:aggregate-startup;MODE=PostgreSQL;DB_CLOSE_DELAY=-1", "sa", "");
        var jdbc = new JdbcTemplate(source);
        jdbc.execute("""
            CREATE TABLE ping_minute (
                host_id VARCHAR(255) NOT NULL, target VARCHAR(255) NOT NULL, minute_at BIGINT NOT NULL,
                total_pings BIGINT NOT NULL, healthy BIGINT NOT NULL, degraded BIGINT NOT NULL,
                lost BIGINT NOT NULL, errors BIGINT NOT NULL, latency_sum DOUBLE PRECISION NOT NULL,
                last_sample_at BIGINT NOT NULL, PRIMARY KEY(host_id,target,minute_at)
            )
            """);
        jdbc.update("INSERT INTO ping_minute VALUES('a','127.0.0.1',60000,1,1,0,0,0,10,60000)");
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SqlInitializationAutoConfiguration.class))
                .withUserConfiguration(AggregateMigrationInitializer.class, ObserverConfiguration.class)
                .withBean(DataSource.class, () -> source)
                .withPropertyValues("spring.sql.init.mode=always")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(Observed.class).rows()).isOne();
                    assertThat(jdbc.queryForObject("""
                        SELECT COUNT(*) FROM information_schema.tables WHERE LOWER(table_name)='ping_minute'
                        """, Long.class)).isOne();
                    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ping_aggregate", Long.class)).isZero();
                    assertThat(jdbc.queryForObject("SELECT latency_min FROM ping_aggregate_history", Double.class)).isNull();
                });
    }

    @Configuration(proxyBeanMethods = false)
    static class ObserverConfiguration {
        @Bean
        @DependsOnDatabaseInitialization
        Observed observed(DataSource dataSource) {
            return new Observed(new JdbcTemplate(dataSource).queryForObject(
                    "SELECT COUNT(*) FROM ping_aggregate_history", Long.class));
        }
    }

    record Observed(long rows) {}
}
