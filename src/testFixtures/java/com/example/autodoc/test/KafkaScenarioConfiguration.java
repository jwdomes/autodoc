package com.example.autodoc.test;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.mock.MockProducerFactory;

/**
 * Import next to {@link FlowRecorderConfiguration} in a scenario test whose app uses Kafka. Provides
 * {@link KafkaScenarios}, and swaps every {@code ProducerFactory} bean for one that records each send instead of
 * connecting to a broker. Also set {@code spring.kafka.listener.auto-startup=false}, so listener containers don't
 * try to connect either.
 */
@TestConfiguration(proxyBeanMethods = false)
public class KafkaScenarioConfiguration {

    @Bean
    KafkaScenarios kafkaScenarios(ApplicationContext context) {
        return new KafkaScenarios(context);
    }

    @Bean
    static BeanPostProcessor autodocRecordingProducers(ObjectProvider<KafkaScenarios> kafka) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String name) {
                return bean instanceof ProducerFactory<?, ?> factory && !(bean instanceof MockProducerFactory<?, ?>)
                        ? kafka.getObject().recording(factory) : bean;
            }
        };
    }
}
