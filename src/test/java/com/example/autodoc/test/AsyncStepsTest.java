package com.example.autodoc.test;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.autodoc.boot.AutodocObservationKeys;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.StandardEnvironment;

/** Steps started on another thread, such as inside CompletableFuture.supplyAsync. */
class AsyncStepsTest {

    private static final Map<String, String> LABELS = Map.of("APP", "App", "SERVICE", "Service", "PARTNER", "Partner");

    private final ObservationRegistry registry = ObservationRegistry.create();
    private final FlowRecorder recorder = new FlowRecorder(new StandardEnvironment());

    @BeforeEach
    void setUp() {
        registry.observationConfig().observationHandler(recorder.handler);
    }

    @Test
    void withoutTheScopeAnAsyncStepIsDrawnFromTheEntryAfterEverythingElse() {
        step("Receive order", "APP", () -> {
            step("Price order", "SERVICE", () ->
                    CompletableFuture.supplyAsync(() -> step("Get quote", "PARTNER", () -> "quote")).join());
            return step("Save order", "SERVICE", () -> "saved");
        });

        assertThat(diagram()).isEqualTo("""
                sequenceDiagram
                    %% test
                    participant UPSTREAM as Upstream
                    participant APP as App
                    participant SERVICE as Service
                    participant PARTNER as Partner
                    UPSTREAM->>APP: Receive order
                    APP->>SERVICE: Price order
                    SERVICE-->>APP: response
                    APP->>SERVICE: Save order
                    SERVICE-->>APP: response
                    APP->>PARTNER: Get quote
                    PARTNER-->>APP: response
                    APP-->>UPSTREAM: 200 OK
                """);
    }

    @Test
    void openingTheCallersScopeKeepsAnAsyncStepNested() {
        step("Receive order", "APP", () -> {
            step("Price order", "SERVICE", () -> {
                Observation parent = Objects.requireNonNullElse(registry.getCurrentObservation(), Observation.NOOP);
                return CompletableFuture.supplyAsync(() -> {
                    try (Observation.Scope scope = parent.openScope()) {
                        return step("Get quote", "PARTNER", () -> "quote");
                    }
                }).join();
            });
            return step("Save order", "SERVICE", () -> "saved");
        });

        assertThat(diagram()).isEqualTo("""
                sequenceDiagram
                    %% test
                    participant UPSTREAM as Upstream
                    participant APP as App
                    participant SERVICE as Service
                    participant PARTNER as Partner
                    UPSTREAM->>APP: Receive order
                    APP->>SERVICE: Price order
                    SERVICE->>PARTNER: Get quote
                    PARTNER-->>SERVICE: response
                    SERVICE-->>APP: response
                    APP->>SERVICE: Save order
                    SERVICE-->>APP: response
                    APP-->>UPSTREAM: 200 OK
                """);
    }

    @Test
    void anAsyncStepStillNestsWhenItsCallerReturnsFirst() throws Exception {
        CountDownLatch callerReturned = new CountDownLatch(1);
        CompletableFuture<String> quote = step("Receive order", "APP", () -> {
            CompletableFuture<String> future = step("Price order", "SERVICE", () -> {
                Observation parent = registry.getCurrentObservation();
                return CompletableFuture.supplyAsync(() -> {
                    await(callerReturned);
                    try (Observation.Scope scope = parent.openScope()) {
                        return step("Get quote", "PARTNER", () -> "quote");
                    }
                });
            });
            callerReturned.countDown();
            return future;
        });
        quote.get(5, TimeUnit.SECONDS);

        assertThat(recorder.roots()).hasSize(1);
        assertThat(recorder.roots().get(0).children.get(0).children)
                .extracting(s -> s.action).containsExactly("Get quote");
    }

    @Test
    void withNoCurrentObservationTheScopeDoesNothing() {
        Observation parent = Objects.requireNonNullElse(registry.getCurrentObservation(), Observation.NOOP);

        String quote = CompletableFuture.supplyAsync(() -> {
            try (Observation.Scope scope = parent.openScope()) {
                return "quote";
            }
        }).join();

        assertThat(quote).isEqualTo("quote");
        assertThat(recorder.roots()).isEmpty();
    }

    private <T> T step(String action, String participant, Supplier<T> body) {
        return Observation.createNotStarted(AutodocObservationKeys.OBSERVATION_NAME, registry)
                .lowCardinalityKeyValue(AutodocObservationKeys.STEP_KEY, action)
                .lowCardinalityKeyValue(AutodocObservationKeys.PARTICIPANT_KEY, participant)
                .observe(body);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private String diagram() {
        SequenceModel model = new SequenceModelBuilder(LABELS, AutodocSettings.of("com.example", "APP"))
                .build(recorder.roots(), 200, "POST /orders", null);
        return MermaidSequence.render(model, "test");
    }
}
