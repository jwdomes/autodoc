package com.example.autodoc.test;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.autodoc.boot.AutodocObservationKeys;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.core.env.StandardEnvironment;
import tools.jackson.databind.json.JsonMapper;

/** Calls a real WireMock from inside open steps, so the listener sees the same timing as in a scenario. */
class AutodocWireMockTest {

    @RegisterExtension
    static WireMockExtension wireMock = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true)
                    .extensions(AutodocWireMock.listener()))
            .build();

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Map<String, String> LABELS = Map.of("APP", "App", "INVENTORY", "Inventory",
            "PRICING", "Pricing", AutodocWireMock.UNNAMED, AutodocWireMock.UNNAMED_LABEL);

    private final ObservationRegistry registry = ObservationRegistry.create();
    private final FlowRecorder recorder = new FlowRecorder(new StandardEnvironment());

    @BeforeEach
    void setUp() {
        registry.observationConfig().observationHandler(recorder.handler);
        wireMock.resetAll();
        stub("""
                {"request": {"method": "GET", "urlPathPattern": "/inventory/stock/.*"},
                 "response": {"status": 200}}""");
        stub("""
                {"request": {"method": "POST", "urlPath": "/pricing/quote"}, "response": {"status": 503}}""");
        AutodocWireMock.start(recorder, AutodocWireMock.namedCalls(glossary("""
                {"calls": [
                  {"step": "Check stock", "participant": "INVENTORY",
                   "request": {"method": "GET", "urlPathTemplate": "/inventory/stock/{sku}"}},
                  {"step": "Get price quote", "participant": "PRICING",
                   "request": {"method": "POST", "urlPath": "/pricing/quote"}}]}""")));
    }

    @AfterEach
    void tearDown() {
        AutodocWireMock.stop();
    }

    @Test
    void callsNestUnderTheStepWaitingForThemAndNameFromTheGlossary() {
        step("Place order", "APP", () -> {
            step("Check order", "APP", () -> {
                call("GET", "/inventory/stock/SKU-1");
                call("POST", "/pricing/quote");
            });
            call("GET", "/inventory/stock/SKU-2");
        });

        assertThat(diagram()).isEqualTo("""
                sequenceDiagram
                    %% test
                    participant UPSTREAM as Upstream
                    participant APP as App
                    participant INVENTORY as Inventory
                    participant PRICING as Pricing
                    UPSTREAM->>APP: Place order
                    APP->>APP: Check order
                    APP->>INVENTORY: Check stock
                    INVENTORY-->>APP: response
                    APP->>PRICING: Get price quote
                    PRICING--xAPP: 503 Service Unavailable
                    APP->>INVENTORY: Check stock
                    INVENTORY-->>APP: response
                    APP-->>UPSTREAM: 200 OK
                """);
    }

    @Test
    void aStubsNameAndParticipantOverrideTheGlossary() {
        stub("""
                {"name": "Check stock (cached)", "metadata": {"participant": "PRICING"}, "priority": 1,
                 "request": {"method": "GET", "urlPath": "/inventory/stock/SKU-9"}, "response": {"status": 200}}""");

        step("Place order", "APP", () -> call("GET", "/inventory/stock/SKU-9"));

        assertThat(diagram()).contains("APP->>PRICING: Check stock (cached)");
    }

    @Test
    void aCallNothingNamesShowsItsPathOnDownstream() {
        step("Place order", "APP", () -> call("GET", "/other/thing?x=1"));

        assertThat(diagram()).contains("participant DOWNSTREAM as Downstream")
                .contains("APP->>DOWNSTREAM: GET /other/thing")
                .contains("DOWNSTREAM--xAPP: 404 Not Found");
    }

    @Test
    void aFaultShowsItsName() {
        stub("""
                {"request": {"method": "GET", "urlPath": "/inventory/stock/SKU-F"},
                 "response": {"fault": "CONNECTION_RESET_BY_PEER"}}""");

        step("Place order", "APP", () -> callIgnoringErrors("GET", "/inventory/stock/SKU-F"));

        assertThat(diagram()).contains("INVENTORY--xAPP: CONNECTION_RESET_BY_PEER");
    }

    @Test
    void aStepOnAnotherParticipantAlreadyStandsForTheCall() {
        step("Place order", "APP", () -> step("Look up stock", "INVENTORY", () -> {
            call("GET", "/inventory/stock/SKU-1");
            call("GET", "/unnamed");
        }));

        assertThat(diagram()).contains("APP->>INVENTORY: Look up stock")
                .doesNotContain("Check stock").doesNotContain("DOWNSTREAM");
    }

    @Test
    void aCallAfterEveryStepClosedGoesToTheEntryStep() {
        step("Place order", "APP", () -> { });
        call("GET", "/inventory/stock/SKU-1");

        assertThat(diagram()).contains("APP->>INVENTORY: Check stock");
    }

    @Test
    void callsOutsideAScenarioRunAreNotRecorded() {
        AutodocWireMock.stop();

        step("Place order", "APP", () -> call("GET", "/inventory/stock/SKU-1"));

        assertThat(diagram()).doesNotContain("INVENTORY");
    }

    @Test
    void aCallsEntryWithoutAStepIsRejected() {
        assertThatThrownBy(() -> glossary("""
                {"calls": [{"participant": "INVENTORY", "request": {"method": "GET"}}]}"""))
                .hasRootCauseMessage("Each entry in calls needs step, participant and request");
    }

    private void step(String action, String participant, Runnable body) {
        Observation.createNotStarted(AutodocObservationKeys.OBSERVATION_NAME, registry)
                .lowCardinalityKeyValue(AutodocObservationKeys.STEP_KEY, action)
                .lowCardinalityKeyValue(AutodocObservationKeys.PARTICIPANT_KEY, participant)
                .observe(body);
    }

    private static void call(String method, String path) {
        try {
            HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build().send(
                    HttpRequest.newBuilder(URI.create(wireMock.baseUrl() + path))
                            .method(method, HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void callIgnoringErrors(String method, String path) {
        try {
            call(method, path);
        } catch (IllegalStateException expected) {
            // the fault breaks the connection
        }
    }

    private static void stub(String json) {
        wireMock.getRuntimeInfo().getWireMock().register(StubMapping.buildFrom(json));
    }

    private static Glossary glossary(String json) {
        return JSON.readValue(json, Glossary.class);
    }

    private String diagram() {
        SequenceModel model = new SequenceModelBuilder(LABELS, AutodocSettings.of("com.example", "APP"))
                .build(recorder.roots(), 200, "POST /orders", null);
        return MermaidSequence.render(model, "test");
    }
}
