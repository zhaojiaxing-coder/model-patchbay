package com.modelpatchbay.business.faq;

import com.rabbitmq.client.*;
import jakarta.annotation.PreDestroy;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
@ConditionalOnProperty(name={"KB_ENABLED","KB_WORKER"},havingValue="true")
final class KnowledgeConsumer {
    private final Knowledge kb;
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final ConnectionFactory factory = new ConnectionFactory();
    private Connection connection;
    private Channel channel;

    KnowledgeConsumer(Knowledge kb, ObjectMapper json, JdbcTemplate db,
                      @Value("${EVAL_MQ_HOST:127.0.0.1}") String host,
                      @Value("${EVAL_MQ_PORT:5673}") int port,
                      @Value("${EVAL_PASSWORD}") String password) {
        this.kb=kb;
        this.json=json;
        this.db=db;
        factory.setHost(host);
        factory.setPort(port);
        factory.setUsername("patchbay");
        factory.setVirtualHost("patchbay");
        factory.setPassword(password);
        factory.setConnectionTimeout(2000);
        factory.setAutomaticRecoveryEnabled(false);
    }

    record Event(String event,String version,int generation) {}

    @Scheduled(fixedDelay=3000)
    synchronized void connect() throws Exception {
        if (channel!=null && channel.isOpen()) return;
        close();
        connection=factory.newConnection();
        Channel next=connection.createChannel();
        next.queueDeclare("kb.tasks.v1",true,false,false,
                Map.of("x-dead-letter-exchange","model-patchbay.kb.dlx"));
        next.basicQos(1);
        next.basicConsume("kb.tasks.v1",false,(tag,delivery) -> {
            long number=delivery.getEnvelope().getDeliveryTag();
            Event e;
            try { e=json.readValue(delivery.getBody(),Event.class); }
            catch (RuntimeException invalid) { next.basicReject(number,false); return; }
            try {
                if (e==null || !db.queryForObject("""
                    SELECT EXISTS(SELECT FROM outbox_events WHERE event_id=? AND kb_version=?
                      AND generation=? AND routing_key='kb.build.requested')
                    """,Boolean.class,e.event,e.version,e.generation)) {
                    next.basicReject(number,false);
                    return;
                }
                kb.build(e.version,e.generation);
                next.basicAck(number,false);
            } catch (RuntimeException unavailable) {
                next.abort();
            }
        }, tag -> next.abort());
        channel=next;
    }

    @PreDestroy synchronized void close() {
        if (connection!=null) connection.abort();
        channel=null;
    }
}
