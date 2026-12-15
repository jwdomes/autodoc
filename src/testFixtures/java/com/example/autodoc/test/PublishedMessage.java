package com.example.autodoc.test;

import java.util.Map;

/**
 * A Kafka message the app sent during a scenario, as text: the key, headers and value as their serializers wrote
 * them. Kept free of Kafka types, so apps without Kafka never load them.
 */
record PublishedMessage(String topic, String key, Map<String, String> headers, String value) {
}
