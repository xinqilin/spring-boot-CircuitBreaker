# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Build & Run

```bash
./gradlew build          # compile + test; this is all CI runs (no lint task configured)
./gradlew bootRun        # start application on :8080 (active profile: local)
./gradlew test           # run all tests
./gradlew test --tests "com.bill.circuitBreaker.example.StateTransitionKotlinTest"  # single test class
./gradlew clean build    # clean rebuild
docker compose up -d     # Prometheus :9090 + Grafana :3000, scraping /actuator/prometheus on :8080
```

## Tech Stack

- **Language:** Kotlin 2.4.21 — keep it at the version Spring Boot manages (`kotlin.version` in its BOM), not the latest (plus Java 21 under `src/main/java` / `src/test/java`)
- **Runtime:** Java 21, Spring Boot 4.2.1
- **Resilience:** Resilience4j 2.4.0 (`resilience4j-spring-boot4`, `-reactor`, `-kotlin`)
- **Web:** both `starter-webmvc` and `starter-webflux` (WebFlux is kept for `WebClient`) are on the classpath, so the app runs as **Spring MVC (servlet)**; Reactor `Mono`/`Flux` are used as return types
- **Metrics:** Micrometer + Prometheus (exposed at `/actuator/prometheus`)
- **Build:** Gradle 9.9.4

## Architecture

This is a demonstration project comparing two approaches to Resilience4j integration:

| Approach | Controller | Service | How |
|---|---|---|---|
| Annotation-based | `BasicController` (`/basic/*`) | `BasicService` | `@CircuitBreaker`, `@Retry`, `@Bulkhead`, `@TimeLimiter`, `@RateLimiter` |
| Functional API | `FunctionalStyleController` (`/functional/*`) | `FunctionalService` | `Decorators.ofSupplier().withCircuitBreaker()…decorate()` + Reactor operators |

Both expose the same **16 endpoints** (one per `Service.kt` method; patterns per endpoint in `docs/reference.md`) with the same observable outcomes, though decorator nesting differs (see Gotchas). `ResilienceEndpointsTest` runs the same scenarios against both prefixes (path prefix = instance name) — extend it when changing either side.

`example/*` packages contain a separate layer of real-world recipe code: `example/webclient` (Kotlin `WebClient` + Java `RestClient`), `example/coroutine` (Kotlin `suspend fun` with `executeSuspendFunction`), each with its own CB instance (`webClient` / `restClient` / `coroutine`); `example/springcore` compares Spring Framework 7 `@Retryable` / `@ConcurrencyLimit` (enabled via `@EnableResilientMethods` in `SpringCoreResilienceConfig` — Boot does not auto-configure it) with Resilience4j `@Bulkhead` (`springCore` instance). The WebClient/RestClient examples call `example.downstream.base-url` (default: this app's own `/basic/*` on :8080); `HttpClientsConfig` must use Boot's injected builders, or the `spring.http.clients.*` timeouts are lost.

Tests are all `@SpringBootTest`. `StateTransition*Test` and `ReactiveFallbackStepVerifierTest` share the `test` CB instance (not `basic`/`functional`); `ResilienceEndpointsTest` uses `basic`/`functional`. The Spring context (and so every registry) is shared between test classes: call `reset()` in `@BeforeEach` when adding tests. `SpringCoreVsResilience4jTest` uses no CB, only the `springCore` bulkhead. `HttpClientExamplesTest` runs in its own context against a stub downstream on a random port.

`README.md` ↔ `README.zh-TW.md` and `docs/*.md` ↔ `docs/*.zh-TW.md` mirror each other; update both languages together. README claims under "What this repo shows" are each backed by a test in `ResilienceEndpointsTest` (the Spring Framework 7 one by `SpringCoreVsResilience4jTest`).

### Resilience Patterns in Use

All 5 patterns are fully active:
- **Circuit Breaker** — CLOSED → OPEN → HALF_OPEN; 50% failure rate. Window: `basic` 100 (customizer, see Gotchas), `functional` 10 with `minimumNumberOfCalls: 10`, `test` 5 at 60%
- **Retry** — up to 3 attempts, 100ms wait; only on `HttpServerErrorException`, `TimeoutException`, `IOException`
- **Bulkhead** — semaphore (limits concurrent calls) and thread-pool variants
- **Time Limiter** — 2s timeout, used with `CompletableFuture` / `Mono` / `Flux`
- **Rate Limiter** — `basic`: 10/s; `functional`: 6/500ms — both `timeoutDuration: 0` (reject at once) with `RequestNotPermitted` fallbacks on sync and Mono endpoints

### Failure Classification

Same outcome, different mechanism — `basic`: `recordExceptions` list in YAML; `functional`: `RecordFailurePredicate` (an allow-list of the same three types). Resilience4j applies `configs.default` even to instances without `baseConfig`, so `functional` also inherits that `recordExceptions` list, OR'd with the predicate: removing a type from the predicate alone changes nothing. Keep the two in sync. Never turn the predicate into a deny-list: it would record Resilience4j's own `RequestNotPermitted` and let rate limiting open the circuit (covered by a test).

- `HttpServerErrorException`, `TimeoutException`, `IOException` — recorded as **failure**
- `HttpClientErrorException` (4xx), `BusinessException` — counted as **success** (still in the sliding window; nothing here uses `ignoreExceptions`, which would skip counting entirely)

### Key Config

- Instance names: `basic` (annotation approach) / `functional` (programmatic approach)
- `ApplicationConfig` registers event consumers logging all circuit breaker state transitions and retry events
- `FunctionalStyleController` resolves all Resilience4j instances from registries **at constructor injection time** (not per-request), then builds decorator chains per endpoint
- `FunctionalService.failureWithFallback()` uses plain `runCatching` as a non-Resilience4j fallback approach

### Non-obvious Gotchas

- **`testCustomizer()` overrides YAML**: `ApplicationConfig.testCustomizer()` sets `slidingWindowSize = 100` for the `basic` circuit breaker via `CircuitBreakerConfigCustomizer`. The YAML shows `slidingWindowSize: 10` but code-level customizer wins — reading YAML alone is misleading.
- **Annotation AOP order is fixed, not source order**: Resilience4j applies aspects as `Retry(CircuitBreaker(RateLimiter(TimeLimiter(Bulkhead(fn)))))` regardless of how annotations are listed; only `resilience4j.*.*AspectOrder` properties change it (none set here). Consequence: Retry wraps CB, so one `/basic/failure` call records 3 CB failures.
- **Self-invocation**: an annotated `BasicService` method calling another annotated method on `this` bypasses the proxy — throw/call directly instead (see `failureWithFallback()`).
- **Use servlet functional APIs**: the app runs as Spring MVC, so `RouterFunction` beans must come from `org.springframework.web.servlet.function`, not `web.reactive.function` (a reactive one is silently ignored).
- **MockMvc wraps controller exceptions** in `ServletException` — assert with `hasRootCauseInstanceOf`, not `isInstanceOf`.
- **Reactor `transform()` order**: In `FunctionalStyleController.execute(Mono/Flux)`, operators wrap from bottom up — the last `.transform()` call is outermost. So `RetryOperator` is outermost, `BulkheadOperator` is closest to the publisher.
- **Sync `Decorators` nesting differs from the annotations**: the last `.withX()` is outermost, so `execute(Supplier)` is `Retry(Bulkhead(CircuitBreaker(fn)))` — the CB never sees `BulkheadFullException`. With annotations and the Reactor `execute()`, Bulkhead is inside the CB, which counts that rejection as a success.
- **`FunctionalService.future*()` are never called**: `FunctionalStyleController` wraps the sync `success()` / `failure()` (and its own `timeout()`) in the thread-pool bulkhead, so editing those three methods has no effect on `/functional/future*`.
- **WebClient 5xx is not recorded by default**: `retrieve()` throws `WebClientResponseException`, which is not in `recordExceptions`; map it with `.onStatus(...)` to `IOException` as `KotlinWebClientService` does. `RestClient` throws `HttpServerErrorException`, so it needs no mapping.
- **Connection failures and read timeouts are not `IOException`s**: `RestClient` throws `ResourceAccessException`, `WebClient` throws `WebClientRequestException`. The `restClient` / `webClient` instances list them in `recordExceptions` (which replaces the `default` list); without them an unreachable downstream counts as success.
- **Checked exceptions from proxied Kotlin methods need `@Throws`**: otherwise the CGLIB proxy wraps them in `UndeclaredThrowableException` (see `SpringCoreResilienceService.alwaysFails()`).
- **Fallback method overloading**: Annotation-based fallbacks in `BasicService` use method overloading (`fallback(ex: HttpServerErrorException)` vs `fallback(ex: Exception)`). Resilience4j picks the most specific matching exception type.
