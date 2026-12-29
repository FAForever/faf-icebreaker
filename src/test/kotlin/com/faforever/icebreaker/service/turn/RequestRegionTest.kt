package com.faforever.icebreaker.service.turn

import com.faforever.icebreaker.config.FafProperties
import io.vertx.core.http.HttpServerRequest
import io.vertx.core.net.HostAndPort
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import java.util.Optional

class RequestRegionTest {
    private val fafProperties = mock(FafProperties::class.java)
    private val request = mock(HttpServerRequest::class.java)
    private val requestRegion = RequestRegion(fafProperties, request)

    init {
        `when`(fafProperties.domain()).thenReturn("faforever.com")
        `when`(fafProperties.regions()).thenReturn(Optional.of(listOf("eu", "ru")))
    }

    @ParameterizedTest
    @CsvSource(
        "api.ru.faforever.com, true",
        "API.RU.faforever.com, true",
        "api.faforever.com, false",
        "api.eu.faforever.com, false",
        "apiru.faforever.com, false",
        "api.ru.example.org, false",
        "api.ru.faforever.com.example.org, false",
        "localhost, false",
    )
    fun `the current region follows the host of the request`(host: String, expected: Boolean) {
        `when`(request.authority()).thenReturn(HostAndPort.create(host, 443))

        assertThat(requestRegion.isCurrent("ru")).isEqualTo(expected)
    }

    @Test
    fun `only configured regions are regional, in any case`() {
        assertThat(requestRegion.isRegional("ru")).isTrue()
        assertThat(requestRegion.isRegional("RU")).isTrue()
        assertThat(requestRegion.isRegional("Europe")).isFalse()
    }

    @Test
    fun `there is no region without a host or without configured regions`() {
        assertThat(requestRegion.isCurrent("ru")).isFalse()

        `when`(request.authority()).thenReturn(HostAndPort.create("api.ru.faforever.com", 443))
        `when`(fafProperties.regions()).thenReturn(Optional.empty())
        assertThat(requestRegion.isRegional("ru")).isFalse()
        assertThat(requestRegion.isCurrent("ru")).isFalse()
    }
}
