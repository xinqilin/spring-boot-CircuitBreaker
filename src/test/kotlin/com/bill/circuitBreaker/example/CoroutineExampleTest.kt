package com.bill.circuitBreaker.example

import com.bill.circuitBreaker.example.coroutine.CoroutineCbService
import com.bill.circuitBreaker.example.coroutine.CoroutineExampleController
import io.github.resilience4j.circuitbreaker.CircuitBreaker
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry
import io.github.resilience4j.retry.RetryRegistry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest

@SpringBootTest
class CoroutineExampleTest {

    @Autowired
    lateinit var controller: CoroutineExampleController

    @Autowired
    lateinit var circuitBreakerRegistry: CircuitBreakerRegistry

    @Autowired
    lateinit var retryRegistry: RetryRegistry

    private lateinit var cb: CircuitBreaker

    @BeforeEach
    fun setUp() {
        cb = circuitBreakerRegistry.circuitBreaker("coroutine")
        cb.reset()
    }

    @Test
    fun `suspend success is recorded by the circuit breaker`() {
        assertThat(runBlocking { controller.success() }).isEqualTo("Hello from coroutine circuit breaker")
        assertThat(cb.metrics.numberOfSuccessfulCalls).isEqualTo(1)
    }

    @Test
    fun `suspend failure is recorded by the circuit breaker`() {
        assertThat(runBlocking { controller.failure() }).startsWith("Coroutine failed: IOException")
        assertThat(cb.metrics.numberOfFailedCalls).isEqualTo(1)
    }

    @Test
    fun `retry wraps the circuit breaker so all 3 attempts are recorded`() {
        assertThat(runBlocking { controller.retry() }).isEqualTo("Coroutine retry exhausted: IOException")
        assertThat(cb.metrics.numberOfFailedCalls).isEqualTo(3)
    }

    @Test
    fun `open endpoint shows the rejection on every call`() {
        repeat(2) {
            assertThat(runBlocking { controller.open() }).startsWith("Circuit is OPEN")
        }
    }

    // Swallowing CancellationException would let a cancelled request carry on as if it had failed normally.
    @Test
    fun `cancellation is propagated, not turned into a response`() {
        val cancelled = CoroutineExampleController(
            object : CoroutineCbService(circuitBreakerRegistry, retryRegistry) {
                override suspend fun failure(): String = throw CancellationException("client disconnected")
                override suspend fun failureWithRetry(): String = throw CancellationException("client disconnected")
            }
        )

        assertThatThrownBy { runBlocking { cancelled.failure() } }.isInstanceOf(CancellationException::class.java)
        assertThatThrownBy { runBlocking { cancelled.retry() } }.isInstanceOf(CancellationException::class.java)
    }
}
