package com.example.autodoc.test;

import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.common.Metadata;
import com.github.tomakehurst.wiremock.extension.Parameters;
import com.github.tomakehurst.wiremock.extension.ServeEventListener;
import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.http.ResponseDefinition;
import com.github.tomakehurst.wiremock.matching.RequestPattern;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import java.util.List;
import org.springframework.http.HttpStatus;

/**
 * Draws downstream calls in the sequence diagrams, for apps whose clients have no @FlowStep of their own.
 * Register {@link #listener()} on the scenario tests' WireMock. Each request WireMock receives during a
 * scenario becomes a step under the @FlowStep that is waiting for it.
 *
 * <p>A call's step name and participant come from, in order: the matched stub's {@code name} and
 * {@code metadata.participant}; the first entry in the glossary's {@code calls} whose request pattern
 * matches; or the method and path, on {@link #UNNAMED}.
 */
public final class AutodocWireMock {

    /** The participant of a call that nothing names. */
    static final String UNNAMED = "DOWNSTREAM";
    static final String UNNAMED_LABEL = "Downstream";

    record NamedCall(String step, String participant, RequestPattern pattern) {
    }

    record Target(FlowRecorder recorder, List<NamedCall> calls) {
    }

    record Name(String step, String participant) {
    }

    private static final Listener LISTENER = new Listener();
    private static volatile Target target;

    private AutodocWireMock() {
    }

    /** Pass to {@code wireMockConfig().extensions(...)}. */
    public static ServeEventListener listener() {
        return LISTENER;
    }

    static List<NamedCall> namedCalls(Glossary glossary) {
        return glossary.calls().stream().map(c -> {
            try {
                return new NamedCall(c.step(), c.participant(), Json.read(c.request().toString(), RequestPattern.class));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("The glossary's calls entry \"" + c.step()
                        + "\" has a request WireMock can't read: " + e.getMessage(), e);
            }
        }).toList();
    }

    /** Sends calls to this recorder until {@link #stop()}. */
    static void start(FlowRecorder recorder, List<NamedCall> calls) {
        target = new Target(recorder, calls);
    }

    static void stop() {
        target = null;
    }

    /** The step name and participant for a request, from the matched stub, the glossary, or the request. */
    static Name name(ServeEvent event, List<NamedCall> calls) {
        LoggedRequest request = event.getRequest();
        StubMapping stub = event.getWasMatched() ? event.getStubMapping() : null;
        String step = stub == null ? null : stub.getName();
        Metadata metadata = stub == null ? null : stub.getMetadata();
        String participant = metadata == null ? null : metadata.getString("participant", null);

        if (step == null || participant == null) {
            NamedCall entry = calls.stream().filter(c -> c.pattern().match(request).isExactMatch())
                    .findFirst().orElse(null);
            if (entry != null) {
                step = step == null ? entry.step() : step;
                participant = participant == null ? entry.participant() : participant;
            }
        }
        if (step == null) {
            step = request.getMethod() + " " + request.getUrl().split("\\?", 2)[0];
        }
        return new Name(step, participant == null ? UNNAMED : participant);
    }

    /** The failed status or fault, or null for a successful response. */
    static String failure(ResponseDefinition response) {
        Fault fault = response.getFault();
        if (fault != null) {
            return fault.name();
        }
        int status = response.getStatus();
        if (status < 400) {
            return null;
        }
        HttpStatus known = HttpStatus.resolve(status);
        return known == null ? String.valueOf(status) : status + " " + known.getReasonPhrase();
    }

    /**
     * Records on match, while the app's thread is still waiting for the response, so the open step is the
     * caller. Recording the call as already finished keeps it from overlapping the caller's next step.
     */
    private static final class Listener implements ServeEventListener {

        @Override
        public String getName() {
            return "autodoc-downstream-calls";
        }

        @Override
        public void afterMatch(ServeEvent event, Parameters parameters) {
            Target current = target;
            if (current == null) {
                return;
            }
            Name named = name(event, current.calls());
            current.recorder().downstreamCall(named.step(), named.participant(),
                    failure(event.getResponseDefinition()));
        }
    }
}
