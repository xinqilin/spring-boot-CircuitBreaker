package com.bill.circuitBreaker.example

import com.bill.circuitBreaker.example.webclient.JavaRestClientService
import com.bill.circuitBreaker.example.webclient.KotlinWebClientService
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import reactor.test.StepVerifier
import java.io.IOException
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

// Runs the WebClient / RestClient recipes against a stub downstream on a random port.
// Each parameter is also the Resilience4j instance name.
@SpringBootTest(properties = ["spring.http.clients.read-timeout=1s"])
class HttpClientExamplesTest {

    companion object {
        private val requests = AtomicInteger()

        @Volatile
        private var respond: (HttpExchange) -> Unit = {}

        private val downstream = HttpServer.create(InetSocketAddress("localhost", 0), 0).apply {
            executor = Executors.newVirtualThreadPerTaskExecutor()
            createContext("/") { exchange ->
                requests.incrementAndGet()
                exchange.use { respond(it) }
            }
            start()
        }

        @JvmStatic
        @DynamicPropertySource
        fun downstreamUrl(registry: DynamicPropertyRegistry) {
            registry.add("example.downstream.base-url") { "http://localhost:${downstream.address.port}" }
        }

        @JvmStatic
        @AfterAll
        fun stopDownstream() = downstream.stop(0)
    }

    @Autowired
    lateinit var webClientService: KotlinWebClientService

    @Autowired
    lateinit var restClientService: JavaRestClientService

    @Autowired
    lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @BeforeEach
    fun setUp() {
        listOf("webClient", "restClient").forEach { cb(it).reset() }
        requests.set(0)
    }

    @ParameterizedTest
    @ValueSource(strings = ["webClient", "restClient"])
    fun `successful call returns the downstream body`(client: String) {
        respond = { it.reply(200, "hello") }

        assertThat(callSuccess(client)).isEqualTo("hello")
        assertThat(cb(client).metrics.numberOfSuccessfulCalls).isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["webClient", "restClient"])
    fun `downstream 5xx is recorded as failure and returns fallback`(client: String) {
        respond = { it.reply(500, "boom") }

        assertThat(callFailure(client)).contains("Downstream 5xx")
        assertThat(cb(client).metrics.numberOfFailedCalls).isEqualTo(1)
    }

    // Transport errors are not IOException subclasses: RestClient throws ResourceAccessException and
    // WebClient throws WebClientRequestException, so both must be listed in recordExceptions.
    @ParameterizedTest
    @ValueSource(strings = ["webClient", "restClient"])
    fun `read timeout is recorded as failure and returns fallback`(client: String) {
        respond = {
            Thread.sleep(2000)
            it.reply(200, "too late")
        }

        assertThat(callFailure(client)).containsIgnoringCase("fallback")
        assertThat(cb(client).metrics.numberOfFailedCalls).isEqualTo(1)
    }

    @ParameterizedTest
    @ValueSource(strings = ["webClient", "restClient"])
    fun `OPEN circuit returns fallback without calling the downstream`(client: String) {
        cb(client).transitionToOpenState()

        assertThat(callSuccess(client)).containsAnyOf("CallNotPermittedException", "Circuit open")
        assertThat(requests.get()).isZero()
    }

    @Test
    fun `functional WebClient retries 5xx and records every attempt`() {
        respond = { it.reply(500, "boom") }

        StepVerifier.create(webClientService.callSuccessFunctional())
            .expectError(IOException::class.java)
            .verify()

        assertThat(requests.get()).isEqualTo(3)
        assertThat(cb("webClient").metrics.numberOfFailedCalls).isEqualTo(3)
    }

    private fun callSuccess(client: String): String? =
        if (client == "webClient") webClientService.callSuccess().block() else restClientService.callSuccess().body()

    private fun callFailure(client: String): String? =
        if (client == "webClient") webClientService.callFailure().block() else restClientService.callFailure().body()

    private fun cb(instance: String): CircuitBreaker = circuitBreakerRegistry.circuitBreaker(instance)

    private fun HttpExchange.reply(status: Int, body: String) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.write(bytes)
    }
}
