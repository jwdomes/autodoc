package com.example.autodoc.test;

import com.github.tomakehurst.wiremock.common.Json;
import com.github.tomakehurst.wiremock.http.HttpHeader;
import com.github.tomakehurst.wiremock.http.HttpHeaders;
import com.github.tomakehurst.wiremock.http.ImmutableRequest;
import com.github.tomakehurst.wiremock.http.Request;
import com.github.tomakehurst.wiremock.http.RequestMethod;
import com.github.tomakehurst.wiremock.matching.ContentPattern;
import com.github.tomakehurst.wiremock.matching.RequestPattern;
import com.github.tomakehurst.wiremock.matching.StringValuePattern;
import com.github.tomakehurst.wiremock.verification.diff.Diff;
import java.util.ArrayList;
import java.util.Comparator;
import java.nio.charset.StandardCharsets;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * A scenario's {@code expect} block, in WireMock's own matching syntax: each call is a WireMock request
 * pattern (as in a stub's {@code request}) with an optional exact {@code count} and a {@code why}; the
 * response is checked against a WireMock {@code bodyPatterns} list. Each published Kafka message names its
 * {@code topic} and can match {@code headers} and {@code bodyPatterns} the same way, with {@code count} and
 * {@code why}.
 */
record Expectations(List<Call> calls, List<Check> response, List<Call> messages) {

    /** @param count exact number of matching calls or messages; null means at least once */
    record Call(JsonNode json, RequestPattern pattern, Integer count, String why) {
    }

    record Check(JsonNode json, StringValuePattern pattern) {
    }

    static final Expectations NONE = new Expectations(List.of(), List.of(), List.of());

    static Expectations parse(JsonNode expect, String scenario) {
        if (expect == null || expect.isNull()) {
            return NONE;
        }
        List<Call> calls = new ArrayList<>();
        JsonNode callNodes = expect.path("calls");
        for (int i = 0; i < callNodes.size(); i++) {
            JsonNode call = callNodes.get(i);
            JsonNode request = call.path("request");
            if (!request.isObject()) {
                throw new IllegalArgumentException("Scenario %s: expect.calls[%d] needs a \"request\" pattern".formatted(scenario, i));
            }
            calls.add(new Call(request, read(request.toString(), scenario, "expect.calls[" + i + "].request"),
                    call.has("count") ? call.get("count").asInt() : null,
                    call.has("why") ? call.get("why").asString() : null));
        }
        List<Check> response = new ArrayList<>();
        JsonNode bodyPatterns = expect.path("response").path("bodyPatterns");
        if (!bodyPatterns.isMissingNode()) {
            List<ContentPattern<?>> patterns = read("{\"bodyPatterns\":" + bodyPatterns + "}", scenario,
                    "expect.response.bodyPatterns").getBodyPatterns();
            for (int i = 0; i < patterns.size(); i++) {
                if (!(patterns.get(i) instanceof StringValuePattern pattern)) {
                    throw new IllegalArgumentException("Scenario %s: expect.response.bodyPatterns[%d] must match text"
                            .formatted(scenario, i));
                }
                response.add(new Check(bodyPatterns.get(i), pattern));
            }
        }
        List<Call> messages = new ArrayList<>();
        JsonNode messageNodes = expect.path("messages");
        for (int i = 0; i < messageNodes.size(); i++) {
            JsonNode message = messageNodes.get(i);
            if (!message.path("topic").isString()) {
                throw new IllegalArgumentException("Scenario %s: expect.messages[%d] needs a \"topic\"".formatted(scenario, i));
            }
            messages.add(new Call(message, read(asRequestPattern(message).toString(), scenario, "expect.messages[" + i + "]"),
                    message.has("count") ? message.get("count").asInt() : null,
                    message.has("why") ? message.get("why").asString() : null));
        }
        return new Expectations(calls, response, messages);
    }

    /** A message expectation as a WireMock request pattern: the topic as the URL path, then headers and body. */
    private static JsonNode asRequestPattern(JsonNode message) {
        ObjectNode pattern = ((ObjectNode) message).objectNode();
        pattern.put("urlPath", "/" + message.get("topic").asString());
        if (message.has("headers")) {
            pattern.set("headers", message.get("headers"));
        }
        if (message.has("bodyPatterns")) {
            pattern.set("bodyPatterns", message.get("bodyPatterns"));
        }
        return pattern;
    }

    /** A published message as a request, to match against {@link #asRequestPattern}. */
    static Request asRequest(PublishedMessage message) {
        List<HttpHeader> headers = message.headers().entrySet().stream()
                .map(h -> new HttpHeader(h.getKey(), h.getValue())).toList();
        return ImmutableRequest.create()
                .withAbsoluteUrl("http://kafka/" + message.topic())
                .withMethod(RequestMethod.POST)
                .withHeaders(new HttpHeaders(headers))
                .withBody(message.value() == null ? new byte[0] : message.value().getBytes(StandardCharsets.UTF_8))
                .build();
    }

    private static void count(Call call, List<? extends Request> actual, String what, String phrase, String verb,
                              String noun, List<String> failures) {
        long matching = actual.stream().filter(r -> call.pattern().match(r).isExactMatch()).count();
        boolean holds = call.count() == null ? matching > 0 : matching == call.count();
        if (!holds) {
            String expected = phrase.replaceFirst("^is not ", "not to be ").replaceFirst("^is ", "to be ");
            StringBuilder failure = new StringBuilder("%s: expected %s, but it was %s %d time%s".formatted(
                    what, expected, verb, matching, matching == 1 ? "" : "s"));
            if (matching == 0 && !actual.isEmpty()) {
                Request closest = actual.stream()
                        .min(Comparator.comparingDouble(r -> call.pattern().match(r).getDistance()))
                        .orElseThrow();
                failure.append("\nClosest ").append(noun).append(":\n").append(new Diff(call.pattern(), closest));
            }
            failures.add(failure.toString());
        }
    }

    private static RequestPattern read(String json, String scenario, String where) {
        try {
            return Json.read(json, RequestPattern.class);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Scenario %s: %s isn't a valid WireMock pattern: %s"
                    .formatted(scenario, where, e.getMessage()), e);
        }
    }

    boolean isEmpty() {
        return calls.isEmpty() && response.isEmpty() && messages.isEmpty();
    }

    /**
     * Every failed expectation, described for a reader; empty when all hold.
     *
     * @param responseBody the HTTP response body, or null for a Kafka scenario
     */
    List<String> failures(List<? extends Request> downstream, String responseBody, List<PublishedMessage> published,
                          ExpectationText text) {
        List<String> failures = new ArrayList<>();
        for (Call call : calls) {
            count(call, downstream, text.endpoint(call), text.countPhrase(call), "called", "request", failures);
        }
        List<Request> sent = published.stream().map(Expectations::asRequest).toList();
        for (Call message : messages) {
            count(message, sent, text.topic(message), text.publishPhrase(message), "published", "message", failures);
        }
        for (Check check : response) {
            if (!check.pattern().match(responseBody).isExactMatch()) {
                failures.add("The response: expected \"%s\"".formatted(text.bodyPattern(check.json())));
            }
        }
        if (failures.stream().anyMatch(f -> f.startsWith("The response"))) {
            failures.add("Response body was: " + responseBody);
        }
        return failures;
    }
}
