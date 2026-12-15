package com.example.autodoc.test;

import io.micrometer.observation.ObservationRegistry;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.producer.Callback;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.Headers;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.apache.kafka.common.serialization.Deserializer;
import org.apache.kafka.common.serialization.Serializer;
import org.springframework.beans.BeanUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.ProducerFactory;
import org.springframework.kafka.listener.BatchMessageListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.GenericMessageListener;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.mock.MockProducerFactory;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.util.ClassUtils;
import tools.jackson.databind.JsonNode;

/**
 * Delivers a Kafka scenario's messages to the {@code @KafkaListener} for their topic, and records every message
 * the app sends through a {@code ProducerFactory}. Get one by importing {@link KafkaScenarioConfiguration}.
 *
 * <p>Delivery calls the listener's own Spring Kafka adapter on the test thread, so argument conversion
 * ({@code ConsumerRecord}, {@code List<ConsumerRecord>}, {@code @Payload}, {@code @Header}) works as in production,
 * and the listener's {@code @FlowStep} is recorded. Keys and values are turned into objects by the deserializers
 * the listener's consumer factory is configured with. No broker is involved: the container's error handler,
 * retries and dead-letter topics don't run.
 */
public class KafkaScenarios {

    private static final Acknowledgment NO_ACK = () -> {
    };

    private final ApplicationContext context;
    private final List<PublishedMessage> published = new CopyOnWriteArrayList<>();

    public KafkaScenarios(ApplicationContext context) {
        this.context = context;
    }

    void clear() {
        published.clear();
    }

    /** Messages sent since the last {@link #clear()}, in the order they were sent. */
    List<PublishedMessage> published() {
        return List.copyOf(published);
    }

    /**
     * Delivers the messages to the topic's listener in one call: as a list to a batch listener, or one record
     * to a record listener. Returns what the listener threw, or null.
     */
    Throwable deliver(String topic, List<JsonNode> messages) {
        MessageListenerContainer container = container(topic);
        Object listener = container.getContainerProperties().getMessageListener();
        ConsumerFactory<?, ?> consumers = (ConsumerFactory<?, ?>) ReflectionTestUtils.getField(container, "consumerFactory");
        Deserializer<?> keys = deserializer(consumers, true);
        Deserializer<?> values = deserializer(consumers, false);
        List<ConsumerRecord<Object, Object>> records = new ArrayList<>();
        for (int i = 0; i < messages.size(); i++) {
            records.add(record(topic, i, messages.get(i), keys, values));
        }
        Object data;
        if (listener instanceof BatchMessageListener<?, ?>) {
            data = records;
        } else if (records.size() == 1) {
            data = records.get(0);
        } else {
            throw new IllegalArgumentException("The listener for " + topic
                    + " takes one record at a time; give a scenario for it exactly one message");
        }
        @SuppressWarnings("unchecked")
        GenericMessageListener<Object> target = (GenericMessageListener<Object>) listener;
        try {
            target.onMessage(data, NO_ACK, null);
            return null;
        } catch (ListenerExecutionFailedException e) {
            return e.getCause() == null ? e : e.getCause();
        } catch (RuntimeException e) {
            return e;
        }
    }

    private MessageListenerContainer container(String topic) {
        KafkaListenerEndpointRegistry registry = context.getBean(KafkaListenerEndpointRegistry.class);
        List<MessageListenerContainer> matching = registry.getListenerContainers().stream()
                .filter(c -> listensTo(c.getContainerProperties(), topic)).toList();
        if (matching.size() != 1) {
            List<String> all = registry.getListenerContainers().stream()
                    .map(c -> c.getListenerId() + " " + topics(c.getContainerProperties())).sorted().toList();
            throw new IllegalStateException((matching.isEmpty() ? "No @KafkaListener listens to " : "More than one @KafkaListener listens to ")
                    + topic + ". Listeners: " + all);
        }
        return matching.get(0);
    }

    private static boolean listensTo(ContainerProperties properties, String topic) {
        return topics(properties).contains(topic)
                || properties.getTopicPattern() != null && properties.getTopicPattern().matcher(topic).matches();
    }

    private static List<String> topics(ContainerProperties properties) {
        if (properties.getTopics() != null) {
            return Arrays.asList(properties.getTopics());
        }
        if (properties.getTopicPartitions() != null) {
            return Arrays.stream(properties.getTopicPartitions()).map(p -> p.getTopic()).distinct().toList();
        }
        return properties.getTopicPattern() == null ? List.of() : List.of(properties.getTopicPattern().pattern());
    }

    private static ConsumerRecord<Object, Object> record(String topic, int offset, JsonNode message,
                                                         Deserializer<?> keys, Deserializer<?> values) {
        Headers headers = new RecordHeaders();
        for (Map.Entry<String, JsonNode> header : message.path("headers").properties()) {
            headers.add(header.getKey(), header.getValue().asString().getBytes(StandardCharsets.UTF_8));
        }
        byte[] keyBytes = message.has("key") ? message.get("key").asString().getBytes(StandardCharsets.UTF_8) : null;
        byte[] valueBytes = text(message.get("value")).getBytes(StandardCharsets.UTF_8);
        Object key = keyBytes == null ? null : keys.deserialize(topic, headers, keyBytes);
        Object value = values.deserialize(topic, headers, valueBytes);
        if (value == null) {
            throw new IllegalStateException("The listener's value deserializer returned null for the message to "
                    + topic + "; check the value matches what the deserializer expects. Headers: " + text(headers));
        }
        return new ConsumerRecord<>(topic, 0, offset, 0L, TimestampType.CREATE_TIME, keyBytes == null ? -1 : keyBytes.length,
                valueBytes.length, key, value, headers, Optional.empty());
    }

    /** A string value is sent as its text; anything else as its JSON. */
    private static String text(JsonNode value) {
        return value.isString() ? value.asString() : value.toString();
    }

    private static Map<String, String> text(Headers headers) {
        Map<String, String> text = new LinkedHashMap<>();
        for (Header header : headers) {
            text.put(header.key(), header.value() == null ? null : new String(header.value(), StandardCharsets.UTF_8));
        }
        return text;
    }

    /**
     * The factory's own deserializer when it was given one, otherwise a new instance of the configured class,
     * configured as Kafka would.
     */
    private static Deserializer<?> deserializer(ConsumerFactory<?, ?> factory, boolean isKey) {
        Deserializer<?> given = isKey ? factory.getKeyDeserializer() : factory.getValueDeserializer();
        if (given != null) {
            return given;
        }
        Map<String, Object> config = factory.getConfigurationProperties();
        Deserializer<?> created = instance(config.get(isKey ? ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG
                : ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG), Deserializer.class);
        created.configure(config, isKey);
        return created;
    }

    private static Serializer<?> serializer(ProducerFactory<?, ?> factory, boolean isKey) {
        Serializer<?> given = isKey ? factory.getKeySerializer() : factory.getValueSerializer();
        if (given != null) {
            return given;
        }
        Map<String, Object> config = factory.getConfigurationProperties();
        Serializer<?> created = instance(config.get(isKey ? ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG
                : ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG), Serializer.class);
        created.configure(config, isKey);
        return created;
    }

    private static <T> T instance(Object classOrName, Class<T> type) {
        if (classOrName == null) {
            throw new IllegalStateException("No " + type.getSimpleName() + " is configured");
        }
        Class<?> clazz = classOrName instanceof Class<?> c ? c
                : ClassUtils.resolveClassName(classOrName.toString(), ClassUtils.getDefaultClassLoader());
        return type.cast(BeanUtils.instantiateClass(clazz));
    }

    /** A factory whose one producer records each send and never connects to a broker. */
    ProducerFactory<?, ?> recording(ProducerFactory<?, ?> factory) {
        if (factory.transactionCapable()) {
            throw new IllegalStateException("autodoc can't record a transactional ProducerFactory");
        }
        RecordingProducer producer = new RecordingProducer(serializer(factory, true), serializer(factory, false));
        return new MockProducerFactory<>(() -> producer);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private final class RecordingProducer extends MockProducer<Object, Object> {

        private final Serializer<Object> keys;
        private final Serializer<Object> values;

        RecordingProducer(Serializer<?> keys, Serializer<?> values) {
            super(true, null, (Serializer) keys, (Serializer) values);
            this.keys = (Serializer<Object>) keys;
            this.values = (Serializer<Object>) values;
        }

        @Override
        public synchronized Future<RecordMetadata> send(ProducerRecord<Object, Object> record, Callback callback) {
            Future<RecordMetadata> result = super.send(record, callback);
            String key = record.key() == null ? null
                    : new String(keys.serialize(record.topic(), record.headers(), record.key()), StandardCharsets.UTF_8);
            byte[] value = record.value() == null ? null : values.serialize(record.topic(), record.headers(), record.value());
            published.add(new PublishedMessage(record.topic(), key, text(record.headers()),
                    value == null ? null : new String(value, StandardCharsets.UTF_8)));
            context.getBean(FlowRecorder.class).published(
                    context.getBean(ObservationRegistry.class).getCurrentObservation(), record.topic());
            return result;
        }

        /** The template closes its producer after each send; this one is shared, so it stays open. */
        @Override
        public void close() {
        }

        @Override
        public void close(Duration timeout) {
        }
    }
}
