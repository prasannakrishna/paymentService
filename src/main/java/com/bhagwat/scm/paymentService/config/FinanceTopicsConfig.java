package com.bhagwat.scm.paymentService.config;

import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;

import java.util.Arrays;

/**
 * Declares the topics this service produces and consumes (plus the consumed topics' dead-letter topics), so they
 * exist before listeners subscribe and before Kafka Streams starts. Kafka's KafkaAdmin creates missing topics at
 * startup and leaves existing ones untouched. Other services may declare the same topics; that is harmless.
 */
@Configuration
public class FinanceTopicsConfig {

    static final String[] TOPICS = {
                "payment.success.events",
                "payment.collected",
                "payment.customer.transactions",
                "payment.org.transactions",
                "payment.dead.letter",
                "customer-events",
                "customer-events.DLT"
    };

    @Bean
    public KafkaAdmin.NewTopics financeTopics(@Value("${commart.kafka.topic-partitions:3}") int partitions,
                                              @Value("${commart.kafka.topic-replicas:1}") short replicas) {
        return new KafkaAdmin.NewTopics(Arrays.stream(TOPICS)
                .map(t -> TopicBuilder.name(t).partitions(partitions).replicas(replicas).build())
                .toArray(NewTopic[]::new));
    }
}
