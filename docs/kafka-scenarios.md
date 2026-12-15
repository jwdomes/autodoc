# Kafka scenarios

A Kafka scenario documents a flow that starts when a `@KafkaListener` receives messages, rather than
with an HTTP request. Any scenario, HTTP or Kafka, can also check the Kafka messages the app
publishes.

No broker is involved. autodoc calls the listener directly, through the same Spring Kafka adapter
the listener container uses, and swaps the app's producer for one that records each message.

## What the app adds

1. **Test properties.** Listener containers must not start, or they try to connect to a broker. Add
   this to the scenario test classes' `@SpringBootTest(properties = ...)`:

   ```
   spring.kafka.listener.auto-startup=false
   ```

2. **`ScenarioDocsTestSupport`.** Import `KafkaScenarioConfiguration`, and pass `KafkaScenarios` to
   `run()`:

   ```java
   @AutoConfigureMockMvc
   @Import({FlowRecorderConfiguration.class, KafkaScenarioConfiguration.class})
   abstract class ScenarioDocsTestSupport {

       // WireMock, RUNNER and downstreamUrls as before

       @Autowired
       MockMvc mvc;

       @Autowired
       FlowRecorder recorder;

       @Autowired
       KafkaScenarios kafka;

       void run(String scenario) throws Exception {
           RUNNER.run(scenario, mvc, recorder, kafka);
       }
   }
   ```

3. **`@FlowStep` on the listener method.** Its participant is the one that received the message.

   ```java
   @FlowStep(action = Steps.HANDLE_NEW_ORDERS, participant = Participants.ORDERS)
   @KafkaListener(id = "orders-created", topics = "${topics.orders-created}", batch = "true")
   public void created(List<ConsumerRecord<String, OrderCreated>> records) { ... }
   ```

4. **Scenario files**, in the same folder as the HTTP ones (below).

Optional: a `@FlowParticipant` with the id `KAFKA` changes Kafka's label in the diagrams from
"Kafka".

## Scenario file

```json
{
  "description": "New orders reserve stock",
  "messages": [
    { "topic": "orders.created", "key": "A1",
      "headers": { "eventType": "OrderCreated" },
      "value": { "id": "A1", "sku": "SKU-1", "qty": 2 } }
  ],
  "stubs": [ ... ],
  "expect": {
    "calls": [ { "request": { "method": "POST", "urlPath": "/stock/reserve" }, "count": 1 } ],
    "messages": [
      { "topic": "orders.reserved", "count": 1,
        "bodyPatterns": [ { "matchesJsonPath": { "expression": "$.sku", "equalTo": "SKU-1" } } ],
        "why": "Fulfilment needs reserved orders" }
    ]
  }
}
```

| Field | Notes |
| --- | --- |
| `messages` | Replaces `method`, `path`, `request` and `expectedStatus`. Each entry has a `topic` and a `value`, and optionally a `key` and `headers`. |
| `expectedException` | Optional. The simple class name of the exception the listener must throw, such as `ServiceUnavailable`. Leave it out when the listener must finish normally. |
| `properties`, `stubs` | As for HTTP scenarios |
| `expect.calls` | As for HTTP scenarios |
| `expect.messages` | Messages the app must publish, below |
| `expect.response` | Not allowed: a listener has no response |

**How messages are delivered:**

- **All messages in one scenario go to one topic,** and one `@KafkaListener` must listen to it. If no
  listener or more than one does, the scenario fails and lists every listener with its topics.
- **A batch listener** (`List<ConsumerRecord<...>>`, or `batch = "true"`) gets all the messages in
  one call. **A record listener** takes one message per scenario.
- **Values and keys are turned into objects** by the deserializers the listener's consumer factory is
  configured with, such as `spring.kafka.consumer.value-deserializer`. A `value` written as a JSON
  string is sent as its text; anything else is sent as JSON.
- **Arguments are converted as in production:** `ConsumerRecord`, a list of them, `@Payload` and
  `@Header` all work. An `Acknowledgment` parameter gets one that does nothing.

## Checking published messages

`expect.messages` works like `expect.calls`, with WireMock's matchers:

- **`topic`** (required): the topic the message was sent to.
- **`headers`** and **`bodyPatterns`**: WireMock patterns, as in `docs/wiremock-patterns.md`. The body
  is the message value as the app's serializer wrote it.
- **`count`**: the exact number of matching messages. Leave it out for "at least once".
- **`why`**: optional text explaining it.

It works in HTTP scenarios too, for a controller that publishes. A message that matched nothing shows
WireMock's diff against the closest message sent.

On the page, each entry reads like "**A message to orders.reserved** is published once".

## The diagram and page

```mermaid
sequenceDiagram
    participant KAFKA as Kafka
    participant ORDERS as Orders
    participant STOCK as Stock
    KAFKA->>ORDERS: Handle new orders
    ORDERS->>STOCK: Reserve stock
    STOCK-->>ORDERS: response
    ORDERS->>KAFKA: orders.reserved
```

- **The flow starts at Kafka,** with the listener's step.
- **Each published message** is an arrow from the step that sent it to Kafka, labeled with the topic.
  A `@FlowStep` whose participant is `KAFKA` already stands for a send, so nothing extra is drawn
  under it.
- **A listener that throws** ends with a failed arrow back to Kafka, naming the exception.
- **The page** shows "Outcome: handled" or "threw <exception>" in place of the status, and lists the
  messages received and published.
- **The scenario index** in the static docs shows `Kafka <topic>` as the request.

## Limits

- **No broker, so no container behavior.** The container's error handler, retries, dead-letter
  topics and offset commits don't run. The scenario shows what the listener itself does.
- **Deserializer instances.** When the consumer factory was given a deserializer object in code,
  autodoc uses that object as it is. When it's configured by class name, autodoc creates one and
  configures it from the factory's properties, as Kafka would.
- **Producer factories must be beans.** autodoc replaces every `ProducerFactory` bean. A
  `KafkaTemplate` built around a factory that isn't a bean would try to reach a broker.
- **No transactions.** A transactional `ProducerFactory` fails the test.
- **Other threads.** A listener that hands work to another thread needs the observation scope from
  README section 2.5, "Steps on other threads".
- **Gatling** skips Kafka scenarios.

## Implementing it by hand

`docs/kafka-implementation-guide.md` gives every change to the library, as diffs and whole files,
and every change an app makes, with example scenarios and a troubleshooting table.
