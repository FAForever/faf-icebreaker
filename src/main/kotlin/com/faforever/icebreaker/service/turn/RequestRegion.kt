package com.faforever.icebreaker.service.turn

import com.faforever.icebreaker.config.FafProperties
import io.vertx.core.http.HttpServerRequest
import jakarta.enterprise.context.RequestScoped
import jakarta.ws.rs.core.Context

/**
 * The region the current request came in on: `ru` for `api.ru.faforever.com` if `ru` is a configured region,
 * otherwise none.
 */
@RequestScoped
class RequestRegion(
    private val fafProperties: FafProperties,
    @Context private val httpRequest: HttpServerRequest,
) {
    /** Whether [region] is one of the configured regions, which have a domain of their own. */
    fun isRegional(region: String): Boolean =
        fafProperties.regions().orElse(emptyList()).any { it.equals(region, ignoreCase = true) }

    /** Whether the request came in on the domain of [region]. */
    fun isCurrent(region: String): Boolean {
        val host = httpRequest.authority()?.host().orEmpty()
        return isRegional(region) && host.endsWith(".$region.${fafProperties.domain()}", ignoreCase = true)
    }
}
