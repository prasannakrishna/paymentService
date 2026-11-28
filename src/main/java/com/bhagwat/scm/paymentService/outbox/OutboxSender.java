package com.bhagwat.scm.paymentService.outbox;

/** Delivers one outbox row to the broker and returns only after the broker acknowledged it. */
public interface OutboxSender {
    void send(String topic, String key, String payload) throws Exception;
}
