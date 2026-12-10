# Naming downstream calls without wrapper steps

autodoc normally shows a downstream call when a `@FlowStep` method on the downstream participant
makes it. Some apps call their clients straight from service code, for example generated OpenAPI
clients that live in another repo. Those calls have no step of their own, so they're missing from
the sequence diagrams.

This feature draws them anyway. Each request WireMock receives during a scenario becomes a named
step, under the `@FlowStep` that made it:

```
UPSTREAM->>APP: Place order
APP->>APP: Check order
APP->>INVENTORY: Check stock
INVENTORY-->>APP: response
APP->>PRICING: Get price quote
PRICING--xAPP: 503 Service Unavailable
APP-->>UPSTREAM: 200 OK
```

## What you add to your app

Main code gets only participant constants. Everything else is test code.

### 1. A participant for each downstream system

Skip any you already have. In `<app>/src/main/java/.../flow/Participants.java`:

```java
@FlowParticipant(label = "Inventory Service")
public static final String INVENTORY = "INVENTORY";

@FlowParticipant(label = "Pricing Service")
public static final String PRICING = "PRICING";
```

### 2. A `calls` entry for each downstream endpoint

In `<app>/src/test/resources/autodoc-glossary.json`. Keep any `endpoints` and `fields` you have:

```json
{
  "calls": [
    { "step": "Check stock", "participant": "INVENTORY",
      "request": { "method": "GET", "urlPathTemplate": "/inventory/stock/{sku}" } },
    { "step": "Get price quote", "participant": "PRICING",
      "request": { "method": "POST", "urlPath": "/pricing/quote" } }
  ]
}
```

- **`step`** is the arrow's text.
- **`participant`** is an id from step 1.
- **`request`** is a WireMock request pattern, the same syntax as a stub's `request`. Paths start
  with the prefixes your `downstreamUrls` method sets. Use `urlPathTemplate` or `urlPathPattern`
  so one entry covers every scenario.
- **The first entry that matches wins**, so put specific entries before general ones.

### 3. The listener on your scenario tests' WireMock

In `ScenarioDocsTestSupport`, add `.extensions(...)` to the WireMock options:

```java
static WireMockExtension downstream = WireMockExtension.newInstance()
        .options(wireMockConfig().dynamicPort().http2PlainDisabled(true)
                .extensions(AutodocWireMock.listener()))
        .build();
```

Import `com.example.autodoc.test.AutodocWireMock`, or your renamed package.

### 4. Optional: a different name in one scenario

A stub's `name` and `metadata.participant` override the `calls` entry, for that scenario only:

```json
{ "name": "Check status (pending)",
  "metadata": { "participant": "ORDERS" },
  "request": { "method": "GET", "urlPath": "/orders/status/A1" },
  "response": { "status": 200, "headers": { "Content-Type": "application/json" },
                "jsonBody": { "state": "PENDING" } } }
```

That's all. Scenario files, `downstreamUrls`, `ScenarioRunner` and your existing `@FlowStep`s stay as
they are.

## How a call is named

In this order:

1. The matched stub's `name` and `metadata.participant`, each one if present.
2. The first `calls` entry whose `request` matches.
3. Otherwise the method and path, such as `GET /other/thing`, on a participant labeled
   "Downstream". Add a `calls` entry when you see one.

## Where a call is drawn

- **Under the step waiting for it.** WireMock runs in the same JVM as the test. When a request
  arrives, the step that made the call is still open, so the call nests under it.
- **Not inside a step on another participant.** A step like `@FlowStep(participant = INVENTORY)`
  already draws the arrow to that system, so calls made inside it aren't drawn again. Existing
  wrapper steps and this feature can be mixed.
- **Failures.** A 4xx or 5xx status draws a failed reply with the status. A WireMock `fault` draws
  the fault's name.
- **After every step returned**, for example a call made on another thread, the call goes under the
  entry step.

## Limits

- **Only the sequence diagrams.** The static graph (`flow.mmd`) is built from the code, and these
  names aren't in the code.
- **Parallel calls.** A call made while two sibling steps are open goes under their parent. Calls
  are drawn one after another, in the order they arrived, which can vary between runs and make
  `autodoc.docs.verify` fail.
- **Gatling ignores all of this.** It doesn't change the load test.

## Updating your enterprise copy of autodoc by hand

The change is all in the test-fixtures source set,
`src/testFixtures/java/com/example/autodoc/test/`. If you renamed the package with
`scripts/change-group.sh`, change the `package` lines and imports to match. The full diff is in
[pull request #19](https://github.com/jwdomes/autodoc/pull/19), or run
`gh pr diff 19 --repo jwdomes/autodoc`.

| File | Change |
| --- | --- |
| `AutodocWireMock.java` | **New.** The WireMock listener, and how each call is named. Copy it whole. |
| `FlowRecorder.java` | `Step.context` can be null, for a call. `Step` gains a private `callFailure` field and a second constructor, plus `isDownstreamCall()` and `failure()`. `problem()` returns null for a call. New method `downstreamCall(action, participant, failure)`. |
| `Glossary.java` | A third record component, `List<Call> calls`, with the nested record `Call(step, participant, request)`. The two-argument constructor stays, for existing callers. `load` passes three nulls when there's no file. |
| `SequenceModelBuilder.java` | In `addStep`, the reply uses `step.failure()` in place of `step.context.getError()`. |
| `ScenarioRunner.java` | The labels map becomes a `HashMap` with the "Downstream" label added. The glossary is loaded once and its `calls` kept. `run` wraps `mvc.perform(...)` in `AutodocWireMock.start(...)` and `AutodocWireMock.stop()` in a `finally`. |
| `src/test/.../AutodocWireMockTest.java` | **New.** Tests for the above. Copy it whole. |

Then:

1. Run `./gradlew build` in your autodoc copy.
2. Publish it with a new version.
3. Bump the version in your app, and add the four steps above.
4. Run the app's build and review the doc diff.
