package com.processing.transactionlogger.listener;

import com.processing.common.dto.transactionlogger.TransactionRequest;
import com.processing.common.dto.transactionlogger.TransactionStatus;
import com.processing.transactionlogger.config.RabbitMQConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessagePostProcessor;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.rabbit.listener.AbstractMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.amqp.support.converter.SimpleMessageConverter;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.RabbitMQContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

import static com.processing.transactionlogger.config.RabbitMQConfig.DLQ_QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.EXCHANGE;
import static com.processing.transactionlogger.config.RabbitMQConfig.QUEUE;
import static com.processing.transactionlogger.config.RabbitMQConfig.ROUTING_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers
class TransactionLogDlqIT {

    @Container
    @ServiceConnection
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");

    @Container
    @ServiceConnection
    static final RabbitMQContainer RABBIT = new RabbitMQContainer("rabbitmq:3.13-management");

    @Autowired
    private AmqpAdmin admin;

    @Autowired
    private RabbitTemplate rabbit;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private RabbitListenerEndpointRegistry listeners;

    @BeforeEach
    void clearState() {
        jdbc.execute("TRUNCATE TABLE transactions RESTART IDENTITY CASCADE");
        admin.purgeQueue(QUEUE);
        admin.purgeQueue(DLQ_QUEUE);
    }

    @Test
    void deadLettersMalformedJsonOnFirstDeliveryAndProcessesTheNextMessage() {
        String messageId = UUID.randomUUID().toString();
        byte[] malformedJson = "{\"rrn\":".getBytes(StandardCharsets.UTF_8);
        Message poison = MessageBuilder.withBody(malformedJson)
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setMessageId(messageId)
                .build();

        assertThat(listeners.getListenerContainers()).hasSize(1);
        var container = (AbstractMessageListenerContainer) listeners.getListenerContainers().iterator().next();
        AtomicInteger deliveries = new AtomicInteger();
        MessagePostProcessor observeDelivery = message -> {
            if (messageId.equals(message.getMessageProperties().getMessageId())) {
                deliveries.incrementAndGet();
            }
            return message;
        };
        container.addAfterReceivePostProcessors(observeDelivery);
        try {
            rabbit.send(EXCHANGE, ROUTING_KEY, poison);

            Message deadLetter = await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100))
                    .until(() -> rabbit.receive(DLQ_QUEUE), message -> message != null);
            assertThat(deadLetter.getBody()).isEqualTo(malformedJson);
            assertThat(deadLetter.getMessageProperties().getMessageId()).isEqualTo(messageId);
            assertThat(deadLetter.getMessageProperties().getXDeathHeader()).singleElement().satisfies(death -> {
                assertThat(death.get("reason")).isEqualTo("rejected");
                assertThat(death.get("queue")).isEqualTo(QUEUE);
                assertThat(((Number) death.get("count")).longValue()).isEqualTo(1L);
            });
            assertThat(deliveries.get()).isEqualTo(1);
            assertThat(admin.getQueueInfo(QUEUE).getMessageCount()).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM transactions", Long.class)).isZero();

            TransactionRequest valid = newTransaction();
            rabbit.convertAndSend(EXCHANGE, ROUTING_KEY, valid);

            await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(100)).untilAsserted(() ->
                    assertThat(jdbc.queryForList("SELECT id FROM transactions WHERE rrn = ?", UUID.class, valid.rrn()))
                            .containsExactly(valid.id()));
            assertThat(admin.getQueueInfo(DLQ_QUEUE).getMessageCount()).isZero();
        } finally {
            container.removeAfterReceivePostProcessor(observeDelivery);
        }
    }

    private static TransactionRequest newTransaction() {
        var random = ThreadLocalRandom.current();
        String rrn = String.format(Locale.ROOT, "%012d", random.nextLong(1_000_000_000_000L));
        String stan = String.format(Locale.ROOT, "%06d", random.nextInt(1_000_000));
        String pan = String.format(Locale.ROOT, "400000%010d", random.nextLong(10_000_000_000L));
        Instant now = Instant.now();
        return new TransactionRequest(UUID.randomUUID(), "0100", stan, rrn, pan, "000000",
                new BigDecimal("125.00"), "643", "TERM0001", "POS", "MERCH0000000002", "5045",
                "ACQ002", "ISS001", new BigDecimal("7.00"), TransactionStatus.APPROVED,
                null, "123456", 10, now, now);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class LoggerTestConfiguration {

        @Bean
        Declarables deadLetterTopology() {
            var exchange = new DirectExchange(RabbitMQConfig.DLX_EXCHANGE);
            var queue = QueueBuilder.durable(DLQ_QUEUE).ttl(60_000).build();
            var binding = BindingBuilder.bind(queue).to(exchange).with(RabbitMQConfig.DLQ_ROUTING_KEY);
            return new Declarables(exchange, queue, binding);
        }

        @Bean
        SimpleMessageConverter transactionMessageConverter() {
            var converter = new SimpleMessageConverter();
            converter.addAllowedListPatterns(TransactionRequest.class.getName(), TransactionStatus.class.getName(),
                    "java.lang.Enum", "java.math.*", "java.time.*", "java.util.UUID");
            return converter;
        }
    }
}
