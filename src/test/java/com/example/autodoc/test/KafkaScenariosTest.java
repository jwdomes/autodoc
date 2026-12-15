package com.example.autodoc.test;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.autodoc.test.kafka.Ids;
import com.example.autodoc.test.kafka.KafkaApp;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Runs Kafka scenarios against a small app: a batch listener, a record listener, a REST call and KafkaTemplate. */
@SpringBootTest(classes = KafkaApp.class, webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "autodoc.observations.enabled=true",
        "topics.cancelled=orders.cancelled",
        "spring.kafka.listener.auto-startup=false",
        "spring.kafka.consumer.value-deserializer=org.springframework.kafka.support.serializer.JacksonJsonDeserializer",
        "spring.kafka.consumer.properties.spring.json.value.default.type=com.example.autodoc.test.kafka.Order",
        "spring.kafka.producer.value-serializer=org.springframework.kafka.support.serializer.JacksonJsonSerializer",
        "spring.kafka.producer.properties.spring.json.add.type.headers=false"})
@Import({FlowRecorderConfiguration.class, KafkaScenarioConfiguration.class})
class KafkaScenariosTest {

    @RegisterExtension
    static WireMockExtension downstream = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true))
            .build();

    @DynamicPropertySource
    static void urls(DynamicPropertyRegistry registry) {
        registry.add("stock.base-url", downstream::baseUrl);
    }

    private static final Map<String, String> LABELS = Map.of(Ids.ORDERS, "Orders", Ids.STOCK, "Stock");

    private static final String STOCK_OK = """
            {"request": {"method": "POST", "urlPath": "/stock/reserve"}, "response": {"status": 200}}""";

    @TempDir
    Path dir;

    @Autowired
    FlowRecorder recorder;

    @Autowired
    KafkaScenarios kafka;

    @Test
    void aBatchListenerFlowStartsFromKafkaAndShowsWhatItPublished() throws Exception {
        run("created", """
                {"description": "New orders reserve stock",
                 "messages": [
                   {"topic": "orders.created", "key": "A1", "value": {"id": "A1", "sku": "SKU-1", "qty": 2}},
                   {"topic": "orders.created", "key": "A2", "value": {"id": "A2", "sku": "SKU-2", "qty": 1}}],
                 "stubs": [%s],
                 "expect": {
                   "calls": [{"request": {"method": "POST", "urlPath": "/stock/reserve"}, "count": 2}],
                   "messages": [
                     {"topic": "orders.reserved", "count": 2, "why": "Fulfilment needs reserved orders"},
                     {"topic": "orders.reserved",
                      "bodyPatterns": [{"matchesJsonPath": {"expression": "$.sku", "equalTo": "SKU-2"}}]}]}}
                """.formatted(STOCK_OK));

        assertThat(doc("created.mmd")).isEqualTo("""
                sequenceDiagram
                    %% New orders reserve stock
                    participant KAFKA as Kafka
                    participant ORDERS as Orders
                    participant STOCK as Stock
                    KAFKA->>ORDERS: Handle new orders
                    ORDERS->>STOCK: Reserve stock
                    STOCK-->>ORDERS: response
                    ORDERS->>KAFKA: orders.reserved
                    ORDERS->>STOCK: Reserve stock
                    STOCK-->>ORDERS: response
                    ORDERS->>KAFKA: orders.reserved
                """);
        assertThat(doc("created.md"))
                .contains("**Outcome:** handled (expected handled) · **Called:** Stock, Kafka")
                .contains("- **A message to orders.reserved** is published 2 times — Fulfilment needs reserved orders.")
                .contains("## Messages received", "<summary>orders.created · key A1</summary>")
                .contains("## Messages published", "<summary>orders.reserved · key A2</summary>", "\"sku\" : \"SKU-2\"")
                .doesNotContain("## Response");
    }

    @Test
    void aRecordListenerGetsItsPayloadAndHeadersConverted() throws Exception {
        run("cancelled", """
                {"description": "A cancelled order releases stock",
                 "messages": [{"topic": "orders.cancelled", "key": "B7",
                               "value": {"id": "B7", "sku": "SKU-3", "qty": 4}}],
                 "expect": {"messages": [{"topic": "orders.released",
                   "bodyPatterns": [{"matchesJsonPath": {"expression": "$.qty", "equalTo": "4"}}]}]}}
                """);

        assertThat(doc("cancelled.mmd")).contains("""
                    Note over ORDERS: Order B7
                    KAFKA->>ORDERS: Handle cancelled order
                    ORDERS->>KAFKA: orders.released
                """);
    }

    @Test
    void aListenerThatThrowsEndsWithAFailedReturnToKafka() throws Exception {
        run("refused", """
                {"description": "Stock refuses the reservation",
                 "messages": [{"topic": "orders.created", "key": "A1", "value": {"id": "A1", "sku": "SKU-1", "qty": 2}}],
                 "expectedException": "ServiceUnavailable",
                 "stubs": [{"request": {"method": "POST", "urlPath": "/stock/reserve"}, "response": {"status": 503}}],
                 "expect": {"messages": [{"topic": "orders.reserved", "count": 0}]}}
                """);

        assertThat(doc("refused.mmd")).endsWith("""
                    STOCK--xORDERS: ServiceUnavailable
                    ORDERS--xKAFKA: ServiceUnavailable
                """);
        assertThat(doc("refused.md")).contains("**Outcome:** threw ServiceUnavailable (expected threw ServiceUnavailable)");
    }

    @Test
    void anUnexpectedExceptionFailsTheScenario() throws Exception {
        assertThatThrownBy(() -> run("unexpected", """
                {"description": "Stock is down",
                 "messages": [{"topic": "orders.created", "value": {"id": "A1", "sku": "SKU-1", "qty": 2}}],
                 "stubs": [{"request": {"method": "POST", "urlPath": "/stock/reserve"}, "response": {"status": 503}}]}
                """)).hasMessageContaining("the listener threw").hasMessageContaining("503");
    }

    @Test
    void aMissingMessageFailsWithTheClosestOneSent() throws Exception {
        assertThatThrownBy(() -> run("wrong-sku", """
                {"description": "New order",
                 "messages": [{"topic": "orders.created", "key": "A1", "value": {"id": "A1", "sku": "SKU-1", "qty": 2}}],
                 "stubs": [%s],
                 "expect": {"messages": [{"topic": "orders.reserved",
                   "bodyPatterns": [{"matchesJsonPath": {"expression": "$.sku", "equalTo": "SKU-9"}}]}]}}
                """.formatted(STOCK_OK)))
                .hasMessageContaining("A message to orders.reserved: expected to be published, but it was published 0 times")
                .hasMessageContaining("Closest message:");
    }

    @Test
    void aTopicNoListenerReadsFailsAndNamesTheListeners() {
        assertThatThrownBy(() -> run("nobody", """
                {"description": "Nobody listens", "messages": [{"topic": "orders.lost", "value": {}}]}
                """)).hasMessageContaining("No @KafkaListener listens to orders.lost")
                .hasMessageContaining("cancelled [orders.cancelled]").hasMessageContaining("created [orders.created]");
    }

    @Test
    void aKafkaScenarioNeedsKafkaScenarios() {
        assertThatThrownBy(() -> run("no-kafka", """
                {"description": "New order", "messages": [{"topic": "orders.created", "value": {}}]}
                """, null)).hasMessageContaining("import KafkaScenarioConfiguration");
    }

    @Test
    void aScenarioIsEitherHttpOrKafka() {
        assertThatThrownBy(() -> run("both", """
                {"description": "Both", "method": "GET", "path": "/", "request": {}, "expectedStatus": 200,
                 "messages": [{"topic": "orders.created", "value": {}}]}
                """)).hasRootCauseMessage(
                "Scenario has both messages and an HTTP request: use messages, or method, path, request and expectedStatus");
    }

    private void run(String name, String scenario) throws Exception {
        run(name, scenario, kafka);
    }

    private void run(String name, String scenario, KafkaScenarios kafka) throws Exception {
        Files.writeString(dir.resolve(name + ".json"), scenario);
        AutodocSettings settings = new AutodocSettings("com.example.autodoc.test.kafka", Ids.ORDERS,
                dir.resolve("docs"), dir, dir.resolve("glossary.json"), "Upstream");
        new ScenarioRunner(settings, downstream, new DocWriter(Set.of(DocFormat.MERMAID, DocFormat.MARKDOWN), false),
                LABELS).run(name, null, recorder, kafka);
    }

    private String doc(String file) throws Exception {
        return Files.readString(dir.resolve("docs/flows").resolve(file));
    }
}
