# Getting stub response bodies

A scenario's stubs stand in for downstream systems, so each needs a realistic response body. For
large or deeply nested responses, writing that JSON by hand is slow and error-prone. Three ways to
get it, best first.

Whichever you use, put the body in the stub's `jsonBody`, as plain JSON. There's no need to turn it
into a string in `body`:

```json
"response": {
  "status": 200,
  "headers": { "Content-Type": "application/json" },
  "jsonBody": { "available": 12, "warehouse": "EAST" }
}
```

## 1. Write it from the generated client's model classes

Clients generated with OpenAPI Generator include a model class for each response, usually with
fluent setters. In a throwaway test, build the response the scenario needs and print it as JSON:

```java
@Test
void printStockJson() throws Exception {
    var stock = new StockResponse().available(12).warehouse("EAST");
    System.out.println(mapper.writerWithDefaultPrettyPrinter().writeValueAsString(stock));
}
```

Paste the output into the stub's `jsonBody`. The compiler checks field names and types, which helps
most with nested responses.

Use the same `ObjectMapper` configuration as the generated client, usually set up in its `ApiClient`
or `JSON` class. It decides how dates, enums and field names are written. With a plain mapper, the
JSON can still parse in the stub but differ from what the real service sends.

## 2. Record real responses from a test environment

If a non-production instance of the downstream service is reachable, run WireMock standalone as a
recording proxy in front of it:

```bash
java -jar wiremock-standalone.jar --port 8089 \
  --proxy-all="https://partner.test.internal" --record-mappings
```

Point the app's base URL for that service at `http://localhost:8089` and exercise the flow. WireMock
saves each request and response as a stub mapping under `mappings/`. Copy the ones the scenario
needs into its `stubs`, then adjust them to the [stub rules](../README.md#28-scenarios-and-expectations):
match on a value unique to the scenario, and keep `Content-Type: application/json`.

This gives the real response shapes, headers and edge cases without writing them.

**Security:** recorded responses contain whatever the test environment returned, which can include
personal data, tokens and internal hostnames. Review and scrub every recorded stub before committing
it. Scenario files, and the docs generated from them, are committed to the repo.

## 3. Generate stubs from the OpenAPI spec

This works best when the spec includes response examples. Without examples, the generated bodies are
placeholder values. These tools are separate from OpenAPI Generator itself, and third-party, so they
may need approval:

| Tool | What it does |
| --- | --- |
| [WireMock Cloud](https://docs.wiremock.io/openapi) | Imports an OpenAPI spec and generates stubs from its examples |
| [Quarkiverse Moqu](https://docs.quarkiverse.io/quarkus-openapi-generator/dev/moqu.html) | Converts an OpenAPI spec into WireMock mappings |
| [Swagwire](https://github.com/Masabi/swagwire) | An OpenAPI Generator plugin that generates Java WireMock stub code, not JSON |
