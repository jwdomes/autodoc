# WireMock patterns for scenarios

Examples of WireMock's matching and response syntax, as used in scenario files. Section 3 covers
fields inside arrays.

Every example here was checked against WireMock 3.13.2, the version autodoc uses.

## Where patterns go

The same matchers work in three places in a scenario:

| Block | What it matches |
| --- | --- |
| `stubs[].request` | Which downstream request gets this stub's response |
| `expect.calls[].request` | Which downstream calls the expectation counts. Next to `request`, `count` gives the exact number and `why` the reason. |
| `expect.response.bodyPatterns` | The app's own response body |

A `request` block takes the URL, method, `queryParameters`, `headers` and `bodyPatterns`.
`expect.response.bodyPatterns` takes only body patterns. Section 5 shows a complete `expect` block.

The examples match against this body:

```json
{
  "orderId": "A1",
  "customer": {
    "id": "C1",
    "tier": "GOLD",
    "address": { "city": "Springfield", "country": "US" }
  },
  "tags": ["urgent", "gift"],
  "items": [
    { "sku": "SKU-1", "qty": 2, "price": 10.5, "status": "OK" },
    { "sku": "SKU-2", "qty": 1, "price": 4, "status": "OK" }
  ],
  "shipments": [
    { "id": "S1", "lines": [ { "sku": "SKU-1" } ] },
    { "id": "S2", "lines": [ { "sku": "SKU-2" } ] }
  ]
}
```

## 1. Matching the URL, query and headers

```json
{ "method": "GET", "urlPath": "/inventory/stock/SKU-1" }
```

| Key | Matches |
| --- | --- |
| `url` | Path and query string, exactly |
| `urlPath` | Path only, exactly. Query parameters are matched separately. |
| `urlPathPattern` | Path by regex, such as `"/inventory/stock/SKU-[0-9]+"` |
| `urlPattern` | Path and query by regex |
| `urlPathTemplate` | Path with named parts, checked in `pathParameters` |

A path template:

```json
{
  "method": "GET",
  "urlPathTemplate": "/inventory/stock/{sku}",
  "pathParameters": { "sku": { "equalTo": "SKU-1" } }
}
```

Query parameters and headers:

```json
{
  "method": "GET",
  "urlPath": "/inventory/stock/SKU-1",
  "queryParameters": {
    "warehouse": { "equalTo": "EAST" },
    "debug": { "absent": true }
  },
  "headers": {
    "X-Correlation-Id": { "matches": "[0-9a-f-]{36}" }
  }
}
```

`"method": "ANY"` matches every method.

## 2. Matching body fields

Each entry in `bodyPatterns` must match. `matchesJsonPath` picks a value with a
[JsonPath](https://github.com/json-path/JsonPath) expression and checks it with a matcher:

```json
"bodyPatterns": [
  { "matchesJsonPath": "$.orderId" },
  { "matchesJsonPath": { "expression": "$.orderId", "equalTo": "A1" } },
  { "matchesJsonPath": { "expression": "$.discountCode", "absent": true } },
  { "matchesJsonPath": { "expression": "$.orderId", "matches": "A[0-9]+" } },
  { "matchesJsonPath": { "expression": "$.orderId",
      "and": [ { "matches": "A.*" }, { "doesNotContain": "Z" } ] } }
]
```

| Matcher | Passes when the value |
| --- | --- |
| (expression only) | exists |
| `equalTo` | equals the text. Numbers compare as text, so write `"2"`. |
| `absent: true` | doesn't exist |
| `contains`, `doesNotContain` | contains the text, or doesn't |
| `matches`, `doesNotMatch` | matches the regex, or doesn't |
| `and`, `or` | passes all, or any, of a list of matchers |
| `equalToJson` | equals this JSON |

To compare the whole body, use `equalToJson`:

```json
{ "equalToJson": { "orderId": "A1", "items": "${json-unit.ignore}" }, "ignoreExtraElements": true }
```

- `ignoreExtraElements` allows fields the pattern doesn't list.
- `"${json-unit.ignore}"` accepts any value.
- `"${json-unit.any-string}"` and `"${json-unit.any-number}"` accept any value of that type.

### Several fields of one object

An object that isn't in an array has only one copy, so separate patterns all check the same object:

```json
{ "matchesJsonPath": { "expression": "$.customer.id", "equalTo": "C1" } },
{ "matchesJsonPath": { "expression": "$.customer.tier", "equalTo": "GOLD" } },
{ "matchesJsonPath": { "expression": "$.customer.address.country", "equalTo": "US" } }
```

Each one reads as a sentence on the docs page. For many fields, compare the object as JSON instead:

```json
{ "matchesJsonPath": {
    "expression": "$.customer",
    "equalToJson": {
      "id": "C1",
      "tier": "GOLD",
      "address": { "country": "US" } },
    "ignoreExtraElements": true } }
```

`ignoreExtraElements` applies at every level, so `address` can have fields the pattern doesn't list.
Without it, the object must match exactly.

## 3. Fields inside arrays

### Some element has a value

Use a filter, `[?(...)]`. The pattern passes when at least one element matches:

```json
{ "matchesJsonPath": "$.items[?(@.sku == 'SKU-1')]" }
```

A `[*]` path with a matcher also passes when **any** element matches:

```json
{ "matchesJsonPath": { "expression": "$.items[*].sku", "equalTo": "SKU-1" } }
```

It passes even though `SKU-2` is also in the list. It does not mean every SKU is `SKU-1`.

### One element with several values

Two separate patterns, one for `sku` and one for `qty`, can each pass on a *different* element. Tie
the checks to one element in one of these ways.

**One filter.** Short, but every condition goes on one line, because a JSON string can't span
lines:

```json
{ "matchesJsonPath": "$.items[?(@.sku == 'SKU-1' && @.qty == 2)]" }
```

**The element as JSON, picked by a key.** Best for many fields. A filter always returns a list, so
wrap the element in `[ ]`:

```json
{ "matchesJsonPath": {
    "expression": "$.items[?(@.sku == 'SKU-1')]",
    "equalToJson": [
      { "sku": "SKU-1",
        "qty": 2,
        "status": "OK",
        "price": 10.5 }
    ],
    "ignoreExtraElements": true } }
```

`ignoreExtraElements` lets the element have fields the pattern doesn't list. The placeholders from
section 2, such as `${json-unit.ignore}`, work here too.

**The element as JSON, picked by position.** An index returns the element itself, so no `[ ]`:

```json
{ "matchesJsonPath": {
    "expression": "$.items[0]",
    "equalToJson": {
      "sku": "SKU-1",
      "qty": 2,
      "status": "OK" },
    "ignoreExtraElements": true } }
```

Only use a position when the order is part of the contract.

**One pattern per field, each picking the element by the same key.** They check the same element
as long as the key is unique in the array:

```json
{ "matchesJsonPath": { "expression": "$.items[?(@.sku == 'SKU-1')].qty", "equalTo": "2" } },
{ "matchesJsonPath": { "expression": "$.items[?(@.sku == 'SKU-1')].status", "equalTo": "OK" } }
```

A failure names the exact field, and each pattern can take a glossary label, so the docs page reads
as sentences (section 6). The JSON forms above show on the page as code.

### By position

`[0]` is the first element, and `[-1]` the last:

```json
{ "matchesJsonPath": { "expression": "$.items[0].sku", "equalTo": "SKU-1" } },
{ "matchesJsonPath": { "expression": "$.items[-1].sku", "equalTo": "SKU-2" } }
```

Only use a position when the order is part of the contract. To check a whole element by position,
see "One element with several values".

### Number of elements

```json
{ "matchesJsonPath": { "expression": "$.items.length()", "equalTo": "2" } }
```

### Every element, or no element

JsonPath has no "every element" check. Say that no element breaks the rule, with `absent`:

```json
{ "matchesJsonPath": { "expression": "$.items[?(@.status != 'OK')]", "absent": true } },
{ "matchesJsonPath": { "expression": "$.items[?(@.qty <= 0)]", "absent": true } }
```

These read as "every item is OK" and "every quantity is positive". The same form checks that an
element is missing:

```json
{ "matchesJsonPath": { "expression": "$.items[?(@.sku == 'SKU-9')]", "absent": true } }
```

### Arrays of plain values

`@` is the value itself:

```json
{ "matchesJsonPath": "$.tags[?(@ == 'urgent')]" }
```

Or check the list with `contains`:

```json
{ "matchesJsonPath": { "expression": "$.tags", "contains": "urgent" } }
```

### Arrays inside arrays

All three of these pass:

```json
{ "matchesJsonPath": "$.shipments[*].lines[?(@.sku == 'SKU-2')]" },
{ "matchesJsonPath": "$.shipments[?(@.lines[?(@.sku == 'SKU-2')])]" },
{ "matchesJsonPath": "$..lines[?(@.sku == 'SKU-2')]" }
```

- The first finds the line in any shipment.
- The second finds the shipment that has the line.
- The third uses `..`, which searches at any depth. It is short, but can match a field of the same
  name somewhere else in the body.

### The whole array

Compare a list exactly, or in any order:

```json
{ "matchesJsonPath": { "expression": "$.items[*].sku", "equalToJson": ["SKU-1", "SKU-2"] } },
{ "matchesJsonPath": { "expression": "$.items[*].sku", "equalToJson": ["SKU-2", "SKU-1"],
    "ignoreArrayOrder": true } }
```

`ignoreExtraElements` also ignores extra array items. This pattern passes on the sample body, which
has two items:

```json
{ "equalToJson": { "items": [ { "sku": "SKU-1" } ] }, "ignoreExtraElements": true }
```

Use `.length()` as well if the count matters.

### Comparisons, lists and regex in filters

```json
{ "matchesJsonPath": "$.items[?(@.price > 5)]" },
{ "matchesJsonPath": "$.items[?(@.status in ['OK', 'HELD'])]" },
{ "matchesJsonPath": "$.items[?(@.sku =~ /SKU-\\d+/)]" }
```

In JSON, a regex backslash is written twice: `\\d`.

## 4. Stub responses

A JSON response:

```json
"response": {
  "status": 200,
  "headers": { "Content-Type": "application/json" },
  "jsonBody": { "available": 12 }
}
```

An error from the downstream service:

```json
"response": {
  "status": 503,
  "headers": { "Content-Type": "application/json" },
  "jsonBody": { "error": "Inventory unavailable" }
}
```

A broken connection, for testing the app's error handling:

```json
"response": { "fault": "CONNECTION_RESET_BY_PEER" }
```

Other faults are `EMPTY_RESPONSE`, `MALFORMED_RESPONSE_CHUNK` and `RANDOM_DATA_THEN_CLOSE`.

### Different responses to repeated calls

Sometimes the app calls the same endpoint twice in a row, and each call needs a different answer.
For example, a status check returns `PENDING` and then `DONE`.

**First, look for a difference between the calls.** If they differ in a query parameter, header or
body field, give each stub a pattern on that value. Each stub then matches only its own call. This
needs nothing else, and it behaves the same under load.

**If the calls are identical, use a state machine.** WireMock has no list of responses to return in
order. It does have named state machines, which it calls "scenarios". These are not autodoc's
scenario files. A state machine works like this:

- It has a name, set by `scenarioName`, and a current state. Every state machine starts in the
  state `Started`.
- A stub with `requiredScenarioState` only matches while the current state has that value.
- When that stub matches, the state changes to its `newScenarioState`.

Two stubs for the same request:

```json
"stubs": [
  { "scenarioName": "order-status-A1",
    "requiredScenarioState": "Started",
    "newScenarioState": "second call",
    "request": { "method": "GET", "urlPath": "/status/A1" },
    "response": { "status": 200, "headers": { "Content-Type": "application/json" },
                  "jsonBody": { "state": "PENDING" } } },
  { "scenarioName": "order-status-A1",
    "requiredScenarioState": "second call",
    "newScenarioState": "Started",
    "request": { "method": "GET", "urlPath": "/status/A1" },
    "response": { "status": 200, "headers": { "Content-Type": "application/json" },
                  "jsonBody": { "state": "DONE" } } }
]
```

What happens on each call:

| Call | State before | Stub that matches | Response | State after |
| --- | --- | --- | --- | --- |
| 1 | `Started` | the first | `PENDING` | `second call` |
| 2 | `second call` | the second | `DONE` | `Started` |
| 3 | `Started` | the first | `PENDING` | `second call` |

- **The state names are labels you choose,** except `Started`. Name them after the step, such as
  `second call` or `after retry`.
- **For three or more responses,** add a stub per call and chain the states: `Started`, then
  `second call`, then `third call`.
- **The last stub returns to `Started`,** so the sequence repeats. Without that, every later call
  gets the last response.
- **Every scenario run starts at `Started`.** autodoc resets WireMock before loading each scenario's
  stubs.
- **Check the number of calls** with `count` in `expect.calls`:
  `{ "request": { "method": "GET", "urlPath": "/status/A1" }, "count": 2 }`.

**Under Gatling,** all scenario files' stubs are loaded into one WireMock at once:

- **Use a `scenarioName` unique to the scenario file.** Two files with the same name would move each
  other's state.
- **Concurrent users share one state.** Any one user can get either response, so the order only
  holds overall.

### Values copied from the request

Response templates can copy values from the request. They need
`"transformers": ["response-template"]` on the response:

```json
"response": {
  "status": 200,
  "headers": { "Content-Type": "application/json" },
  "jsonBody": {
    "firstSku": "{{jsonPath request.body '$.items[0].sku'}}",
    "count": "{{size (jsonPath request.body '$.items')}}"
  },
  "transformers": ["response-template"]
}
```

This returns `{"firstSku":"SKU-1","count":"2"}`. Values come out as text.

To build an array with one entry per request item, loop with `#each`. The template goes in `body`,
as a string:

```json
"response": {
  "status": 200,
  "headers": { "Content-Type": "application/json" },
  "body": "[{{#each (jsonPath request.body '$.items') as |item|}}{\"sku\":\"{{item.sku}}\",\"price\":1}{{#unless @last}},{{/unless}}{{/each}}]",
  "transformers": ["response-template"]
}
```

This returns `[{"sku":"SKU-1","price":1},{"sku":"SKU-2","price":1}]`.

Prefer fixed bodies. A scenario reads more clearly when the stub shows exactly what comes back.

### Delays and timeouts

A slow response. WireMock waits this long before it sends anything:

```json
"response": {
  "status": 200,
  "headers": { "Content-Type": "application/json" },
  "jsonBody": { "price": 10 },
  "fixedDelayMilliseconds": 1000
}
```

**Forcing a timeout.** WireMock has no "timeout" response. Make the delay longer than the app's
timeout, and the app's client gives up on its own:

1. Make the app's timeout short in the test, so the test stays fast. Set it in the scenario test
   class's `@SpringBootTest(properties = ...)`, or in the scenario's `properties`, such as
   `{ "partner-a.read-timeout": "200ms" }`. Use whatever property your client reads.
2. Give the stub a delay well past that timeout, such as `1000`. A delay close to the timeout makes
   the test flaky.

If the exception leaves the `@FlowStep` method that made the call, the diagram shows a failed
reply, named after the exception.

A slow error, for a service that fails only after a wait:

```json
"response": { "status": 503, "fixedDelayMilliseconds": 300 }
```

A body that arrives slowly, in pieces. This tests a read timeout that fires partway through the
response. WireMock sends the body in 5 chunks spread over 1 second:

```json
"response": {
  "status": 200,
  "body": "0123456789",
  "chunkedDribbleDelay": { "numberOfChunks": 5, "totalDuration": 1000 }
}
```

**A timeout, then a successful retry.** Combine a delay with a state machine (see
[Different responses to repeated calls](#different-responses-to-repeated-calls)). The first call
times out and the retry gets an answer:

```json
"stubs": [
  { "scenarioName": "quote-retry",
    "requiredScenarioState": "Started",
    "newScenarioState": "retry",
    "request": { "method": "GET", "urlPath": "/quote" },
    "response": { "status": 200, "jsonBody": { "price": 10 }, "fixedDelayMilliseconds": 1000 } },
  { "scenarioName": "quote-retry",
    "requiredScenarioState": "retry",
    "newScenarioState": "Started",
    "request": { "method": "GET", "urlPath": "/quote" },
    "response": { "status": 200, "jsonBody": { "price": 10 } } }
]
```

The state changes as soon as WireMock matches the first call, even though the app gave up waiting.
So the retry always gets the fast stub.

Things to know:

- **Avoid `delayDistribution`.** Random delays make the docs differ between runs.
- **Delays slow the tests.** Keep them short, and only in scenarios about slowness.
- **`orTimeout` on a `CompletableFuture`** stops waiting, but the call keeps running in the
  background. The step can then be missing from the docs, or differ between runs. A timeout on the
  HTTP client itself ends the call, so prefer testing that one. See README section 2.5, "Steps on
  other threads".
- **A fault fails at once,** with no wait. Use `"fault": "CONNECTION_RESET_BY_PEER"` (above) to test a
  dropped connection, and a delay to test a slow one.

## 5. A complete `expect` block

Expectations for an app that checks stock for each line, asks for one quote and returns the order.
The `POST /pricing/quote` request carries the sample body.

```json
"expect": {
  "calls": [
    { "request": { "method": "GET", "urlPathTemplate": "/inventory/stock/{sku}" },
      "count": 2, "why": "Each line needs a stock check" },
    { "request": { "method": "GET", "urlPath": "/inventory/stock/SKU-1",
        "queryParameters": { "warehouse": { "equalTo": "EAST" } } },
      "count": 1 },
    { "request": { "method": "POST", "urlPath": "/pricing/quote",
        "headers": { "Content-Type": { "contains": "application/json" } },
        "bodyPatterns": [
          { "matchesJsonPath": { "expression": "$.orderId", "equalTo": "A1" } },
          { "matchesJsonPath": {
              "expression": "$.customer",
              "equalToJson": {
                "id": "C1",
                "tier": "GOLD",
                "address": { "country": "US" } },
              "ignoreExtraElements": true } },
          { "matchesJsonPath": { "expression": "$.items.length()", "equalTo": "2" } },
          { "matchesJsonPath": {
              "expression": "$.items[?(@.sku == 'SKU-1')]",
              "equalToJson": [ { "sku": "SKU-1", "qty": 2 } ],
              "ignoreExtraElements": true } },
          { "matchesJsonPath": { "expression": "$.discountCode", "absent": true } }
        ] },
      "count": 1, "why": "One quote covers the whole order" },
    { "request": { "method": "POST", "urlPath": "/pricing/quote",
        "bodyPatterns": [ { "matchesJsonPath": "$.items[?(@.qty <= 0)]" } ] },
      "count": 0, "why": "Lines with no quantity are dropped before pricing" },
    { "request": { "method": "POST", "urlPath": "/backorder" },
      "count": 0, "why": "Both items are in stock" }
  ],
  "response": { "bodyPatterns": [
    { "matchesJsonPath": { "expression": "$.status", "equalTo": "PLACED" } },
    { "matchesJsonPath": { "expression": "$.lines.length()", "equalTo": "2" } },
    { "matchesJsonPath": {
        "expression": "$.lines[?(@.sku == 'SKU-1')]",
        "equalToJson": [ { "sku": "SKU-1", "price": 21.0 } ],
        "ignoreExtraElements": true } }
  ] }
}
```

- **`count`.** Leave it out for "at least once". `count: 0` with only a method and URL means "not
  called at all".
- **`count: 0` with body patterns** means "not called with these values". In the example, the quote
  is called, but never with a line whose quantity is 0 or less.
- **Two entries can share an endpoint.** Each entry counts the calls that match its own pattern.

The docs page shows it like this:

```markdown
- **`GET /inventory/stock/{sku}`** is called 2 times — Each line needs a stock check.
- **`GET /inventory/stock/SKU-1`** is called once.
  - Query parameter warehouse is EAST
- **`POST /pricing/quote`** is called once — One quote covers the whole order.
  - Header Content-Type matches `{"contains":"application/json"}`
  - Order id is A1
  - Matches `{"matchesJsonPath":{"expression":"$.customer",...}}`
  - Items has 2 entries
  - Matches `{"matchesJsonPath":{"expression":"$.items[?(@.sku == 'SKU-1')]",...}}`
  - Discount code is not provided
- **`POST /pricing/quote`** is not called with these values — Lines with no quantity are dropped before pricing.
  - `$.items[?(@.qty <= 0)]` is provided
- **`POST /backorder`** is not called — Both items are in stock.
- **The response:**
  - Status is PLACED
  - Lines has 2 entries
  - Matches `{"matchesJsonPath":{"expression":"$.lines[?(@.sku == 'SKU-1')]",...}}`
```

The `Matches` lines show the full pattern on the page; they are shortened here. To make them read as
sentences, use one pattern per field, as in section 3.

## 6. How patterns read on the docs page

The "Expected behavior" section turns common patterns into sentences. Anything else is shown as
code.

| Pattern | Reads as |
| --- | --- |
| `{ "expression": "$.items.length()", "equalTo": "2" }` | Items has 2 entries |
| `{ "expression": "$.items[0].sku", "equalTo": "SKU-1" }` | Sku (Items #1) is SKU-1 |
| `{ "expression": "$.items[*].sku", "equalTo": "SKU-1" }` | `$.items[*].sku` is SKU-1 |
| `"$.items[?(@.sku == 'SKU-1')]"` | `$.items[?(@.sku == 'SKU-1')]` is provided |
| `{ "expression": "$.items[?(@.qty <= 0)]", "absent": true }` | `$.items[?(@.qty <= 0)]` is not provided |

Filters and `[*]` paths read poorly as code. Give them a label in `autodoc-glossary.json`, using the expression
exactly as written in the scenario:

```json
{
  "fields": {
    "$.items[?(@.sku == 'SKU-1')]": "A line for SKU-1",
    "$.items[?(@.qty <= 0)]": "A line with zero quantity",
    "$.items[*].sku": "Any line's SKU"
  }
}
```

These read as "A line for SKU-1 is provided", "A line with zero quantity is not provided" and "Any
line's SKU is SKU-1".
