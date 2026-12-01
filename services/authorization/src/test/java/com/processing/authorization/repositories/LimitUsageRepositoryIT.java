package com.processing.authorization.repositories;

import com.processing.authorization.entities.LimitUsage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class LimitUsageRepositoryIT {

    private static final LocalDate DATE = LocalDate.of(2026, 1, 15);
    private static final BigDecimal DAILY_LIMIT = new BigDecimal("100.00");
    private static final BigDecimal MONTHLY_LIMIT = new BigDecimal("500.00");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private LimitUsageRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @BeforeEach
    void clearUsage() {
        jdbc.execute("TRUNCATE TABLE limit_usage RESTART IDENTITY CASCADE");
    }

    @Test
    void insertsFirstUsage() {
        String pan = uniquePan();

        assertThat(addUsage(pan, "35.25")).isEqualTo(1);

        assertUsage(readUsage(pan), pan, "35.25");
    }

    @Test
    void updatesTheSameRowUpToTheDailyLimit() {
        String pan = uniquePan();
        assertThat(addUsage(pan, "35.25")).isEqualTo(1);
        LimitUsage original = readUsage(pan);

        assertThat(addUsage(pan, "64.75")).isEqualTo(1);

        LimitUsage updated = readUsage(pan);
        assertThat(updated.getId()).isEqualTo(original.getId());
        assertUsage(updated, pan, "100.00");
    }

    @Test
    void leavesUsageUnchangedWhenTheDailyLimitWouldBeExceeded() {
        String pan = uniquePan();
        assertThat(addUsage(pan, "99.99")).isEqualTo(1);
        LimitUsage original = readUsage(pan);

        assertThat(addUsage(pan, "0.02")).isZero();

        assertThat(readUsage(pan)).usingRecursiveComparison().isEqualTo(original);
    }

    private int addUsage(String pan, String amount) {
        return transaction.execute(status ->
                repository.upsertLimitUsage(pan, DATE, new BigDecimal(amount), DAILY_LIMIT, MONTHLY_LIMIT));
    }

    private LimitUsage readUsage(String pan) {
        List<LimitUsage> rows = transaction.execute(status -> repository.findAll());
        assertThat(rows).singleElement().satisfies(row -> {
            assertThat(row.getPan()).isEqualTo(pan);
            assertThat(row.getUsageDate()).isEqualTo(DATE);
        });
        return rows.getFirst();
    }

    private static void assertUsage(LimitUsage usage, String pan, String amount) {
        assertThat(usage.getId()).isNotNull();
        assertThat(usage.getPan()).isEqualTo(pan);
        assertThat(usage.getDailyAmount()).isEqualByComparingTo(amount);
        assertThat(usage.getMonthlyAmount()).isEqualByComparingTo(amount);
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
