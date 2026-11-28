package com.bhagwat.scm.paymentService.outbox;

import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Sends outbox payloads as plain JSON strings with its own String/String producer. It does not share the
 * application's KafkaTemplate (whose value serializer is JsonSerializer), so existing beans are untouched.
 * The producer is created on first use.
 */
@Component
public class KafkaOutboxSender implements OutboxSender, DisposableBean {

    private final String bootstrapServers;
    private final long ackTimeoutSeconds;
    private volatile KafkaTemplate<String, String> template;

    public KafkaOutboxSender(
            @Value("${spring.kafka.bootstrap-servers:localhost:9092}") String bootstrapServers,
            @Value("${payment.event-outbox.ack-timeout-seconds:15}") long ackTimeoutSeconds) {
        this.bootstrapServers = bootstrapServers;
        this.ackTimeoutSeconds = ackTimeoutSeconds;
    }

    @Override
    public void send(String topic, String key, String payload) throws Exception {
        template().send(topic, key, payload).get(ackTimeoutSeconds, TimeUnit.SECONDS);
    }

    private KafkaTemplate<String, String> template() {
        KafkaTemplate<String, String> t = template;
        if (t == null) {
            synchronized (this) {
                if (template == null) {
                    Map<String, Object> cfg = new HashMap<>();
                    cfg.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
                    cfg.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
                    cfg.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
                    cfg.put(ProducerConfig.ACKS_CONFIG, "all");
                    cfg.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
                    cfg.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, (int) (ackTimeoutSeconds * 1000));
                    cfg.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, (int) (ackTimeoutSeconds * 500));
                    template = new KafkaTemplate<>(new DefaultKafkaProducerFactory<String, String>(cfg));
                }
                t = template;
            }
        }
        return t;
    }

    @Override
    public void destroy() {
        if (template != null) template.destroy();
    }
}
