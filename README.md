# autodoc

autodoc generates flow documentation for a Spring Boot app from its tests. You annotate the
methods that matter with `@FlowStep` and describe scenarios as JSON files. Each scenario's stubs
stand in for downstream systems in WireMock, and its expectations are written in WireMock's own
matching syntax.

The scenario tests run each request through the app and check its expectations. They then write
these docs:

- **A sequence diagram per scenario**, as Mermaid and as an SVG image.
- **A Markdown page per scenario.** It shows the expected behavior in plain sentences, plus the
  request, the diagram, every downstream call and the response.
- **A static graph and index** of every step.

The app's functional code doesn't change: it only gains annotations. Unless switched on, autodoc
registers nothing at runtime.

**Requirements:** Spring Boot 4.x with Spring MVC, Java 21+, and Gradle (Groovy DSL).

---

# Part 1: This repo

## Layout

```
settings.gradle, build.gradle, gradle.properties     coordinates: com.example:autodoc, version from git tags
src/main/java/com/example/autodoc/                   annotations: @FlowStep, @FlowParticipant
src/main/java/com/example/autodoc/boot/              runtime: auto-configuration, interceptor
src/main/resources/META-INF/spring/...AutoConfiguration.imports
src/testFixtures/java/com/example/autodoc/test/      test support: runner, renderers, rules
src/test/java/com/example/autodoc/                   the library's own tests
templates/gatling/                                   load-test files apps copy (section 2.10)
templates/harness/                                   a Harness CI pipeline to copy for publishing to Nexus
scripts/change-group.sh                              swaps the com.example group and package
docs/                                                design notes
```

Apps get two jars:

| Jar | Source | Lands on the app's |
| --- | --- | --- |
| `autodoc-0.1.0.jar` | `src/main` | main classpath. It does nothing unless enabled. |
| `autodoc-0.1.0-test-fixtures.jar` | `src/testFixtures` | test classpath only, so ArchUnit, WireMock and JUnit never reach production |

## Build, test and publish

```bash
./gradlew build                  # compiles and runs the library's tests
./gradlew publishToMavenLocal    # writes com/example/autodoc/0.1.0/ to ~/.m2/repository
```

Publishing writes five files: the main jar, the test-fixtures jar, the sources jar, the `.pom`, and
the `.module` Gradle metadata. The `.module` file is what lets apps write
`testFixtures('com.example:autodoc:0.1.0')`. Only Gradle reads it.

`publishToMavenLocal` only reaches builds on the same machine. To share autodoc with a team,
publish it to your organization's Maven repository from CI. All five files must be published,
including the `.module` file. `./gradlew publish` does this, to the `nexus` repository in
`build.gradle`. It reads three Gradle properties: `nexusUrl`, `nexusUsername` and `nexusPassword`.
Set them as `ORG_GRADLE_PROJECT_nexusUrl` (and so on) environment variables in CI, or in your own
`~/.gradle/gradle.properties` to publish from your machine. `build` and `publishToMavenLocal`
don't need them.

`templates/harness/autodoc-publish.yaml` is a starting Harness pipeline. It runs `./gradlew build`
on every change and shows the test results in the run's Tests tab. It runs `./gradlew publish` only
for a published GitHub Release, and fails if the commit it checked out still builds as a
`-SNAPSHOT` version, which means the trigger didn't check out the release tag. Both steps keep Gradle's cache in the workspace, so
Publish reuses Build's downloads. To use it, copy it into your CI and fill in:

- the Nexus releases URL in `ORG_GRADLE_PROJECT_nexusUrl`
- the org, project and connector IDs in the pipeline
- the `nexus_username` and `nexus_password` secrets in Harness
- triggers for pull requests and for releases, which are set in the Harness UI. The release
  trigger is a GitHub **Release** event with the **publish** action, and **Pipeline Reference
  Branch** (`pipelineBranchName`) set to `<+"$tag:"+<+trigger.payload.release.tag_name>>`.

The pipeline builds `<+pipeline.branch>`, the branch the pipeline YAML was loaded from, so it must be
stored in Git alongside the code. The release trigger loads it from the release's tag, which makes
the build check out the tag.

**Versions come from git tags** (the axion-release plugin). There is no version in
`gradle.properties`. A commit tagged `v0.2.0` builds as `0.2.0`. Any other commit, or uncommitted
changes, builds as the next snapshot, such as `0.2.1-SNAPSHOT`. `./gradlew currentVersion` prints it.
To release, publish a GitHub Release: on the repo's **Releases** page, draft a new release, create
a new tag such as `v0.2.0` on the commit to release, and publish it. With the pipeline above, that
triggers the publish. Drafts don't trigger it.

Nexus rejects a second upload of the same release version, so each release needs a new tag.

**Versioning.** autodoc uses semantic versioning. Count any of these as a major change:

- an annotation change that breaks app code
- an expectation syntax change
- a change that makes docs render differently, because apps that verify their docs must regenerate

**The Boot BOM** in `build.gradle` names the oldest Spring Boot version autodoc supports. Apps on a
newer Boot keep their own versions.

## Changing the group and package

The default group and package root is `com.example`. To use your own, for example `org.myco`, run
`scripts/change-group.sh` from a terminal in the repo root (bash, on Linux, macOS or Git Bash on
Windows), then rebuild:

```bash
cd autodoc                          # your clone of this repo
scripts/change-group.sh org.myco    # your organization's group
./gradlew clean build publishToMavenLocal
git add -A && git commit -m "Change group to org.myco"
```

The script reads the current group from `gradle.properties`, so it also works for a later change,
say from `org.myco` to `org.myco.platform`. It refuses a malformed group or the current one. It
doesn't commit, so check `git status` before committing.

The script does three things:

- It changes `group` in `gradle.properties`.
- It moves the source folders.
- It rewrites every `package` and `import` line, including the one line in
  `src/main/resources/META-INF/spring/...AutoConfiguration.imports`. If that line is missed,
  autodoc silently never switches on.

Apps then depend on `org.myco:autodoc:<version>` and import `org.myco.autodoc...` in place of
`com.example...`.

## Working on autodoc against a real app

To try an unreleased change, add `includeBuild '../autodoc'` to the app repo's `settings.gradle`.
Remove it before committing. Gradle then builds autodoc from source in place of the published jar,
test fixtures included.

---

# Part 2: Adding autodoc to an app

Placeholders: `<app>` is the app's Gradle module directory (the repo root for a single-project
build). `com.acme.app` is the app's base package.

## 2.1 Repositories

The app's build must be able to read wherever autodoc is published:

- **Locally:** `mavenLocal()`.
- **Otherwise:** your shared repository.

Add it where the repo already declares repositories:

- **In `settings.gradle`:** inside `dependencyResolutionManagement { repositories { ... } }`.
- **In the root `build.gradle`:** inside `subprojects { repositories { ... } }`. A bare top-level
  `repositories {}` block applies to the root project only.

## 2.2 App `build.gradle`

```groovy
dependencies {
    implementation 'com.example:autodoc:0.1.0'
    implementation 'org.springframework.boot:spring-boot-starter-actuator'     // provides ObservationRegistry

    testImplementation testFixtures('com.example:autodoc:0.1.0')
    testImplementation 'org.springframework.boot:spring-boot-starter-test'
    testImplementation 'org.springframework.boot:spring-boot-webmvc-test'     // @AutoConfigureMockMvc
    testRuntimeOnly 'org.junit.platform:junit-platform-launcher'
}

// Every test task, so autodoc.* settings from gradle.properties or -P reach autodoc as system
// properties in whichever task runs the scenario tests
tasks.withType(Test).configureEach {
    useJUnitPlatform()
    ['autodoc.docs.formats', 'autodoc.docs.verify', 'autodoc.scenarios.dir', 'autodoc.scenario'].each { key ->
        def value = providers.gradleProperty(key)
        if (value.present) {
            systemProperty key, value.get()
        }
    }
}

// Only the task that runs the scenario tests
tasks.named('test') {
    // The docs are inputs when they're verified, and outputs when the tests write them.
    if (providers.gradleProperty('autodoc.docs.verify').getOrElse('false') == 'true') {
        inputs.dir('docs').optional()
    } else {
        outputs.dir('docs')
    }
}
```

Notes:

- **Actuator.** With autodoc switched on, the app needs an `ObservationRegistry` bean. Actuator
  provides one, and so does `spring-boot-micrometer-observation` on its own. Startup fails loudly
  without it.
- **`-parameters`.** The Spring Boot Gradle plugin compiles with it, so notes can refer to
  arguments as `#request`. Without the plugin, add
  `tasks.withType(JavaCompile).configureEach { options.compilerArgs.add('-parameters') }`.
- **Running one test class:** `./gradlew :<app>:test --tests '...'`. The root project is `:test`.
- **Another test task.** If the autodoc tests run from a different task, such as `integrationTest`,
  change `tasks.named('test')` to that task, and run it in place of `test` in the commands below,
  for example `./gradlew :<app>:integrationTest`. The `withType(Test)` block already covers every
  test task. Declare the docs folder on one task only: Gradle treats a folder that two tasks write
  as overlapping outputs, and stops caching both.

**Repo root `.gitattributes`:**

```
*.mmd text eol=lf
*.svg text eol=lf
```

## 2.3 Switching it on

| Property | Default | Where |
| --- | --- | --- |
| `autodoc.observations.enabled` | off | On in the scenario tests' `@SpringBootTest(properties = ...)`, and on the command line for a load test. Never set in production. |

When it's off, autodoc registers nothing: no beans, no proxies, no expression parsing. When it's
on, every `@FlowStep` call is recorded as a `autodoc.step` observation, tagged with `autodoc.step`
and `autodoc.participant`.

## 2.4 Participants and step names

`<app>/src/main/java/com/acme/app/flow/Participants.java`. Participants are the systems in the
diagrams, declared as constants:

```java
public final class Participants {

    @FlowParticipant(label = "Orders Service")
    public static final String ORDERS = "ORDERS";

    @FlowParticipant(label = "Inventory")
    public static final String INVENTORY = "INVENTORY";

    private Participants() {
    }
}
```

`<app>/src/main/java/com/acme/app/flow/Steps.java`. Step actions are each step's identity, so keep
them as constants and a rename happens in one place:

```java
public final class Steps {

    public static final String RECEIVE_ORDER = "Receive order";
    public static final String CHECK_INVENTORY = "Check inventory";
    public static final String MAP_INVENTORY_FAILURE_TO_502 = "Map inventory failure to 502";

    private Steps() {
    }
}
```

Both can live anywhere under the base package.

## 2.5 `@FlowStep`

Put it on the controller method, on orchestration methods, on each method that calls a downstream
system, and on `@ExceptionHandler` methods. Method bodies don't change.

```java
@FlowStep(action = Steps.RECEIVE_ORDER, participant = Participants.ORDERS)
@PostMapping("/orders")
public ResponseEntity<OrderResponse> create(@Valid @RequestBody OrderRequest request) { ... }

@FlowStep(action = Steps.CHECK_INVENTORY, participant = Participants.INVENTORY,
          note = "SKU #{#request.sku()}")          // optional SpEL template, shown before the call
public Stock checkInventory(OrderRequest request) {
    return inventoryClient.check(request.sku());
}

@FlowStep(action = Steps.MAP_INVENTORY_FAILURE_TO_502, participant = Participants.ORDERS)
@ExceptionHandler(InventoryException.class)
public ProblemDetail inventoryFailed(InventoryException e) { ... }
```

- **`participant`** is the system the step happens in. For a downstream call, that's the
  downstream system, so the diagram draws an arrow to it.
- **Notes** can read arguments (`#name`), `#hasText(...)` and `#property('key')`. A note that fails
  to evaluate never affects the call, but it fails the scenario that hits it.
- **Decisions aren't annotated.** Which systems are called, and why, is stated by each scenario's
  expectations (section 2.8).
- **Client libraries you don't own.** Annotate the app method that calls the client, and add the
  `downstreamCallsAreSteps` rule (section 2.7).
- **Steps on other threads.** A step finds its parent through Micrometer's current observation,
  which belongs to the thread. A step run inside `CompletableFuture.supplyAsync` or an executor has
  no parent, so its arrow comes from the controller after every other step. To keep it nested, take
  the current observation before handing off, and open it on the other thread:

  ```java
  Observation parent = Objects.requireNonNullElse(observations.getCurrentObservation(), Observation.NOOP);
  CompletableFuture<Quote> quote = CompletableFuture.supplyAsync(() -> {
      try (Observation.Scope scope = parent.openScope()) {
          return pricingClient.quote(request);      // a @FlowStep method on another bean
      }
  });
  ```

  `observations` is the app's `ObservationRegistry`, injected through the constructor. Read
  `parent` on the calling thread: inside the lambda there's nothing to read. With autodoc off it's
  harmless, and it keeps tracing spans nested too. Finish the work, with `join()` or `get()`,
  before the request returns. Otherwise a step still running when the response is sent can be
  missing from the docs, or differ between runs. Each step stays under its caller even if the caller returned first. `AsyncStepsTest` shows
  the diagram with and without it.

**Rules**, enforced by `AutodocRules`:

- Steps are public or package-private, not `private`, `final` or `static`. They must never be
  called from their own class, because Spring's proxy only sees calls from other beans.
- Step actions are unique.
- Every participant is declared.
- Every note parses.
- Methods calling `RestClient`, `RestTemplate` or `WebClient` are steps.

## 2.6 Test settings

Put all the test classes in one package, for example `<app>/src/test/java/com/acme/app/docs/`.

`AppAutodoc.java`:

```java
final class AppAutodoc {

    // Docs go to <app>/docs/; scenarios come from <app>/src/test/resources/scenarios/;
    // the glossary is <app>/src/test/resources/autodoc-glossary.json
    static final AutodocSettings SETTINGS = AutodocSettings.of("com.acme.app", Participants.ORDERS);

    private AppAutodoc() {
    }
}
```

The second argument is the participant that receives incoming requests. To keep scenarios
somewhere other than `src/test/resources/scenarios`, set `autodoc.scenarios.dir` (2.9).

## 2.7 Test classes

**`FlowDocsTest.java`**: the static graph and index.

```java
class FlowDocsTest {

    @Test
    void flowDocsAreCurrent() throws Exception {
        StaticAutodoc.verify(AppAutodoc.SETTINGS);
    }
}
```

**`AutodocRulesTest.java`**:

```java
@AnalyzeClasses(packages = "com.acme.app", importOptions = ImportOption.DoNotIncludeTests.class)
class AutodocRulesTest {

    @ArchTest
    static final ArchTests autodoc = ArchTests.in(AutodocRules.class);

    // Only if downstream calls go through client interfaces from another library
    @ArchTest
    static final ArchRule clientCallsAreSteps = AutodocRules.downstreamCallsAreSteps("com.acme.clients..");
}
```

**`ScenarioDocsTestSupport.java`**: shared wiring for the scenario tests.

```java
@AutoConfigureMockMvc
@Import(FlowRecorderConfiguration.class)
abstract class ScenarioDocsTestSupport {

    // Plain-text HTTP/2 off: WireMock's Jetty resets the JDK client's h2c upgrade attempt.
    @RegisterExtension
    static WireMockExtension downstream = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort().http2PlainDisabled(true))
            .build();

    private static final ScenarioRunner RUNNER = new ScenarioRunner(AppAutodoc.SETTINGS, downstream);

    // Every downstream base URL points at the one WireMock, each under its own path
    @DynamicPropertySource
    static void downstreamUrls(DynamicPropertyRegistry registry) {
        registry.add("inventory.base-url", () -> downstream.baseUrl() + "/inventory");
    }

    @Autowired
    MockMvc mvc;

    @Autowired
    FlowRecorder recorder;

    void run(String scenario) throws Exception {
        RUNNER.run(scenario, mvc, recorder);
    }
}
```

**`FlowScenarioDocsTest.java`**: the scenarios for the default configuration.

```java
@SpringBootTest(properties = "autodoc.observations.enabled=true")
class FlowScenarioDocsTest extends ScenarioDocsTestSupport {

    static Stream<String> scenarios() throws IOException {
        return Scenario.names(AppAutodoc.SETTINGS.scenariosDir(), Map.of());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void scenario(String name) throws Exception {
        run(name);
    }
}
```

**One more class per alternative configuration.** A Spring context has one fixed configuration.
So scenarios that need, say, `pricing.use-new=true` declare it in their `properties`, and run from
a class with that setting:

```java
@SpringBootTest(properties = {"autodoc.observations.enabled=true", "pricing.use-new=true"})
class NewPricingScenarioDocsTest extends ScenarioDocsTestSupport {

    static Stream<String> scenarios() throws IOException {
        return Scenario.names(AppAutodoc.SETTINGS.scenariosDir(), Map.of("pricing.use-new", "true"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("scenarios")
    void scenario(String name) throws Exception {
        run(name);
    }
}
```

**`FlowObservationsOffTest.java`** (optional) proves autodoc is inert by default:

```java
@SpringBootTest
class FlowObservationsOffTest {

    @Autowired
    InventoryService inventoryService;      // any bean with a @FlowStep method

    @Test
    void stepsAreNotProxiedByDefault() {
        assertThat(AopUtils.isAopProxy(inventoryService)).isFalse();
    }
}
```

## 2.8 Scenarios and expectations

Each scenario is one JSON file at `<app>/src/test/resources/scenarios/<name>.json`, or in the
folder set by `autodoc.scenarios.dir` (2.9). The file name is the scenario's name.

```json
{
  "description": "Physical item in stock: inventory is checked",
  "method": "POST",
  "path": "/orders",
  "request": { "sku": "SKU-1001", "type": "PHYSICAL" },
  "expectedStatus": 200,
  "expect": {
    "calls": [
      { "request": { "method": "GET", "urlPath": "/inventory/stock/SKU-1001" }, "count": 1,
        "why": "Physical items need a stock check" },
      { "request": { "method": "POST", "urlPath": "/pricing/quote",
          "bodyPatterns": [ { "matchesJsonPath": { "expression": "$.sku", "equalTo": "SKU-1001" } },
                            { "matchesJsonPath": { "expression": "$.discountCode", "absent": true } } ] } },
      { "request": { "method": "POST", "urlPath": "/backorder" }, "count": 0,
        "why": "The item is in stock" }
    ],
    "response": { "bodyPatterns": [
      { "matchesJsonPath": { "expression": "$.status", "equalTo": "PLACED" } },
      { "matchesJsonPath": { "expression": "$.lines.length()", "equalTo": "1" } } ] }
  },
  "stubs": [
    { "request": { "method": "GET", "urlPath": "/inventory/stock/SKU-1001" },
      "response": { "status": 200, "headers": { "Content-Type": "application/json" },
                    "jsonBody": { "available": 12 } } }
  ]
}
```

| Field | Notes |
| --- | --- |
| `description` | One line, shown on the page and in the diagram |
| `method`, `path`, `request` | The request sent to the app |
| `properties` | Optional, for example `{ "pricing.use-new": "true" }`. Only the test class with exactly these properties runs the scenario. |
| `expectedStatus` | The status the app must return |
| `messages`, `expectedException` | In place of the four request fields, for a flow that starts at a `@KafkaListener`. See `docs/kafka-scenarios.md`. |
| `expect` | Optional expectations, below |
| `stubs` | Standard WireMock mappings. Paths start with the prefixes set in `downstreamUrls`. |

**Expectations** use WireMock's own syntax:

- **`expect.calls`.** Each entry is a WireMock request pattern, the same `request` block a stub
  uses, plus:
  - `count`: the exact number of matching calls. Leave it out for "at least once".
  - `why`: optional text explaining it.
- **`count: 0` applies to the whole pattern.** With body patterns, it means "not called with these
  values". For "not called at all", give only the method and URL.
- **`expect.response.bodyPatterns`** checks the app's response body with WireMock matchers.
  `expectedStatus` covers the status.
- **`expect.messages`** checks the Kafka messages the app publishes: a `topic`, plus optional
  `headers`, `bodyPatterns`, `count` and `why`. See `docs/kafka-scenarios.md`.

All expectations are checked after each run. Every failure is reported together, and a call
pattern that matched nothing shows WireMock's diff against the closest request.

**Readable text.** The page's "Expected behavior" section turns these patterns into sentences:

| Pattern | Reads as |
| --- | --- |
| method and `urlPath` / `url` / `urlPathPattern` | the endpoint's label |
| `count` absent / 0 / 1 / n | is called / is not called / is called once / is called n times |
| `matchesJsonPath: "$.x"` | X is provided |
| `matchesJsonPath: {expression: "$.x", equalTo: v}` | X is v |
| `matchesJsonPath: {expression: "$.x", absent: true}` | X is not provided |
| `matchesJsonPath: {expression: "$.x.length()", equalTo: n}` | X has n entries |
| a header or query parameter with `equalTo` | Header H is v |

Any other pattern is shown as-is in code formatting.

**Glossary** (optional), at `<app>/src/test/resources/autodoc-glossary.json`, holds business labels:

```json
{
  "endpoints": { "GET /inventory/stock/SKU-1001": "Inventory stock check" },
  "fields": { "$.sku": "SKU", "$.lines": "Order lines", "$.lines[*].price": "Line price" }
}
```

- **Endpoint keys** are `"<METHOD> <url>"`.
- **Field keys** are the JsonPath expressions as written in the patterns. A `[*]` key labels every
  index.
- **Fallbacks.** An unlabeled field becomes its tidied name, so `$.documentNumber` reads
  "Document number" and `$.lines[0].price` reads "Price (Lines #1)". An unlabeled endpoint is shown
  as code.

**Stub rules:**

- **Unique keys.** Match each stub on a value unique to its scenario. Gatling loads every scenario's
  stubs at once.
- **Content type.** Stub responses need `Content-Type: application/json`.
- **No random delays.** The docs must come out the same on every run.

`docs/stub-response-bodies.md` describes ways to get realistic response bodies: from a generated
client's model classes, by recording a test environment, or from an OpenAPI spec.

`docs/wiremock-patterns.md` has examples of WireMock's URL, body and response syntax, including
fields inside arrays.

## 2.9 Generated docs

By default, the tests read scenarios from `src/test/resources/scenarios` and write every format on
every run. These properties change that. Set them in the repo's `gradle.properties` (next to
`settings.gradle`) or with `-P` on the Gradle command line, which wins for that run:

```properties
# <repo>/gradle.properties
autodoc.scenarios.dir=src/test/resources/flow-docs/cases
```

| Property | Default | Effect |
| --- | --- | --- |
| `autodoc.scenarios.dir` | `src/test/resources/scenarios` | The scenarios folder, relative to `<app>` (the module folder, not the repo root). The tests and Gatling both read it. A folder that doesn't exist fails the tests with its full path. |
| `autodoc.docs.formats` | `markdown,markdown-image,mermaid` | Which formats to write |
| `autodoc.docs.verify` | `false` | `true`: write nothing, and fail if any committed doc differs from what would be written. It also fails if a scenario has no page, meaning no test class runs its properties. Use it in CI. |
| `autodoc.scenario` | all | Run only these scenarios, comma-separated, such as `-Pautodoc.scenario=in-stock,backorder`. A name with no scenario file fails the tests. |

Output under `<app>/docs/`:

| Format | Static | Per scenario |
| --- | --- | --- |
| `mermaid` | `flow.mmd` | `flows/<name>.mmd` |
| `markdown` | `README.md`, with the Mermaid graph | `flows/<name>.md`, with the Mermaid diagram |
| `markdown-image` | `markdown-image/README.md` + `flow.svg` | `markdown-image/flows/<name>.md` + `<name>.svg` |

`markdown-image/` is self-contained, for tools that can't render Mermaid, such as Confluence without
a plugin. Its pages show the diagrams as SVG images next to them, and link to each other by relative
paths. The SVGs use monospace text, so they're byte-identical on every machine.

Typical flow:

```bash
./gradlew build                                   # writes the docs
git add <app>/docs && git commit
./gradlew build -Pautodoc.docs.verify=true        # in CI: fails if anyone forgot to commit docs
```

To have the pipeline commit the docs instead of devs, see `docs/keeping-docs-current.md`.

To run one scenario, name it and the test class that runs its properties:

```bash
./gradlew :<app>:test --tests '*FlowScenarioDocsTest' -Pautodoc.scenario=in-stock
```

Gradle's `--tests` can't pick a single scenario, because scenarios are cases of one parameterized
test. Leaving out `--tests` fails every other scenario class: with no scenario left to run, JUnit
reports "You must configure at least one set of arguments".

## 2.10 Optional: Gatling load test

Copy these files:

- `templates/gatling/FlowScenariosSimulation.java` to `<app>/src/gatling/java/<package>/`, then fix
  its `package` line.
- `templates/gatling/logback.xml` to `<app>/src/gatling/resources/`.

Then:

1. Add `id 'io.gatling.gradle' version '3.16.0'` to the app's plugins, and pass
   `autodoc.scenarios.dir` on to Gatling in `<app>/build.gradle`:

   ```groovy
   tasks.named('gatlingRun') {
       def scenariosDir = providers.gradleProperty('autodoc.scenarios.dir')
       if (scenariosDir.present) {
           systemProperties = (systemProperties ?: [:]) + ['autodoc.scenarios.dir': scenariosDir.get()]
       }
   }
   ```

2. Create `<app>/src/main/resources/application-wiremock.yml`, pointing every downstream base URL
   at WireMock with the same path prefixes as `downstreamUrls`.
3. Run WireMock with `--disable-http2-plain`.
4. Start the app with
   `java -jar <app>.jar --spring.profiles.active=wiremock --autodoc.observations.enabled=true`.
5. Run `./gradlew :<app>:gatlingRun`. These environment variables are optional:
   - `APP_URL`, `WIREMOCK_URL`
   - `PARTNER_DELAY_MS`
   - `PEAK_USERS_PER_SEC`, `RAMP_SECONDS`
   - `GATLING_PROPERTIES`: a property set such as `pricing.use-new=true`. Start the app with the same
     settings.
6. Read per-step timings from `/actuator/metrics/autodoc.step`. Expose `metrics` with
   `management.endpoints.web.exposure.include=health,metrics`.

The simulation ignores `expect`, and skips Kafka scenarios.

## 2.11 Checklist: files the app gains

```
.gitattributes                                    *.mmd and *.svg eol=lf
<app>/build.gradle                                dependencies and test task (2.2)
<app>/src/main/java/com/acme/app/flow/Participants.java, Steps.java
<app>/src/main/java/...                           @FlowStep on existing methods
<app>/src/test/java/com/acme/app/docs/            AppAutodoc, FlowDocsTest, AutodocRulesTest,
                                                  ScenarioDocsTestSupport, FlowScenarioDocsTest,
                                                  one subclass per property set, FlowObservationsOffTest
<app>/src/test/resources/scenarios/*.json        or the folder in autodoc.scenarios.dir
<app>/src/test/resources/autodoc-glossary.json    optional
<app>/docs/                                       generated, committed
```

## Upgrading autodoc in an app

1. Bump the version.
2. Run `./gradlew build` and review the doc diff.
3. Commit the bump and the docs together.

## Limits

- **Spring MVC only.** WebFlux would need context propagation to keep steps nested across threads.
- **Other threads.** A step on another thread needs its caller's observation opened there (section
  2.5), which is a small change to app code.
- **Proxies.** Calls within one class, and `private`, `final` or `static` methods, aren't recorded.
  `docs/load-time-weaving.md` proposes a fix.
- **Parallel calls.** Steps that overlap in time are drawn inside a `par` block.
- **Kafka without a broker.** Kafka scenarios call the listener directly, so the container's error
  handler, retries and dead-letter topics don't run (`docs/kafka-scenarios.md`).
- **400 bodies.** MockMvc doesn't render the servlet container's error page, so a request rejected
  before the controller shows an empty body.
