package com.example.autodoc.test.kafka;

import io.micrometer.observation.ObservationRegistry;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

@SpringBootConfiguration
@EnableAutoConfiguration
@Import({OrderListeners.class, Stock.class})
public class KafkaApp {

    // Apps get this from Boot's observation support (actuator); this test app has no actuator
    @Bean
    ObservationRegistry observationRegistry() {
        return ObservationRegistry.create();
    }
}
