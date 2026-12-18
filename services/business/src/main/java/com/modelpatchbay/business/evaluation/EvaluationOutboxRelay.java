package com.modelpatchbay.business.evaluation;

import com.modelpatchbay.business.evaluation.model.OutboxTakenEvent;
import com.modelpatchbay.business.evaluation.persistence.EvaluationMapper;
import com.rabbitmq.client.*;

import jakarta.annotation.PreDestroy;

import lombok.ToString;

import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
    private final EvaluationMapper evalMapper;
    private final TransactionTemplate tx;
    private final ConnectionFactory factory = new ConnectionFactory();
    private Connection connection;

    public EvaluationOutboxRelay(
            EvaluationMapper evalMapper,
            TransactionTemplate tx,
            @Value("${EVAL_MQ_HOST:127.0.0.1}") String host,
            @Value("${EVAL_MQ_PORT:5673}") int port,
            @Value("${EVAL_PASSWORD}") String password) {
        this.evalMapper = evalMapper;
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
        OutboxTakenEvent taken = evalMapper.takeOutboxEvent();
        if (taken == null) {
            return null;
        }
        Event event =
                new Event(
                        taken.getEventId(),
                        taken.getJobId(),
                        taken.getGeneration(),
                        taken.getRoutingKey(),
                        taken.getPayloadText().getBytes(StandardCharsets.UTF_8),
                        taken.getPublishToken(),
                        taken.getPublishAttempts());
        if ("evaluation.retry".equals(event.getRoutingKey())) {
            evalMapper.promoteRetryJobToQueued(event.getJob(), event.getGeneration());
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
                evalMapper.failOutboxPublish(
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
            evalMapper.markOutboxPublished(event.getId(), event.getToken());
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
