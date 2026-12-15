package com.example.autodoc.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Runs one scenario against the app with its stubs loaded into WireMock: sends its HTTP request, or delivers its
 * Kafka messages to the listener. Checks the status or the listener's outcome, and the scenario's expectations, and writes its docs in each enabled {@link DocFormat}. Create once per test class;
 * call {@link #run} from a parameterized test whose context has autodoc.observations.enabled=true and
 * {@link FlowRecorderConfiguration}.
 */
public class ScenarioRunner {

    private final AutodocSettings settings;
    private final WireMockExtension wireMock;
    private final DocWriter writer;
    private final SequenceModelBuilder diagrams;
    private final ScenarioMarkdown pages;
    private final ExpectationText expectationText;

    public ScenarioRunner(AutodocSettings settings, WireMockExtension wireMock) {
        this(settings, wireMock, DocWriter.fromSystemProperties());
    }

    public ScenarioRunner(AutodocSettings settings, WireMockExtension wireMock, DocWriter writer) {
        this(settings, wireMock, writer, FlowParticipants.labels(settings.importClasses()));
    }

    /** @param labels participant labels by id; the library's own tests pass them, as their classes aren't scanned */
    ScenarioRunner(AutodocSettings settings, WireMockExtension wireMock, DocWriter writer, Map<String, String> labels) {
        this.settings = settings;
        this.wireMock = wireMock;
        this.writer = writer;
        this.diagrams = new SequenceModelBuilder(labels, settings);
        this.pages = new ScenarioMarkdown(labels);
        try {
            this.expectationText = new ExpectationText(Glossary.load(settings.glossaryFile()));
        } catch (IOException e) {
            throw new UncheckedIOException("Can't read the glossary " + settings.glossaryFile(), e);
        }
    }

    public void run(String name, MockMvc mvc, FlowRecorder recorder) throws Exception {
        run(name, mvc, recorder, null);
    }

    /**
     * Runs an HTTP or a Kafka scenario. {@code kafka} is needed for Kafka scenarios and for {@code expect.messages};
     * pass null when the app doesn't use Kafka.
     */
    public void run(String name, MockMvc mvc, FlowRecorder recorder, KafkaScenarios kafka) throws Exception {
        Scenario scenario = Scenario.load(settings.scenariosDir(), name);
        scenario.properties().forEach((key, value) -> assertEquals(value, recorder.properties().getProperty(key),
                "Scenario " + name + " needs " + key + "=" + value + "; run it from a test whose context sets it"));
        Expectations expectations = Expectations.parse(scenario.expect(), name);
        if (kafka == null && (scenario.isKafka() || !expectations.messages().isEmpty())) {
            throw new IllegalStateException("Scenario " + name + " uses Kafka: import KafkaScenarioConfiguration and "
                    + "pass its KafkaScenarios to run()");
        }
        if (scenario.isKafka() && !expectations.response().isEmpty()) {
            throw new IllegalArgumentException("Scenario " + name + ": expect.response is for HTTP scenarios; a Kafka "
                    + "listener has no response");
        }

        wireMock.resetAll();
        recorder.clear();
        if (kafka != null) {
            kafka.clear();
        }
        List<UUID> stubIds = new ArrayList<>();
        for (JsonNode stub : scenario.stubs()) {
            StubMapping mapping = StubMapping.buildFrom(stub.toString());
            stubIds.add(mapping.getId());
            wireMock.getRuntimeInfo().getWireMock().register(mapping);
        }

        int status = 0;
        String body = null;
        Exception resolved = null;
        Throwable failure = null;
        if (scenario.isKafka()) {
            failure = kafka.deliver(scenario.topic(), scenario.messages());
            checkOutcome(name, scenario.expectedException(), failure);
        } else {
            MvcResult result = mvc.perform(request(HttpMethod.valueOf(scenario.method()), scenario.path())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(scenario.request().toString()))
                    .andReturn();
            MockHttpServletResponse response = result.getResponse();
            status = response.getStatus();
            body = response.getContentAsString();
            resolved = result.getResolvedException();
        }
        List<FlowRecorder.Step> roots = recorder.roots();
        List<String> problems = roots.stream().flatMap(FlowRecorder.Step::flatten)
                .map(FlowRecorder.Step::problem).filter(Objects::nonNull).toList();
        assertTrue(problems.isEmpty(), "Scenario " + name + " has @FlowStep notes that failed: " + problems);
        if (!scenario.isKafka()) {
            assertEquals(scenario.expectedStatus().intValue(), status, "Status for scenario " + name);
        }

        List<ServeEvent> calls = new ArrayList<>(wireMock.getAllServeEvents());
        Collections.reverse(calls);   // WireMock lists newest first
        List<LoggedRequest> requests = calls.stream().map(ServeEvent::getRequest).toList();
        List<PublishedMessage> published = kafka == null ? List.of() : kafka.published();
        List<String> failures = expectations.failures(requests, body, published, expectationText);
        assertTrue(failures.isEmpty(), "Scenario " + name + " expectations failed:\n- " + String.join("\n- ", failures));

        SequenceModel model = scenario.isKafka()
                ? diagrams.buildKafka(roots, scenario.topic(), failure)
                : diagrams.build(roots, status, scenario.method() + " " + scenario.path(), resolved);
        String mermaid = MermaidSequence.render(model, scenario.description());
        ScenarioMarkdown.Report report = new ScenarioMarkdown.Report(name, scenario, status, failure, roots,
                mermaid, expectationText.section(expectations), calls, stubIds, body, published);

        Path docs = settings.docsDir();
        if (writer.writes(DocFormat.MERMAID)) {
            writer.write(docs.resolve("flows/" + name + ".mmd"), mermaid);
        }
        if (writer.writes(DocFormat.MARKDOWN)) {
            writer.write(docs.resolve("flows/" + name + ".md"), pages.render(report, null));
        }
        if (writer.writes(DocFormat.MARKDOWN_IMAGE)) {
            Path dir = docs.resolve(StaticAutodoc.IMAGE_DIR).resolve("flows");
            writer.write(dir.resolve(name + ".svg"), SvgSequence.render(model));
            writer.write(dir.resolve(name + ".md"), pages.render(report, name + ".svg"));
        }
    }

    /** A Kafka listener must finish, or throw exactly the exception the scenario names. */
    private static void checkOutcome(String name, String expectedException, Throwable failure) {
        if (expectedException == null && failure != null) {
            throw new AssertionError("Scenario " + name + ": the listener threw " + failure, failure);
        }
        if (expectedException != null && (failure == null || !failure.getClass().getSimpleName().equals(expectedException))) {
            throw new AssertionError("Scenario " + name + ": expected the listener to throw " + expectedException
                    + ", but it " + (failure == null ? "finished" : "threw " + failure), failure);
        }
    }
}
