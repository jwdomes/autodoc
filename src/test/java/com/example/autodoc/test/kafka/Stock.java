package com.example.autodoc.test.kafka;

import com.example.autodoc.FlowStep;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class Stock {

    private final RestClient client;

    public Stock(@Value("${stock.base-url}") String baseUrl) {
        this.client = RestClient.create(baseUrl);
    }

    @FlowStep(action = "Reserve stock", participant = Ids.STOCK)
    public void reserve(Order order) {
        client.post().uri("/stock/reserve").body("{\"sku\":\"%s\",\"qty\":%d}".formatted(order.sku(), order.qty()))
                .header("Content-Type", "application/json").retrieve().toBodilessEntity();
    }
}
