package com.modelpatchbay.business.evaluation;

import com.rabbitmq.client.*;

import jakarta.annotation.PreDestroy;

import lombok.ToString;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@ConditionalOnProperty(name = "EVAL_RELAY", havingValue = "true")
public class EvaluationOutboxRelay {
    private static final String EXCHANGE = "model-patchbay.tasks";
    private static final String DLX = EXCHANGE + ".dlx";
    private static final String TASK_QUEUE = "evaluation.tasks.v1";
    private static final String DEAD_QUEUE = "evaluation.dead.v1";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final ConnectionFactory factory = new ConnectionFactory();
    private Connection connection;

    public EvaluationOutboxRelay(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            @Value("${EVAL_MQ_HOST:127.0.0.1}") String host,
            @Value("${EVAL_MQ_PORT:5673}") int port,
            @Value("${EVAL_PASSWORD}") String password) {
        this.jdbc = jdbc;
        this.tx = tx;
        factory.setHost(host);
        factory.setPort(port);
        factory.setVirtualHost("patchbay");
        factory.setUsername("patchbay");
        factory.setPassword(password);
        factory.setConnectionTimeout(2000);
        factory.setAutomaticRecoveryEnabled(false);
    }

    @lombok.Value
    @ToString(exclude = "token")
    static class Event {
        String id;
        String job;
        int generation;
        String routingKey;
        byte[] payload;
        String token;
        int attempts;
    }

    private Event take() {
        Event event =
                jdbc.query(
                        """
                WITH candidate AS (
                    SELECT event_id FROM outbox_events WHERE published_at IS NULL
                      AND suspended_at IS NULL AND available_at<=now()
                      AND (lease_until IS NULL OR lease_until<now())
                    ORDER BY available_at LIMIT 1 FOR UPDATE SKIP LOCKED
                )
                UPDATE outbox_events e SET lease_until=now()+interval '30 seconds',
                    publish_token=gen_random_uuid(),publish_attempts=publish_attempts+1
                FROM candidate c WHERE e.event_id=c.event_id
                RETURNING e.event_id,job_id,generation,routing_key,payload::text,publish_token,publish_attempts
                """,
                        rs ->
                                rs.next()
                                        ? new Event(
                                                rs.getString(1),
                                                rs.getString(2),
                                                rs.getInt(3),
                                                rs.getString(4),
                                                rs.getString(5).getBytes(StandardCharsets.UTF_8),
                                                rs.getString(6),
                                                rs.getInt(7))
                                        : null);
        if (event != null && "evaluation.retry".equals(event.getRoutingKey())) {
            jdbc.update(
                    """
                    UPDATE evaluation_jobs SET status='QUEUED',updated_at=now(),next_attempt_at=NULL
                    WHERE job_id=? AND generation=? AND status='RETRY_WAIT' AND next_attempt_at<=now()
                    """,
                    event.getJob(),
                    event.getGeneration());
        }
        return event;
    }

    @Scheduled(fixedDelay = 500)
    public void publishPending() {
        for (int i = 0; i < 20; i++) {
            Event event = tx.execute(status -> take());
            if (event == null) return;
            try {
                send(event);
            } catch (Exception failure) {
                String reason = failure.getClass().getSimpleName();
                jdbc.update(
                        """
                        UPDATE outbox_events SET lease_until=NULL,publish_token=NULL,last_error=?,
                        available_at=now()+? * interval '1 second',
                        suspended_at=CASE WHEN publish_attempts>=10 THEN now() END
                        WHERE event_id=? AND publish_token::text=?
                        """,
                        reason,
                        Math.min(60, 1 << Math.min(6, event.getAttempts())),
                        event.getId(),
                        event.getToken());
                LoggerFactory.getLogger(getClass())
                        .warn(
                                "relay event={} attempt={} error={} suspended={}",
                                event.getId(),
                                event.getAttempts(),
                                reason,
                                event.getAttempts() >= 10);
                return;
            }
            jdbc.update(
                    """
                    UPDATE outbox_events SET published_at=now(),lease_until=NULL,
                    publish_token=NULL,last_error=NULL WHERE event_id=? AND publish_token::text=?
                    """,
                    event.getId(),
                    event.getToken());
        }
    }

    private void send(Event event) throws Exception {
        if (connection == null || !connection.isOpen()) {
            close();
            connection = factory.newConnection();
            try (Channel ch = connection.createChannel()) {
                ch.exchangeDeclare(EXCHANGE, "topic", true);
                ch.exchangeDeclare(DLX, "topic", true);
                ch.queueDeclare(DEAD_QUEUE, true, false, false, null);
                ch.queueBind(DEAD_QUEUE, DLX, "#");
                ch.queueDeclare(
                        TASK_QUEUE, true, false, false, Map.of("x-dead-letter-exchange", DLX));
                ch.queueBind(TASK_QUEUE, EXCHANGE, "evaluation.#");
                ch.exchangeDeclare("model-patchbay.kb.dlx", "topic", true);
                ch.queueDeclare("kb.dead.v1", true, false, false, null);
                ch.queueBind("kb.dead.v1", "model-patchbay.kb.dlx", "#");
                ch.queueDeclare(
                        "kb.tasks.v1",
                        true,
                        false,
                        false,
                        Map.of("x-dead-letter-exchange", "model-patchbay.kb.dlx"));
                ch.queueBind("kb.tasks.v1", EXCHANGE, "kb.build.requested");
            } catch (Exception ex) {
                close();
                throw ex;
            }
        }
        try (Channel ch = connection.createChannel()) {
            ch.confirmSelect();
            var returned = new AtomicBoolean();
            ch.addReturnListener(message -> returned.set(true));
            var props =
                    new AMQP.BasicProperties.Builder()
                            .contentType("application/json")
                            .deliveryMode(2)
                            .messageId(event.getId())
                            .build();
            String exchange =
                    switch (event.getRoutingKey()) {
                        case "evaluation.dead" -> DLX;
                        case "kb.dead" -> "model-patchbay.kb.dlx";
                        default -> EXCHANGE;
                    };
            ch.basicPublish(exchange, event.getRoutingKey(), true, props, event.getPayload());
            ch.waitForConfirmsOrDie(5000);
            if (returned.get()) throw new Unroutable();
        }
    }

    private static class Unroutable extends Exception {}

    @PreDestroy
    void close() {
        if (connection != null) connection.abort();
        connection = null;
    }
}
