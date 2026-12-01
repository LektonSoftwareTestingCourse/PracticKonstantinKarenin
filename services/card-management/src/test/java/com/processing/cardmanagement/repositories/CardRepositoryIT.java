package com.processing.cardmanagement.repositories;

import com.processing.cardmanagement.exceptions.PanCollisionException;
import com.processing.cardmanagement.mappers.CardExpiryDateMapper;
import com.processing.cardmanagement.mappers.CardPersistenceMapperImpl;
import com.processing.cardmanagement.models.Card;
import com.processing.cardmanagement.models.CardStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.YearMonth;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DataJpaTest(properties = "spring.jpa.hibernate.ddl-auto=validate")
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Import({CardRepositoryPersistenceAdapter.class, CardPersistenceMapperImpl.class, CardExpiryDateMapper.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@Testcontainers
class CardRepositoryIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Autowired
    private CardRepository repository;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private TransactionTemplate transaction;

    @BeforeEach
    void clearCards() {
        jdbc.execute("TRUNCATE TABLE cards RESTART IDENTITY CASCADE");
    }

    @Test
    void preservesAllFieldsAfterCommit() {
        Card card = newCard(uniquePan());

        transaction.executeWithoutResult(status -> repository.create(card));

        assertCommittedCard(card);
    }

    @Test
    void rejectsAnotherActiveCardWithTheSamePan() {
        Card original = newCard(uniquePan());
        transaction.executeWithoutResult(status -> repository.create(original));

        Card duplicate = newCard(original.pan());
        assertThatThrownBy(() -> transaction.executeWithoutResult(status -> repository.create(duplicate)))
                .isInstanceOf(PanCollisionException.class);

        assertCommittedCard(original);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM cards WHERE pan = ?", Long.class, original.pan()))
                .isEqualTo(1L);
    }

    @Test
    void reusesPanAfterTheOriginalCardIsDeleted() {
        Card original = newCard(uniquePan());
        transaction.executeWithoutResult(status -> repository.create(original));
        transaction.executeWithoutResult(status -> repository.update(original.deleted()));

        Card replacement = newCard(original.pan());
        transaction.executeWithoutResult(status -> repository.create(replacement));

        assertCommittedCard(replacement);
        assertThat(jdbc.queryForList("SELECT status FROM cards WHERE pan = ?", String.class, original.pan()))
                .containsExactlyInAnyOrder("ACTIVE", "DELETED");
    }

    private void assertCommittedCard(Card expected) {
        Optional<Card> stored = transaction.execute(status -> repository.findByPan(expected.pan()));
        assertThat(stored).hasValueSatisfying(card -> assertThat(card).usingRecursiveComparison()
                .withComparatorForType(BigDecimal::compareTo, BigDecimal.class)
                .isEqualTo(expected));
    }

    private static Card newCard(String pan) {
        return new Card(UUID.randomUUID(), pan, "400000", "INTEGRATION TEST", YearMonth.of(2030, 7),
                CardStatus.ACTIVE, "643", new BigDecimal("123456"), new BigDecimal("987654"),
                new BigDecimal("432198"), "ISS001", Instant.parse("2026-01-15T10:30:00Z"));
    }

    private static String uniquePan() {
        return String.format(Locale.ROOT, "400000%010d", ThreadLocalRandom.current().nextLong(10_000_000_000L));
    }
}
