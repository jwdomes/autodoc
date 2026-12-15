# Kafka scenarios: implementation guide

This guide covers two jobs, both done by hand:

- **Part A** copies the Kafka feature into a hand-maintained copy of autodoc, file by file.
- **Part B** adopts it in an app (the "target repo"): config, test wiring, the listener annotation,
  scenario files and a worked example.

`docs/kafka-scenarios.md` explains what the feature does. This guide says exactly what to type.

Paths use the package `com.example.autodoc`. If your copy was renamed with
`scripts/change-group.sh`, swap in your package and folder in every path and `package`/`import`
line below.

# Part A: update the autodoc library

## A.0 Before you start

- **Versions.** The code was built against Spring Boot 4.0.8, Spring Kafka 4.0.7, kafka-clients
  4.1.2, Jackson 3 (`tools.jackson.*`) and WireMock 3. If your copy still uses Jackson 2
  (`com.fasterxml.jackson.*`), change the `JsonNode` imports and the `isString()`/`asString()`
  calls to `isTextual()`/`asText()`.
- **Order.** Apply the steps in order. The library compiles again after step A.12. Steps A.13 and
  A.17 are the library's own tests.
- **How to read the diffs.** Lines starting with `+` are added, lines starting with `-` are
  removed, other lines are context, there to show you where the change goes. `@@` lines give the
  line numbers in the old and new file. Copy new files whole.
- **Check as you go.** After the last step, run `./gradlew build`. Every test must pass, including
  the 8 in `KafkaScenariosTest`.

## A.1 Build

`build.gradle`

Spring Kafka is compile-only for the test fixtures: apps that use Kafka bring their own. The second line is only for the library's own tests.

````diff
@@ -57,9 +57,11 @@ dependencies {
     testFixturesImplementation 'io.micrometer:micrometer-observation'
     testFixturesImplementation 'tools.jackson.core:jackson-databind'
     testFixturesCompileOnly 'jakarta.servlet:jakarta.servlet-api'
+    testFixturesCompileOnly 'org.springframework.kafka:spring-kafka'
 
     testImplementation 'org.springframework.boot:spring-boot-starter-test'
     testImplementation 'tools.jackson.core:jackson-databind'
+    testImplementation 'org.springframework.boot:spring-boot-starter-kafka'
     testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
 }
 
````

## A.2 PublishedMessage

`src/testFixtures/java/com/example/autodoc/test/PublishedMessage.java`

A message the app sent, as text.

New file. Copy it whole:

````java
package com.example.autodoc.test;

import java.util.Map;

/**
 * A Kafka message the app sent during a scenario, as text: the key, headers and value as their serializers wrote
 * them. Kept free of Kafka types, so apps without Kafka never load them.
 */
record PublishedMessage(String topic, String key, Map<String, String> headers, String value) {
}
````

## A.3 Scenario

`src/testFixtures/java/com/example/autodoc/test/Scenario.java`

`expectedStatus` becomes `Integer`, so a Kafka scenario can leave it out. Adds `messages` and `expectedException`, their validation, `isKafka()` and `topic()`.

````diff
@@ -14,26 +14,62 @@ import tools.jackson.databind.JsonNode;
 import tools.jackson.databind.json.JsonMapper;
 
 /**
- * One scenario file: the request to send, the status the app must return, the WireMock stubs that stand
- * in for downstream systems, any configuration the app must run with ({@code properties}, e.g.
- * {@code {"id-provider.use-new": "true"}}), and optional expectations ({@code expect}, see
- * {@link Expectations}). The file name (without .json) is the scenario's name.
+ * One scenario file: what starts the flow, the WireMock stubs that stand in for downstream systems, any
+ * configuration the app must run with ({@code properties}, e.g. {@code {"id-provider.use-new": "true"}}), and
+ * optional expectations ({@code expect}, see {@link Expectations}). The file name (without .json) is the
+ * scenario's name.
+ *
+ * <p>An HTTP scenario has the request to send and the status the app must return ({@code method}, {@code path},
+ * {@code request}, {@code expectedStatus}). A Kafka scenario has the {@code messages} a listener receives in one
+ * delivery, each with {@code topic}, {@code value} and optional {@code key} and {@code headers}, and the simple
+ * name of the exception the listener must throw ({@code expectedException}), if any.
  */
 public record Scenario(String description, String method, String path, Map<String, String> properties,
-                       JsonNode request, int expectedStatus, List<JsonNode> stubs,
-                       JsonNode expect) {
+                       JsonNode request, Integer expectedStatus, List<JsonNode> messages, String expectedException,
+                       List<JsonNode> stubs, JsonNode expect) {
 
     private static final JsonMapper JSON = JsonMapper.builder().build();
 
     public Scenario {
-        if (description == null || method == null || path == null || request == null || expectedStatus == 0) {
+        messages = messages == null ? List.of() : List.copyOf(messages);
+        boolean http = method != null || path != null || request != null || expectedStatus != null;
+        if (description == null) {
+            throw new IllegalArgumentException("Scenario needs a description");
+        }
+        if (!messages.isEmpty() && http) {
+            throw new IllegalArgumentException(
+                    "Scenario has both messages and an HTTP request: use messages, or method, path, request and expectedStatus");
+        }
+        if (messages.isEmpty() && (method == null || path == null || request == null || expectedStatus == null)) {
             throw new IllegalArgumentException(
-                    "Scenario needs description, method, path, request and expectedStatus");
+                    "Scenario needs method, path, request and expectedStatus, or messages for a Kafka listener");
+        }
+        if (expectedException != null && messages.isEmpty()) {
+            throw new IllegalArgumentException("expectedException is for Kafka scenarios; use expectedStatus");
+        }
+        for (JsonNode message : messages) {
+            if (!message.path("topic").isString() || !message.has("value")) {
+                throw new IllegalArgumentException("Each entry in messages needs a topic and a value");
+            }
         }
         stubs = stubs == null ? List.of() : List.copyOf(stubs);
         properties = properties == null ? Map.of() : Map.copyOf(properties);
     }
 
+    /** Whether a Kafka listener receives the messages, rather than the app receiving an HTTP request. */
+    public boolean isKafka() {
+        return !messages.isEmpty();
+    }
+
+    /** The topic the messages arrive on. */
+    String topic() {
+        List<String> topics = messages.stream().map(m -> m.get("topic").asString()).distinct().toList();
+        if (topics.size() > 1) {
+            throw new IllegalArgumentException("All messages in one scenario arrive on one topic, not " + topics);
+        }
+        return topics.get(0);
+    }
+
     public static Scenario load(Path dir, String name) throws IOException {
         return JSON.readValue(Files.readString(dir.resolve(name + ".json")), Scenario.class);
     }
````

## A.4 FlowRecorder

`src/testFixtures/java/com/example/autodoc/test/FlowRecorder.java`

A step's `context` can now be null, for a published message. Adds `Step.published(...)`, `isPublished()`, `error()`, and `published(Observation, String)`, which hangs a published message under the step that sent it.

````diff
@@ -25,6 +25,7 @@ public class FlowRecorder {
     }
 
     static final class Step {
+        /** Null for a published message, which has no observation of its own. */
         final Observation.Context context;
         final String action;
         final String participant;
@@ -40,8 +41,27 @@ public class FlowRecorder {
             this.startSeq = startSeq;
         }
 
+        /** A Kafka message sent to {@code topic}: drawn as a one-way arrow, finished as soon as it's sent. */
+        static Step published(String topic, long seq) {
+            Step step = new Step(null, topic, SequenceModelBuilder.KAFKA, seq);
+            step.stopSeq = seq;
+            return step;
+        }
+
+        boolean isPublished() {
+            return context == null;
+        }
+
+        /** The exception the step threw, or null. */
+        Throwable error() {
+            return context == null ? null : context.getError();
+        }
+
         /** A note that failed to evaluate, or null. */
         String problem() {
+            if (context == null) {
+                return null;
+            }
             KeyValue problem = context.getHighCardinalityKeyValue(AutodocObservationKeys.PROBLEM_KEY);
             return problem == null ? null : problem.getValue();
         }
@@ -109,12 +129,36 @@ public class FlowRecorder {
         return roots.stream().sorted(Comparator.comparingLong(s -> s.startSeq)).toList();
     }
 
+    /**
+     * Records a Kafka message sent to {@code topic} under the step that was running when it was sent, found from
+     * the observation current on the sending thread. With none, it goes under the first step. A step whose
+     * participant is {@link SequenceModelBuilder#KAFKA} already stands for the send, so nothing is added under it.
+     */
+    void published(Observation current, String topic) {
+        Step sender = current == null ? null : stepOrNearestParent(current.getContextView());
+        if (sender == null) {
+            List<Step> roots = roots();
+            if (roots.isEmpty()) {
+                return;
+            }
+            sender = roots.get(0);
+        }
+        if (!sender.participant.equals(SequenceModelBuilder.KAFKA)) {
+            sender.children.add(Step.published(topic, seq.incrementAndGet()));
+        }
+    }
+
     public void clear() {
         roots.clear();
         byContext.clear();
         seq.set(0);
     }
 
+    private Step stepOrNearestParent(Observation.ContextView ctx) {
+        Step step = byContext.get(ctx);
+        return step != null ? step : nearestFlowParent(ctx);
+    }
+
     private Step nearestFlowParent(Observation.ContextView ctx) {
         ObservationView parent = ctx.getParentObservation();
         while (parent != null) {
````

## A.5 SequenceModelBuilder

`src/testFixtures/java/com/example/autodoc/test/SequenceModelBuilder.java`

Adds the `KAFKA` participant and `buildKafka(...)`. The entry arrow moves into the shared `addEntry(...)`. A published step draws a one-way arrow to Kafka.

````diff
@@ -17,13 +17,16 @@ import org.springframework.web.bind.MethodArgumentNotValidException;
 
 /**
  * A step on another participant gets a call and a return (a failed return, with the exception name, on
- * failure), a step on the same participant becomes a self-message, notes become notes, and overlapping
- * siblings form a par block.
+ * failure), a step on the same participant becomes a self-message, notes become notes, a published Kafka
+ * message becomes a one-way arrow to {@link #KAFKA}, and overlapping siblings form a par block.
  */
 final class SequenceModelBuilder {
 
     static final String UPSTREAM = "UPSTREAM";
 
+    /** Kafka's lifeline: where a Kafka scenario's messages come from, and where published messages go. */
+    static final String KAFKA = "KAFKA";
+
     private final Map<String, String> labels;
     private final AutodocSettings settings;
 
@@ -38,7 +41,7 @@ final class SequenceModelBuilder {
      * caller actually got. With no roots, the request was rejected before any step ran.
      */
     SequenceModel build(List<FlowRecorder.Step> roots, int status, String requestLine, Exception resolved) {
-        String receiver = roots.isEmpty() ? settings.entryParticipant() : roots.get(0).participant;
+        String receiver = receiver(roots);
         List<String> participants = new ArrayList<>(List.of(UPSTREAM, receiver));
         List<Item> items = new ArrayList<>();
 
@@ -46,16 +49,50 @@ final class SequenceModelBuilder {
             items.add(new Message(UPSTREAM, receiver, requestLine, Arrow.CALL));
             items.add(new Note(List.of(receiver), "Rejected before controller — " + rejection(resolved)));
         } else {
-            FlowRecorder.Step entry = roots.get(0);
-            addNotes(entry, UPSTREAM, receiver, items);
-            items.add(new Message(UPSTREAM, receiver, entry.action, Arrow.CALL));
-            addSiblings(entry.children, receiver, participants, items);
-            for (FlowRecorder.Step handler : roots.subList(1, roots.size())) {
-                addStep(handler, receiver, participants, items);
-            }
+            addEntry(roots, UPSTREAM, receiver, participants, items);
         }
         items.add(new Message(receiver, UPSTREAM, status + " " + HttpStatus.valueOf(status).getReasonPhrase(),
                 Arrow.REPLY));
+        return model(participants, items);
+    }
+
+    /**
+     * A Kafka scenario: the first root is the listener that received the messages from {@code topic}. A listener
+     * that threw ends with a failed return to Kafka naming {@code failure}; one that finished has no final arrow.
+     */
+    SequenceModel buildKafka(List<FlowRecorder.Step> roots, String topic, Throwable failure) {
+        String receiver = receiver(roots);
+        List<String> participants = new ArrayList<>(List.of(KAFKA, receiver));
+        List<Item> items = new ArrayList<>();
+
+        if (roots.isEmpty()) {
+            items.add(new Message(KAFKA, receiver, topic, Arrow.CALL));
+            items.add(new Note(List.of(receiver), "No flow steps recorded"));
+        } else {
+            addEntry(roots, KAFKA, receiver, participants, items);
+        }
+        if (failure != null) {
+            items.add(new Message(receiver, KAFKA, failure.getClass().getSimpleName(), Arrow.FAILED));
+        }
+        return model(participants, items);
+    }
+
+    private String receiver(List<FlowRecorder.Step> roots) {
+        return roots.isEmpty() ? settings.entryParticipant() : roots.get(0).participant;
+    }
+
+    private void addEntry(List<FlowRecorder.Step> roots, String source, String receiver, List<String> participants,
+                          List<Item> items) {
+        FlowRecorder.Step entry = roots.get(0);
+        addNotes(entry, source, receiver, items);
+        items.add(new Message(source, receiver, entry.action, Arrow.CALL));
+        addSiblings(entry.children, receiver, participants, items);
+        for (FlowRecorder.Step handler : roots.subList(1, roots.size())) {
+            addStep(handler, receiver, participants, items);
+        }
+    }
+
+    private SequenceModel model(List<String> participants, List<Item> items) {
         return new SequenceModel(participants.stream().map(p -> new Participant(p, displayName(p))).toList(), items);
     }
 
@@ -73,7 +110,7 @@ final class SequenceModelBuilder {
         if (UPSTREAM.equals(participant)) {
             return settings.upstreamLabel();
         }
-        String label = labels.get(participant);
+        String label = KAFKA.equals(participant) ? labels.getOrDefault(KAFKA, "Kafka") : labels.get(participant);
         if (label == null) {
             throw new IllegalStateException("No @FlowParticipant declares id " + participant);
         }
@@ -85,11 +122,15 @@ final class SequenceModelBuilder {
         if (!participants.contains(to)) {
             participants.add(to);
         }
+        if (step.isPublished()) {
+            items.add(new Message(from, to, step.action, Arrow.CALL));
+            return;
+        }
         addNotes(step, from, to, items);
         items.add(new Message(from, to, step.action, Arrow.CALL));
         addSiblings(step.children, to, participants, items);
         if (!from.equals(to)) {
-            Throwable error = step.context.getError();
+            Throwable error = step.error();
             items.add(error == null
                     ? new Message(to, from, "response", Arrow.REPLY)
                     : new Message(to, from, error.getClass().getSimpleName(), Arrow.FAILED));
@@ -98,7 +139,7 @@ final class SequenceModelBuilder {
 
     /** A step's notes are evaluated before it runs, so they come just before its call. */
     private static void addNotes(FlowRecorder.Step step, String from, String to, List<Item> items) {
-        List<String> over = from.equals(to) || UPSTREAM.equals(from) ? List.of(to) : List.of(from, to);
+        List<String> over = from.equals(to) || UPSTREAM.equals(from) || KAFKA.equals(from) ? List.of(to) : List.of(from, to);
         step.notes.forEach(note -> items.add(new Note(over, note.text())));
     }
 
````

## A.6 Expectations

`src/testFixtures/java/com/example/autodoc/test/Expectations.java`

Adds `expect.messages`. `failures(...)` gains a `List<PublishedMessage>` parameter. Call and message counting share `count(...)`.

````diff
@@ -1,31 +1,39 @@
 package com.example.autodoc.test;
 
 import com.github.tomakehurst.wiremock.common.Json;
+import com.github.tomakehurst.wiremock.http.HttpHeader;
+import com.github.tomakehurst.wiremock.http.HttpHeaders;
+import com.github.tomakehurst.wiremock.http.ImmutableRequest;
 import com.github.tomakehurst.wiremock.http.Request;
+import com.github.tomakehurst.wiremock.http.RequestMethod;
 import com.github.tomakehurst.wiremock.matching.ContentPattern;
 import com.github.tomakehurst.wiremock.matching.RequestPattern;
 import com.github.tomakehurst.wiremock.matching.StringValuePattern;
 import com.github.tomakehurst.wiremock.verification.diff.Diff;
 import java.util.ArrayList;
 import java.util.Comparator;
+import java.nio.charset.StandardCharsets;
 import java.util.List;
 import tools.jackson.databind.JsonNode;
+import tools.jackson.databind.node.ObjectNode;
 
 /**
  * A scenario's {@code expect} block, in WireMock's own matching syntax: each call is a WireMock request
  * pattern (as in a stub's {@code request}) with an optional exact {@code count} and a {@code why}; the
- * response is checked against a WireMock {@code bodyPatterns} list.
+ * response is checked against a WireMock {@code bodyPatterns} list. Each published Kafka message names its
+ * {@code topic} and can match {@code headers} and {@code bodyPatterns} the same way, with {@code count} and
+ * {@code why}.
  */
-record Expectations(List<Call> calls, List<Check> response) {
+record Expectations(List<Call> calls, List<Check> response, List<Call> messages) {
 
-    /** @param count exact number of matching calls; null means at least once */
+    /** @param count exact number of matching calls or messages; null means at least once */
     record Call(JsonNode json, RequestPattern pattern, Integer count, String why) {
     }
 
     record Check(JsonNode json, StringValuePattern pattern) {
     }
 
-    static final Expectations NONE = new Expectations(List.of(), List.of());
+    static final Expectations NONE = new Expectations(List.of(), List.of(), List.of());
 
     static Expectations parse(JsonNode expect, String scenario) {
         if (expect == null || expect.isNull()) {
@@ -56,7 +64,61 @@ record Expectations(List<Call> calls, List<Check> response) {
                 response.add(new Check(bodyPatterns.get(i), pattern));
             }
         }
-        return new Expectations(calls, response);
+        List<Call> messages = new ArrayList<>();
+        JsonNode messageNodes = expect.path("messages");
+        for (int i = 0; i < messageNodes.size(); i++) {
+            JsonNode message = messageNodes.get(i);
+            if (!message.path("topic").isString()) {
+                throw new IllegalArgumentException("Scenario %s: expect.messages[%d] needs a \"topic\"".formatted(scenario, i));
+            }
+            messages.add(new Call(message, read(asRequestPattern(message).toString(), scenario, "expect.messages[" + i + "]"),
+                    message.has("count") ? message.get("count").asInt() : null,
+                    message.has("why") ? message.get("why").asString() : null));
+        }
+        return new Expectations(calls, response, messages);
+    }
+
+    /** A message expectation as a WireMock request pattern: the topic as the URL path, then headers and body. */
+    private static JsonNode asRequestPattern(JsonNode message) {
+        ObjectNode pattern = ((ObjectNode) message).objectNode();
+        pattern.put("urlPath", "/" + message.get("topic").asString());
+        if (message.has("headers")) {
+            pattern.set("headers", message.get("headers"));
+        }
+        if (message.has("bodyPatterns")) {
+            pattern.set("bodyPatterns", message.get("bodyPatterns"));
+        }
+        return pattern;
+    }
+
+    /** A published message as a request, to match against {@link #asRequestPattern}. */
+    static Request asRequest(PublishedMessage message) {
+        List<HttpHeader> headers = message.headers().entrySet().stream()
+                .map(h -> new HttpHeader(h.getKey(), h.getValue())).toList();
+        return ImmutableRequest.create()
+                .withAbsoluteUrl("http://kafka/" + message.topic())
+                .withMethod(RequestMethod.POST)
+                .withHeaders(new HttpHeaders(headers))
+                .withBody(message.value() == null ? new byte[0] : message.value().getBytes(StandardCharsets.UTF_8))
+                .build();
+    }
+
+    private static void count(Call call, List<? extends Request> actual, String what, String phrase, String verb,
+                              String noun, List<String> failures) {
+        long matching = actual.stream().filter(r -> call.pattern().match(r).isExactMatch()).count();
+        boolean holds = call.count() == null ? matching > 0 : matching == call.count();
+        if (!holds) {
+            String expected = phrase.replaceFirst("^is not ", "not to be ").replaceFirst("^is ", "to be ");
+            StringBuilder failure = new StringBuilder("%s: expected %s, but it was %s %d time%s".formatted(
+                    what, expected, verb, matching, matching == 1 ? "" : "s"));
+            if (matching == 0 && !actual.isEmpty()) {
+                Request closest = actual.stream()
+                        .min(Comparator.comparingDouble(r -> call.pattern().match(r).getDistance()))
+                        .orElseThrow();
+                failure.append("\nClosest ").append(noun).append(":\n").append(new Diff(call.pattern(), closest));
+            }
+            failures.add(failure.toString());
+        }
     }
 
     private static RequestPattern read(String json, String scenario, String where) {
@@ -69,27 +131,23 @@ record Expectations(List<Call> calls, List<Check> response) {
     }
 
     boolean isEmpty() {
-        return calls.isEmpty() && response.isEmpty();
+        return calls.isEmpty() && response.isEmpty() && messages.isEmpty();
     }
 
-    /** Every failed expectation, described for a reader; empty when all hold. */
-    List<String> failures(List<? extends Request> downstream, String responseBody, ExpectationText text) {
+    /**
+     * Every failed expectation, described for a reader; empty when all hold.
+     *
+     * @param responseBody the HTTP response body, or null for a Kafka scenario
+     */
+    List<String> failures(List<? extends Request> downstream, String responseBody, List<PublishedMessage> published,
+                          ExpectationText text) {
         List<String> failures = new ArrayList<>();
         for (Call call : calls) {
-            long actual = downstream.stream().filter(r -> call.pattern().match(r).isExactMatch()).count();
-            boolean holds = call.count() == null ? actual > 0 : actual == call.count();
-            if (!holds) {
-                String expected = text.countPhrase(call).replaceFirst("^is not ", "not to be ").replaceFirst("^is ", "to be ");
-                StringBuilder failure = new StringBuilder("%s: expected %s, but it was called %d time%s".formatted(
-                        text.endpoint(call), expected, actual, actual == 1 ? "" : "s"));
-                if (actual == 0 && !downstream.isEmpty()) {
-                    Request closest = downstream.stream()
-                            .min(Comparator.comparingDouble(r -> call.pattern().match(r).getDistance()))
-                            .orElseThrow();
-                    failure.append("\nClosest request:\n").append(new Diff(call.pattern(), closest));
-                }
-                failures.add(failure.toString());
-            }
+            count(call, downstream, text.endpoint(call), text.countPhrase(call), "called", "request", failures);
+        }
+        List<Request> sent = published.stream().map(Expectations::asRequest).toList();
+        for (Call message : messages) {
+            count(message, sent, text.topic(message), text.publishPhrase(message), "published", "message", failures);
         }
         for (Check check : response) {
             if (!check.pattern().match(responseBody).isExactMatch()) {
````

## A.7 ExpectationText

`src/testFixtures/java/com/example/autodoc/test/ExpectationText.java`

Sentences for `expect.messages` on the scenario page.

````diff
@@ -34,6 +34,14 @@ final class ExpectationText {
             sb.append('\n');
             details.forEach(d -> sb.append("  - ").append(d).append('\n'));
         }
+        for (Expectations.Call message : expectations.messages()) {
+            sb.append("- **").append(topic(message)).append("** ").append(publishPhrase(message));
+            List<String> details = details(message.json());
+            sb.append(message.count() != null && message.count() == 0 && !details.isEmpty() ? " with these values" : "");
+            sb.append(message.why() == null ? "." : " — " + message.why() + (message.why().endsWith(".") ? "" : "."));
+            sb.append('\n');
+            details.forEach(d -> sb.append("  - ").append(d).append('\n'));
+        }
         if (!expectations.response().isEmpty()) {
             sb.append("- **The response:**\n");
             expectations.response().forEach(c -> sb.append("  - ").append(bodyPattern(c.json())).append('\n'));
@@ -49,13 +57,25 @@ final class ExpectationText {
     }
 
     String countPhrase(Expectations.Call call) {
+        return countPhrase(call, "called");
+    }
+
+    String topic(Expectations.Call message) {
+        return "A message to " + message.json().get("topic").asString();
+    }
+
+    String publishPhrase(Expectations.Call message) {
+        return countPhrase(message, "published");
+    }
+
+    private static String countPhrase(Expectations.Call call, String verb) {
         if (call.count() == null) {
-            return "is called";
+            return "is " + verb;
         }
         return switch (call.count()) {
-            case 0 -> "is not called";
-            case 1 -> "is called once";
-            default -> "is called " + call.count() + " times";
+            case 0 -> "is not " + verb;
+            case 1 -> "is " + verb + " once";
+            default -> "is " + verb + " " + call.count() + " times";
         };
     }
 
````

## A.8 KafkaScenarios

`src/testFixtures/java/com/example/autodoc/test/KafkaScenarios.java`

Finds the listener for a topic, builds the records with the listener's deserializers, calls the listener, and records each message sent.

New file. Copy it whole:

````java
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
````

## A.9 KafkaScenarioConfiguration

`src/testFixtures/java/com/example/autodoc/test/KafkaScenarioConfiguration.java`

The test configuration apps import. Provides `KafkaScenarios` and swaps every `ProducerFactory` bean.

New file. Copy it whole:

````java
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
````

## A.10 ScenarioRunner

`src/testFixtures/java/com/example/autodoc/test/ScenarioRunner.java`

Adds `run(name, mvc, recorder, kafka)`. The old three-argument `run` calls it with `null`. Adds the Kafka branch and a package-private constructor that takes labels, used by `KafkaScenariosTest`.

````diff
@@ -25,8 +25,8 @@ import org.springframework.test.web.servlet.MvcResult;
 import tools.jackson.databind.JsonNode;
 
 /**
- * Runs one scenario against the app with its stubs loaded into WireMock, checks the status and the
- * scenario's expectations, and writes its docs in each enabled {@link DocFormat}. Create once per test class;
+ * Runs one scenario against the app with its stubs loaded into WireMock: sends its HTTP request, or delivers its
+ * Kafka messages to the listener. Checks the status or the listener's outcome, and the scenario's expectations, and writes its docs in each enabled {@link DocFormat}. Create once per test class;
  * call {@link #run} from a parameterized test whose context has autodoc.observations.enabled=true and
  * {@link FlowRecorderConfiguration}.
  */
@@ -44,10 +44,14 @@ public class ScenarioRunner {
     }
 
     public ScenarioRunner(AutodocSettings settings, WireMockExtension wireMock, DocWriter writer) {
+        this(settings, wireMock, writer, FlowParticipants.labels(settings.importClasses()));
+    }
+
+    /** @param labels participant labels by id; the library's own tests pass them, as their classes aren't scanned */
+    ScenarioRunner(AutodocSettings settings, WireMockExtension wireMock, DocWriter writer, Map<String, String> labels) {
         this.settings = settings;
         this.wireMock = wireMock;
         this.writer = writer;
-        Map<String, String> labels = FlowParticipants.labels(settings.importClasses());
         this.diagrams = new SequenceModelBuilder(labels, settings);
         this.pages = new ScenarioMarkdown(labels);
         try {
@@ -58,13 +62,32 @@ public class ScenarioRunner {
     }
 
     public void run(String name, MockMvc mvc, FlowRecorder recorder) throws Exception {
+        run(name, mvc, recorder, null);
+    }
+
+    /**
+     * Runs an HTTP or a Kafka scenario. {@code kafka} is needed for Kafka scenarios and for {@code expect.messages};
+     * pass null when the app doesn't use Kafka.
+     */
+    public void run(String name, MockMvc mvc, FlowRecorder recorder, KafkaScenarios kafka) throws Exception {
         Scenario scenario = Scenario.load(settings.scenariosDir(), name);
         scenario.properties().forEach((key, value) -> assertEquals(value, recorder.properties().getProperty(key),
                 "Scenario " + name + " needs " + key + "=" + value + "; run it from a test whose context sets it"));
         Expectations expectations = Expectations.parse(scenario.expect(), name);
+        if (kafka == null && (scenario.isKafka() || !expectations.messages().isEmpty())) {
+            throw new IllegalStateException("Scenario " + name + " uses Kafka: import KafkaScenarioConfiguration and "
+                    + "pass its KafkaScenarios to run()");
+        }
+        if (scenario.isKafka() && !expectations.response().isEmpty()) {
+            throw new IllegalArgumentException("Scenario " + name + ": expect.response is for HTTP scenarios; a Kafka "
+                    + "listener has no response");
+        }
 
         wireMock.resetAll();
         recorder.clear();
+        if (kafka != null) {
+            kafka.clear();
+        }
         List<UUID> stubIds = new ArrayList<>();
         for (JsonNode stub : scenario.stubs()) {
             StubMapping mapping = StubMapping.buildFrom(stub.toString());
@@ -72,29 +95,44 @@ public class ScenarioRunner {
             wireMock.getRuntimeInfo().getWireMock().register(mapping);
         }
 
-        MvcResult result = mvc.perform(request(HttpMethod.valueOf(scenario.method()), scenario.path())
-                        .contentType(MediaType.APPLICATION_JSON)
-                        .content(scenario.request().toString()))
-                .andReturn();
-        MockHttpServletResponse response = result.getResponse();
+        int status = 0;
+        String body = null;
+        Exception resolved = null;
+        Throwable failure = null;
+        if (scenario.isKafka()) {
+            failure = kafka.deliver(scenario.topic(), scenario.messages());
+            checkOutcome(name, scenario.expectedException(), failure);
+        } else {
+            MvcResult result = mvc.perform(request(HttpMethod.valueOf(scenario.method()), scenario.path())
+                            .contentType(MediaType.APPLICATION_JSON)
+                            .content(scenario.request().toString()))
+                    .andReturn();
+            MockHttpServletResponse response = result.getResponse();
+            status = response.getStatus();
+            body = response.getContentAsString();
+            resolved = result.getResolvedException();
+        }
         List<FlowRecorder.Step> roots = recorder.roots();
         List<String> problems = roots.stream().flatMap(FlowRecorder.Step::flatten)
                 .map(FlowRecorder.Step::problem).filter(Objects::nonNull).toList();
         assertTrue(problems.isEmpty(), "Scenario " + name + " has @FlowStep notes that failed: " + problems);
-        assertEquals(scenario.expectedStatus(), response.getStatus(), "Status for scenario " + name);
+        if (!scenario.isKafka()) {
+            assertEquals(scenario.expectedStatus().intValue(), status, "Status for scenario " + name);
+        }
 
         List<ServeEvent> calls = new ArrayList<>(wireMock.getAllServeEvents());
         Collections.reverse(calls);   // WireMock lists newest first
         List<LoggedRequest> requests = calls.stream().map(ServeEvent::getRequest).toList();
-        String body = response.getContentAsString();
-        List<String> failures = expectations.failures(requests, body, expectationText);
+        List<PublishedMessage> published = kafka == null ? List.of() : kafka.published();
+        List<String> failures = expectations.failures(requests, body, published, expectationText);
         assertTrue(failures.isEmpty(), "Scenario " + name + " expectations failed:\n- " + String.join("\n- ", failures));
 
-        SequenceModel model = diagrams.build(roots, response.getStatus(),
-                scenario.method() + " " + scenario.path(), result.getResolvedException());
+        SequenceModel model = scenario.isKafka()
+                ? diagrams.buildKafka(roots, scenario.topic(), failure)
+                : diagrams.build(roots, status, scenario.method() + " " + scenario.path(), resolved);
         String mermaid = MermaidSequence.render(model, scenario.description());
-        ScenarioMarkdown.Report report = new ScenarioMarkdown.Report(name, scenario, response.getStatus(), roots,
-                mermaid, expectationText.section(expectations), calls, stubIds, body);
+        ScenarioMarkdown.Report report = new ScenarioMarkdown.Report(name, scenario, status, failure, roots,
+                mermaid, expectationText.section(expectations), calls, stubIds, body, published);
 
         Path docs = settings.docsDir();
         if (writer.writes(DocFormat.MERMAID)) {
@@ -109,4 +147,15 @@ public class ScenarioRunner {
             writer.write(dir.resolve(name + ".md"), pages.render(report, name + ".svg"));
         }
     }
+
+    /** A Kafka listener must finish, or throw exactly the exception the scenario names. */
+    private static void checkOutcome(String name, String expectedException, Throwable failure) {
+        if (expectedException == null && failure != null) {
+            throw new AssertionError("Scenario " + name + ": the listener threw " + failure, failure);
+        }
+        if (expectedException != null && (failure == null || !failure.getClass().getSimpleName().equals(expectedException))) {
+            throw new AssertionError("Scenario " + name + ": expected the listener to throw " + expectedException
+                    + ", but it " + (failure == null ? "finished" : "threw " + failure), failure);
+        }
+    }
 }
````

## A.11 ScenarioMarkdown

`src/testFixtures/java/com/example/autodoc/test/ScenarioMarkdown.java`

`Report` gains `failure` and `published`. Kafka pages get an outcome line, "Messages received" and "Messages published", and no "Response".

````diff
@@ -1,6 +1,7 @@
 package com.example.autodoc.test;
 
 import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
+import java.util.LinkedHashMap;
 import java.util.List;
 import java.util.Map;
 import java.util.UUID;
@@ -10,21 +11,27 @@ import tools.jackson.databind.JsonNode;
 import tools.jackson.databind.json.JsonMapper;
 
 /**
- * Renders a scenario page: expected behavior, request, diagram, downstream calls and response. The diagram is
- * embedded as a Mermaid block, or as an image file next to the page for tools that can't render Mermaid.
+ * Renders a scenario page: expected behavior, request or received messages, diagram, downstream calls, published
+ * messages and response. The diagram is embedded as a Mermaid block, or as an image file next to the page for tools
+ * that can't render Mermaid.
  */
 final class ScenarioMarkdown {
 
     private static final JsonMapper JSON = JsonMapper.builder().build();
 
     /**
+     * @param status          the HTTP status, or 0 for a Kafka scenario
+     * @param failure         what a Kafka listener threw, or null
      * @param downstreamCalls WireMock serve events in arrival order
      * @param stubIds         ids of the scenario's stubs in registration order, so a match can be named stubs[i]
      * @param mermaid         the sequence diagram as Mermaid text
      * @param expected        the "Expected behavior" section, or "" for none
+     * @param responseBody    the HTTP response body, or null for a Kafka scenario
+     * @param published       Kafka messages the app sent, in order
      */
-    record Report(String name, Scenario scenario, int status, List<FlowRecorder.Step> roots, String mermaid,
-                  String expected, List<ServeEvent> downstreamCalls, List<UUID> stubIds, String responseBody) {
+    record Report(String name, Scenario scenario, int status, Throwable failure, List<FlowRecorder.Step> roots,
+                  String mermaid, String expected, List<ServeEvent> downstreamCalls, List<UUID> stubIds,
+                  String responseBody, List<PublishedMessage> published) {
     }
 
     private final Map<String, String> labels;
@@ -38,15 +45,30 @@ final class ScenarioMarkdown {
         List<FlowRecorder.Step> steps = r.roots().stream().flatMap(FlowRecorder.Step::flatten).toList();
 
         StringBuilder sb = new StringBuilder();
+        Scenario scenario = r.scenario();
         sb.append("# ").append(r.name()).append("\n\n")
-                .append(r.scenario().description()).append("\n\n")
-                .append("**Status:** %d (expected %d) · **Called:** %s\n\n".formatted(
-                        r.status(), r.scenario().expectedStatus(), called(r.roots(), steps)));
+                .append(scenario.description()).append("\n\n");
+        if (scenario.isKafka()) {
+            sb.append("**Outcome:** %s (expected %s) · **Called:** %s\n\n".formatted(
+                    outcome(r.failure() == null ? null : r.failure().getClass().getSimpleName()),
+                    outcome(scenario.expectedException()), called(r.roots(), steps)));
+        } else {
+            sb.append("**Status:** %d (expected %d) · **Called:** %s\n\n".formatted(
+                    r.status(), scenario.expectedStatus(), called(r.roots(), steps)));
+        }
 
         sb.append(r.expected());
 
-        sb.append("## Request\n\n");
-        details(sb, r.scenario().method() + " " + r.scenario().path(), pretty(r.scenario().request()));
+        if (scenario.isKafka()) {
+            sb.append("## Messages received\n\n");
+            for (JsonNode message : scenario.messages()) {
+                details(sb, summary(message.get("topic").asString(), message.has("key") ? message.get("key").asString() : null,
+                        headers(message.path("headers"))), prettyBody(text(message.get("value"))));
+            }
+        } else {
+            sb.append("## Request\n\n");
+            details(sb, scenario.method() + " " + scenario.path(), pretty(scenario.request()));
+        }
 
         sb.append("## Flow\n\n");
         if (image == null) {
@@ -75,12 +97,46 @@ final class ScenarioMarkdown {
             sb.append('\n');
         }
 
-        sb.append("## Response\n\n");
-        details(sb, "%d %s".formatted(r.status(), HttpStatus.valueOf(r.status()).getReasonPhrase()),
-                prettyBody(r.responseBody()));
+        if (!r.published().isEmpty()) {
+            sb.append("## Messages published\n\n");
+            for (PublishedMessage message : r.published()) {
+                details(sb, summary(message.topic(), message.key(), message.headers()), prettyBody(message.value()));
+            }
+        }
+
+        if (!scenario.isKafka()) {
+            sb.append("## Response\n\n");
+            details(sb, "%d %s".formatted(r.status(), HttpStatus.valueOf(r.status()).getReasonPhrase()),
+                    prettyBody(r.responseBody()));
+        }
         return sb.toString().stripTrailing() + "\n";
     }
 
+    /** A Kafka listener's outcome: the exception it threw, or that it finished. */
+    static String outcome(String exception) {
+        return exception == null ? "handled" : "threw " + exception;
+    }
+
+    private static String summary(String topic, String key, Map<String, String> headers) {
+        StringBuilder summary = new StringBuilder(topic);
+        if (key != null) {
+            summary.append(" · key ").append(key);
+        }
+        headers.entrySet().stream().sorted(Map.Entry.comparingByKey())
+                .forEach(h -> summary.append(" · ").append(h.getKey()).append(": ").append(h.getValue()));
+        return summary.toString();
+    }
+
+    private static Map<String, String> headers(JsonNode headers) {
+        Map<String, String> text = new LinkedHashMap<>();
+        headers.properties().forEach(h -> text.put(h.getKey(), h.getValue().asString()));
+        return text;
+    }
+
+    private static String text(JsonNode value) {
+        return value.isString() ? value.asString() : value.toString();
+    }
+
     /** Participants other than the one that received the request, in call order. */
     private String called(List<FlowRecorder.Step> roots, List<FlowRecorder.Step> steps) {
         if (roots.isEmpty()) {
@@ -89,7 +145,8 @@ final class ScenarioMarkdown {
         String receiver = roots.get(0).participant;
         String called = steps.stream()
                 .filter(s -> !s.participant.equals(receiver))
-                .map(s -> labels.getOrDefault(s.participant, s.participant))
+                .map(s -> labels.getOrDefault(s.participant,
+                        SequenceModelBuilder.KAFKA.equals(s.participant) ? "Kafka" : s.participant))
                 .distinct()
                 .collect(Collectors.joining(", "));
         return called.isEmpty() ? "none" : called;
````

## A.12 StaticAutodoc

`src/testFixtures/java/com/example/autodoc/test/StaticAutodoc.java`

The scenario index shows `Kafka <topic>` and the outcome for Kafka scenarios. After this step the library compiles.

````diff
@@ -82,9 +82,11 @@ public final class StaticAutodoc {
                 """);
         for (String name : Scenario.names(settings.scenariosDir()).toList()) {
             Scenario scenario = Scenario.load(settings.scenariosDir(), name);
-            sb.append("| [%s](flows/%s.md) | %s | `%s %s` | %s | %d |\n".formatted(name, name,
-                    scenario.description(), scenario.method(), scenario.path(), properties(scenario),
-                    scenario.expectedStatus()));
+            String request = scenario.isKafka() ? "Kafka " + scenario.topic() : scenario.method() + " " + scenario.path();
+            String expected = scenario.isKafka() ? ScenarioMarkdown.outcome(scenario.expectedException())
+                    : String.valueOf(scenario.expectedStatus());
+            sb.append("| [%s](flows/%s.md) | %s | `%s` | %s | %s |\n".formatted(name, name,
+                    scenario.description(), request, properties(scenario), expected));
         }
         return sb.toString();
     }
````

## A.13 ExpectationsTest

`src/test/java/com/example/autodoc/test/ExpectationsTest.java`

`failures(...)` takes the published messages, so the existing test passes an empty list.

````diff
@@ -58,7 +58,7 @@ class ExpectationsTest {
     }
 
     private List<String> failures(String expect) {
-        return Expectations.parse(JSON.readTree(expect), "test").failures(log(), RESPONSE, text);
+        return Expectations.parse(JSON.readTree(expect), "test").failures(log(), RESPONSE, List.of(), text);
     }
 
     @Test
````

## A.14 Gatling template

`templates/gatling/FlowScenariosSimulation.java`

Skips Kafka scenarios. Apps that copied the template need the same line (B.7).

````diff
@@ -78,6 +78,7 @@ public class FlowScenariosSimulation extends Simulation {
         try (Stream<Path> files = Files.list(SCENARIOS)) {
             return files.filter(p -> p.toString().endsWith(".json")).sorted()
                     .filter(p -> properties(read(p)).equals(PROPERTIES))
+                    .filter(p -> !read(p).has("messages"))     // Kafka scenarios have no HTTP request to load-test
                     .map(p -> {
                         JsonNode s = read(p);
                         return Map.<String, Object>of(
````

## A.15 README

`README.md`

Pointers to the Kafka docs.

````diff
@@ -492,6 +492,7 @@ folder set by `autodoc.scenarios.dir` (2.9). The file name is the scenario's nam
 | `method`, `path`, `request` | The request sent to the app |
 | `properties` | Optional, for example `{ "pricing.use-new": "true" }`. Only the test class with exactly these properties runs the scenario. |
 | `expectedStatus` | The status the app must return |
+| `messages`, `expectedException` | In place of the four request fields, for a flow that starts at a `@KafkaListener`. See `docs/kafka-scenarios.md`. |
 | `expect` | Optional expectations, below |
 | `stubs` | Standard WireMock mappings. Paths start with the prefixes set in `downstreamUrls`. |
 
@@ -505,6 +506,8 @@ folder set by `autodoc.scenarios.dir` (2.9). The file name is the scenario's nam
   values". For "not called at all", give only the method and URL.
 - **`expect.response.bodyPatterns`** checks the app's response body with WireMock matchers.
   `expectedStatus` covers the status.
+- **`expect.messages`** checks the Kafka messages the app publishes: a `topic`, plus optional
+  `headers`, `bodyPatterns`, `count` and `why`. See `docs/kafka-scenarios.md`.
 
 All expectations are checked after each run. Every failure is reported together, and a call
 pattern that matched nothing shows WireMock's diff against the closest request.
@@ -636,7 +639,7 @@ Then:
 6. Read per-step timings from `/actuator/metrics/autodoc.step`. Expose `metrics` with
    `management.endpoints.web.exposure.include=health,metrics`.
 
-The simulation ignores `expect`.
+The simulation ignores `expect`, and skips Kafka scenarios.
 
 ## 2.11 Checklist: files the app gains
 
@@ -667,5 +670,7 @@ The simulation ignores `expect`.
 - **Proxies.** Calls within one class, and `private`, `final` or `static` methods, aren't recorded.
   `docs/load-time-weaving.md` proposes a fix.
 - **Parallel calls.** Steps that overlap in time are drawn inside a `par` block.
+- **Kafka without a broker.** Kafka scenarios call the listener directly, so the container's error
+  handler, retries and dead-letter topics don't run (`docs/kafka-scenarios.md`).
 - **400 bodies.** MockMvc doesn't render the servlet container's error page, so a request rejected
   before the controller shows an empty body.
````

## A.16 Kafka docs

Copy `docs/kafka-scenarios.md` and this file, `docs/kafka-implementation-guide.md`, from the autodoc repo as they are.

## A.17 The library's Kafka test

Optional, but it is how you know the copy works: a small app in `src/test/java/com/example/autodoc/test/kafka/` and the test that runs scenarios against it. Copy all six files whole.

`src/test/java/com/example/autodoc/test/kafka/Ids.java`

````java
package com.example.autodoc.test.kafka;

public final class Ids {

    public static final String ORDERS = "ORDERS";
    public static final String STOCK = "STOCK";

    private Ids() {
    }
}
````

`src/test/java/com/example/autodoc/test/kafka/Order.java`

````java
package com.example.autodoc.test.kafka;

public record Order(String id, String sku, int qty) {
}
````

`src/test/java/com/example/autodoc/test/kafka/Stock.java`

````java
package com.example.autodoc.test.kafka;

import com.example.autodoc.FlowStep;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class Stock {

    private final RestClient client;

    public Stock(@Value("${stock.base-url}") String baseUrl) {
        this.client = RestClient.create(baseUrl);
    }

    @FlowStep(action = "Reserve stock", participant = Ids.STOCK)
    public void reserve(Order order) {
        client.post().uri("/stock/reserve").body("{\"sku\":\"%s\",\"qty\":%d}".formatted(order.sku(), order.qty()))
                .header("Content-Type", "application/json").retrieve().toBodilessEntity();
    }
}
````

`src/test/java/com/example/autodoc/test/kafka/OrderListeners.java`

````java
package com.example.autodoc.test.kafka;

import com.example.autodoc.FlowStep;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

@Component
public class OrderListeners {

    private final Stock stock;
    private final KafkaTemplate<String, Order> template;

    public OrderListeners(Stock stock, KafkaTemplate<String, Order> template) {
        this.stock = stock;
        this.template = template;
    }

    @FlowStep(action = "Handle new orders", participant = Ids.ORDERS)
    @KafkaListener(id = "created", topics = "orders.created", batch = "true")
    public void created(List<ConsumerRecord<String, Order>> records) {
        for (ConsumerRecord<String, Order> record : records) {
            stock.reserve(record.value());
            template.send("orders.reserved", record.key(), record.value());
        }
    }

    @FlowStep(action = "Handle cancelled order", participant = Ids.ORDERS, note = "Order #{#key}")
    @KafkaListener(id = "cancelled", topics = "${topics.cancelled}")
    public void cancelled(@Payload Order order, @Header(KafkaHeaders.RECEIVED_KEY) String key) {
        template.send("orders.released", key, order);
    }
}
````

`src/test/java/com/example/autodoc/test/kafka/KafkaApp.java`

````java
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
````

`src/test/java/com/example/autodoc/test/KafkaScenariosTest.java`

````java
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
````

Then run `./gradlew build`. Expect `KafkaScenariosTest` to report 8 tests passed.

# Part B: adopt it in an app

The example below is a listener that takes a batch of `MySpecialObject` messages, calls a
downstream partner, and publishes a result with `KafkaTemplate`. Swap in your own names.

## B.1 Point the app at the new autodoc

Publish the updated library, then bump the version the app uses. In the app's `build.gradle`:

```groovy
implementation 'com.example:autodoc:<new version>'
testImplementation testFixtures('com.example:autodoc:<new version>')
```

Nothing else changes in the build. autodoc's test fixtures only compile against Spring Kafka; the
app's own `spring-kafka` dependency is the one used at runtime.

## B.2 Annotate the listener

Add a `@FlowStep` to each `@KafkaListener` method you want in a scenario. Its participant is the
app (or the part of the app) that receives the message. Add the action name to your step constants,
as for any other step.

```java
// Steps.java (your existing constants class)
public static final String HANDLE_SPECIAL_OBJECTS = "Handle special objects";
```

```java
@FlowStep(action = Steps.HANDLE_SPECIAL_OBJECTS, participant = Participants.MY_APP)
@KafkaListener(id = "special-objects", topics = "${topics.special-objects}", batch = "true")
public void onMessages(List<ConsumerRecord<String, MySpecialObject>> records) {
    // unchanged
}
```

Rules:

- **The method must be `public`,** and called by Spring, so the `@FlowStep` proxy records it.
- **Give the listener an `id`.** It's not required, but error messages list listeners by id, and an
  id is easier to read than `org.springframework.kafka.KafkaListenerEndpointContainer#0`.
- **Don't set `autoStartup = "true"` on the annotation.** That overrides the property in B.3, and the
  container would try to reach a broker.
- **A `note`** works as on any step, for example `note = "#{#records.size()} records"`.
- **Steps inside the listener** (services, wrappers, clients) need nothing new. They nest under the
  listener's step as usual.
- **The step that sends.** Each `KafkaTemplate.send` is drawn from the innermost step running at the
  time. To draw it from a particular class, give that class's method a `@FlowStep`.

## B.3 Test properties

Listener containers must not start, or they try to connect to a broker. Add the property to the
`@SpringBootTest` of **every** scenario test class, next to `autodoc.observations.enabled`:

```java
@SpringBootTest(properties = {
        "autodoc.observations.enabled=true",
        "spring.kafka.listener.auto-startup=false"})
class FlowScenarioDocsTest extends ScenarioDocsTestSupport {
```

Do the same in every other subclass, such as `NewIdProviderScenarioDocsTest`.

If the app declares `NewTopic` beans, also add `"spring.kafka.admin.auto-create=false"`. Otherwise
`KafkaAdmin` tries to create the topics at startup and waits for a broker that isn't there.

Topic names: the scenario files use the resolved topic name, such as `special-objects.v1`, not the
`${topics.special-objects}` placeholder. If the topic comes from a property, the test context must
resolve it to the name the scenario uses. `application.properties` usually already does this.

Your other integration tests, the ones with `@EmbeddedKafka`, don't change. They don't import
`KafkaScenarioConfiguration`, so they keep their real producer and broker.

## B.4 `ScenarioDocsTestSupport`

Three changes: import `KafkaScenarioConfiguration`, autowire `KafkaScenarios`, and pass it to
`RUNNER.run(...)`. The whole file, with the changed lines marked `// new` or `// changed`:

```java
package com.example.router.docs;

import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;

import com.example.autodoc.test.FlowRecorder;
import com.example.autodoc.test.FlowRecorderConfiguration;
import com.example.autodoc.test.KafkaScenarioConfiguration;                      // new
import com.example.autodoc.test.KafkaScenarios;                                  // new
import com.example.autodoc.test.ScenarioRunner;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@AutoConfigureMockMvc
@Import({FlowRecorderConfiguration.class, KafkaScenarioConfiguration.class})     // changed
abstract class ScenarioDocsTestSupport {

    @RegisterExtension
    static WireMockExtension downstream = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true))
            .build();

    private static final ScenarioRunner RUNNER = new ScenarioRunner(RouterAutodoc.SETTINGS, downstream);

    @DynamicPropertySource
    static void downstreamUrls(DynamicPropertyRegistry registry) {
        // unchanged
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    FlowRecorder recorder;

    @Autowired                                                                   // new
    KafkaScenarios kafka;                                                        // new

    void run(String scenario) throws Exception {
        RUNNER.run(scenario, mvc, recorder, kafka);                              // changed
    }
}
```

The test classes don't change apart from B.3. `FlowScenarioDocsTest` already runs every scenario
file in the folder, so Kafka scenarios run next to the HTTP ones.

What `KafkaScenarioConfiguration` does in these tests:

- **Every `ProducerFactory` bean is swapped** for a mock that records each send. `KafkaTemplate`
  works as normal, but nothing reaches a broker. This also applies to HTTP scenarios, so a controller
  that publishes can be checked with `expect.messages`.
- **A transactional `ProducerFactory`** (one with a `transaction-id-prefix`) fails the test with
  "autodoc can't record a transactional ProducerFactory".
- **A `KafkaTemplate` built around a factory that isn't a bean** (`new DefaultKafkaProducerFactory<>(...)`
  inside a `@Bean` method for the template) isn't swapped. Make the factory its own `@Bean`.

## B.5 Scenario files

Put them in the same folder as the HTTP scenarios (`src/test/resources/scenarios/`). The file name is
the scenario name.

### A batch that is handled: `special-objects-handled.json`

```json
{
  "description": "Special objects are enriched and forwarded",
  "messages": [
    { "topic": "special-objects.v1", "key": "S-1",
      "headers": { "eventType": "SpecialObjectCreated" },
      "value": { "id": "S-1", "kind": "GOLD", "amount": 12 } },
    { "topic": "special-objects.v1", "key": "S-2",
      "value": { "id": "S-2", "kind": "SILVER", "amount": 3 } }
  ],
  "stubs": [
    { "request": { "method": "POST", "urlPath": "/partner-a/enrich" },
      "response": { "status": 200, "jsonBody": { "score": 7 } } }
  ],
  "expect": {
    "calls": [
      { "request": { "method": "POST", "urlPath": "/partner-a/enrich" }, "count": 2 }
    ],
    "messages": [
      { "topic": "special-objects.enriched.v1", "count": 2,
        "why": "Downstream consumers read only enriched objects" },
      { "topic": "special-objects.enriched.v1",
        "headers": { "eventType": { "equalTo": "SpecialObjectEnriched" } },
        "bodyPatterns": [
          { "matchesJsonPath": { "expression": "$.id", "equalTo": "S-2" } },
          { "matchesJsonPath": { "expression": "$.score", "equalTo": "7" } }
        ] }
    ]
  }
}
```

### The listener throws: `special-objects-partner-down.json`

```json
{
  "description": "Partner A is down, so the batch fails and nothing is forwarded",
  "messages": [
    { "topic": "special-objects.v1", "key": "S-1",
      "value": { "id": "S-1", "kind": "GOLD", "amount": 12 } }
  ],
  "expectedException": "ServiceUnavailable",
  "stubs": [
    { "request": { "method": "POST", "urlPath": "/partner-a/enrich" },
      "response": { "status": 503 } }
  ],
  "expect": {
    "messages": [ { "topic": "special-objects.enriched.v1", "count": 0 } ]
  }
}
```

`expectedException` is the simple class name of what the listener throws, as the scenario page
shows it. With `RestClient`, a 503 is `ServiceUnavailable`. If unsure, leave it out, run the
scenario, and copy the name from the failure: "the listener threw ...".

### An HTTP scenario that checks a publish

Add `expect.messages` to any existing HTTP scenario whose controller publishes. Nothing else changes:

```json
"expect": {
  "messages": [
    { "topic": "audit.v1", "count": 1,
      "bodyPatterns": [ { "matchesJsonPath": "$.requestId" } ] }
  ]
}
```

### Field rules

| Field | Rule |
| --- | --- |
| `messages[].topic` | Required. Every entry in one scenario uses the same topic, and exactly one `@KafkaListener` must listen to it. |
| `messages[].value` | Required. A JSON object or array is sent as JSON text. A JSON string is sent as its text, for a `StringDeserializer` or a non-JSON format. |
| `messages[].key` | Optional. Sent as text, through the key deserializer. |
| `messages[].headers` | Optional. Name to text value. |
| `expectedException` | Optional. Leave it out when the listener must finish normally. |
| `method`, `path`, `request`, `expectedStatus` | Not allowed with `messages`. |
| `expect.response` | Not allowed in a Kafka scenario. |
| `expect.messages[].topic` | Required. |
| `expect.messages[].count` | Exact count. Leave it out for "at least once". `0` for "never". |
| `expect.messages[].headers`, `bodyPatterns` | WireMock matchers, as in `docs/wiremock-patterns.md`. The body is the value as the app's serializer wrote it. |

How a message reaches the listener:

- **A batch listener** (`List<ConsumerRecord<...>>`, or `batch = "true"`) gets all the scenario's
  messages in one call.
- **A record listener** (`ConsumerRecord<...>`, or `@Payload` and `@Header` parameters) takes
  exactly one message per scenario. More than one fails the scenario.
- **The value is turned into `MySpecialObject`** by the deserializer configured for the listener's
  consumer factory, such as `spring.kafka.consumer.value-deserializer` with
  `spring.json.value.default.type`. If that deserializer returns null, the scenario fails and shows
  the headers. Usually that means a type header or the default type is missing.

## B.6 Write and check the docs

Run the same commands as for HTTP scenarios:

```bash
./gradlew build                                                       # writes the docs
./gradlew :<app>:test --tests '*FlowScenarioDocsTest' -Pautodoc.scenario=special-objects-handled
./gradlew build -Pautodoc.docs.verify=true                            # CI: fails on uncommitted docs
```

What to look for in `docs/flows/special-objects-handled.md`:

- The diagram starts with an arrow from `Kafka` to your app, labeled "Handle special objects".
- Each send is an arrow back to `Kafka`, labeled with the topic.
- The header line reads "**Outcome:** handled (expected handled)", in place of the status.
- "Messages received" and "Messages published" sections list each message.

For `special-objects-partner-down.md`, the diagram ends with a crossed arrow back to Kafka naming
`ServiceUnavailable`, and the outcome line reads "threw ServiceUnavailable".

The existing HTTP scenario docs don't change. Expect an empty diff for them.

## B.7 Gatling

If the app copied `templates/gatling/FlowScenariosSimulation.java`, add the one line from step A.14
to the copy. Otherwise the simulation fails on Kafka scenarios, which have no `method` or `path`.

## B.8 When a scenario fails

| Message | Cause and fix |
| --- | --- |
| `... uses Kafka: import KafkaScenarioConfiguration and pass its KafkaScenarios to run()` | B.4 is missing. |
| `No @KafkaListener listens to <topic>. Listeners: [...]` | The scenario's topic doesn't match a listener's resolved topic. The message lists every listener and its topics. |
| `More than one @KafkaListener listens to <topic>` | Two listeners read one topic. autodoc can't choose; give one of them a different topic in the test properties. |
| `The listener for <topic> takes one record; ...` | A record listener got more than one message. Split the scenario. |
| `The listener's value deserializer returned null ...` | The value doesn't match the deserializer: check the default type or the type header. |
| `the listener threw ...` | The listener failed and the scenario has no `expectedException`. Add it if the failure is the point of the scenario. |
| `expected the listener to throw X, but it finished` | The listener didn't fail. Check the stubs. |
| `A message to <topic>: expected to be published, but it was published 0 times` | No send matched. The failure shows WireMock's diff against the closest message sent. |
| `autodoc can't record a transactional ProducerFactory` | Not supported. See B.4. |
| Test hangs at startup, then logs broker connection errors | B.3 is missing in that test class, or a listener sets `autoStartup = "true"`, or `KafkaAdmin` is creating topics. |
| Diagram starts from the controller's participant, or shows no Kafka arrow | `@FlowStep` is missing from the listener (B.2). |

## B.9 Limits

- **No container behavior.** The error handler, retries, dead-letter topics and offset commits don't
  run. A scenario shows what the listener method itself does.
- **One topic per scenario.**
- **Producer factories must be beans; no transactions.**
- **Other threads.** A listener that hands work to another thread needs the observation scope from
  README section 2.5, "Steps on other threads".
