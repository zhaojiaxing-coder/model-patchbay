package com.modelpatchbay.business.faq;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.rabbitmq.client.*;

import jakarta.annotation.PreDestroy;

import lombok.AllArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import tools.jackson.databind.ObjectMapper;

import java.util.Map;

@Component
@ConditionalOnProperty(
        name = {"KB_ENABLED", "KB_WORKER"},
        havingValue = "true")
final class KnowledgeBuildConsumer {
    private final KnowledgeIndexBuilder builder;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final ConnectionFactory factory = new ConnectionFactory();
    private Connection connection;
    private Channel channel;

    KnowledgeBuildConsumer(
            KnowledgeIndexBuilder builder,
            ObjectMapper json,
            JdbcTemplate db,
            @Value("${EVAL_MQ_HOST:127.0.0.1}") String host,
            @Value("${EVAL_MQ_PORT:5673}") int port,
            @Value("${EVAL_PASSWORD}") String password) {
        this.builder = builder;
        this.json = json;
        this.db = db;
        factory.setHost(host);
        factory.setPort(port);
        factory.setUsername("patchbay");
        factory.setVirtualHost("patchbay");
        factory.setPassword(password);
        factory.setConnectionTimeout(2000);
        factory.setAutomaticRecoveryEnabled(false);
    }

    @lombok.Value
    @AllArgsConstructor(onConstructor_ = @JsonCreator)
    static class BuildEvent {
        String event;
        String version;
        int generation;
    }

    @Scheduled(fixedDelay = 3000)
    synchronized void connect() throws Exception {
        if (channel != null && channel.isOpen()) return;
        close();
        connection = factory.newConnection();
        Channel next = connection.createChannel();
        next.queueDeclare(
                "kb.tasks.v1",
                true,
                false,
                false,
                Map.of("x-dead-letter-exchange", "model-patchbay.kb.dlx"));
        next.basicQos(1);
        next.basicConsume(
                "kb.tasks.v1",
                false,
                (tag, delivery) -> {
                    long number = delivery.getEnvelope().getDeliveryTag();
                    BuildEvent event;
                    try {
                        event = json.readValue(delivery.getBody(), BuildEvent.class);
                    } catch (RuntimeException invalid) {
                        next.basicReject(number, false);
                        return;
                    }
                    try {
                        if (event == null
                                || !db.queryForObject(
                                        """
                    SELECT EXISTS(SELECT FROM outbox_events WHERE event_id=? AND kb_version=?
                      AND generation=? AND routing_key='kb.build.requested')
                    """,
                                        Boolean.class,
                                        event.event,
                                        event.version,
                                        event.generation)) {
                            next.basicReject(number, false);
                            return;
                        }
                        builder.build(event.version, event.generation);
                        next.basicAck(number, false);
                    } catch (RuntimeException unavailable) {
                        next.abort();
                    }
                },
                tag -> next.abort());
        channel = next;
    }

    @PreDestroy
    synchronized void close() {
        if (connection != null) connection.abort();
        channel = null;
    }
}
