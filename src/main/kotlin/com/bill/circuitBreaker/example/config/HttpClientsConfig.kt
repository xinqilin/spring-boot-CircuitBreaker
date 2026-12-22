package com.bill.circuitBreaker.example.config

import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.web.client.RestClient
import org.springframework.web.reactive.function.client.WebClient

@Configuration
class HttpClientsConfig(
    // Defaults to this project's own /basic/* endpoints as demo downstream.
    @param:Value("\${example.downstream.base-url}")
    private val baseUrl: String
) {

    // Use Boot's pre-configured builders, not WebClient.builder() / RestClient.builder():
    // only these apply the spring.http.clients.* timeouts and record HTTP client metrics.
    @Bean
    fun webClient(builder: WebClient.Builder): WebClient = builder
        .baseUrl(baseUrl)
        .build()

    @Bean
    fun restClient(builder: RestClient.Builder): RestClient = builder
        .baseUrl(baseUrl)
        .build()
}
