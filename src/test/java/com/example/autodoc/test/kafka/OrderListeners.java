package com.example.autodoc.test.kafka;

import com.example.autodoc.FlowStep;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

@Component
public class OrderListeners {

    private final Stock stock;
    private final KafkaTemplate<String, Order> template;

    public OrderListeners(Stock stock, KafkaTemplate<String, Order> template) {
        this.stock = stock;
        this.template = template;
    }

    @FlowStep(action = "Handle new orders", participant = Ids.ORDERS)
    @KafkaListener(id = "created", topics = "orders.created", batch = "true")
    public void created(List<ConsumerRecord<String, Order>> records) {
        for (ConsumerRecord<String, Order> record : records) {
            stock.reserve(record.value());
            template.send("orders.reserved", record.key(), record.value());
        }
    }

    @FlowStep(action = "Handle cancelled order", participant = Ids.ORDERS, note = "Order #{#key}")
    @KafkaListener(id = "cancelled", topics = "${topics.cancelled}")
    public void cancelled(@Payload Order order, @Header(KafkaHeaders.RECEIVED_KEY) String key) {
        template.send("orders.released", key, order);
    }
}
