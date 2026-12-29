package com.faforever.icebreaker.web

import com.faforever.icebreaker.persistence.TurnServerEntity
import com.faforever.icebreaker.persistence.TurnServerRepository
import io.quarkus.test.junit.QuarkusTest
import io.quarkus.test.junit.QuarkusTestProfile
import io.quarkus.test.junit.TestProfile
import io.restassured.RestAssured.given
import io.restassured.response.ValidatableResponse
import jakarta.inject.Inject
import jakarta.transaction.Transactional
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.containsInAnyOrder
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

@QuarkusTest
@TestProfile(RegionalTurnServersTest.RegionProfile::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegionalTurnServersTest {
    class RegionProfile : QuarkusTestProfile {
        override fun getConfigOverrides() = mapOf("faf.regions" to "ru")
    }

    @Inject
    lateinit var turnServerRepository: TurnServerRepository

    val testJwt = "eyJ0eXAiOiJKV1QiLCJhbGciOiJSUzI1NiJ9.eyJzdWIiOiIxIiwiZXh0Ijp7InJvbGVzIjpbIlVTRVIiXSwiZ2FtZUlkIjoxMDB9LCJzY3AiOlsibG9iYnkiXSwiaXNzIjoiaHR0cHM6Ly9pY2UuZmFmb3JldmVyLmNvbSIsImF1ZCI6Imh0dHBzOi8vaWNlLmZhZm9yZXZlci5jb20iLCJleHAiOjIwMDAwMDAwMDAsImlhdCI6MTc0MTAwMDAwMCwianRpIjoiMDE5YjBmMDYtOGJlYi00NzEyLWFiNWUtNGUyNmVjMTM0YjFlIn0.CHEtH0I-BacvjIc_a8ZSKcXMmRZqObGIqScs8BNbZrcje9GVvnTeJEkOxh3Lpo0C1Cm8_x_YQ-zilMTmVu87ZH31_FRYvJuaU9gjo3izmHcncWmSOpjg2n8BtkPXcnggdxM5DW7bPUytkgPGhvFUbeTNRw0Lv1Atb9L2NcW33jhQ-jz-3Ev0fVfgAzJMxrhDCpoCw4QMk6doEIbmJ0Egl1-9AHyr3jd1PXMQAI2K3dX2v0hUmOJ2MxClukUFXkXRp76ZJ9L594YU1gLlIprcuPtRQCIvgJ_gD2Cd6iPQHAUFFvNFmpyLVDU3fgrznWIRkcu2CWSlybhFHCvx5Eldhg"

    @BeforeAll
    @Transactional
    fun insertTestData() {
        turnServerRepository.deleteAll()
        turnServerRepository.persist(turnServer(region = "Europe", host = "turn.eu.example.com"))
        turnServerRepository.persist(turnServer(region = "ru", host = "turn.ru.example.com"))
    }

    @AfterAll
    @Transactional
    fun removeTestData() {
        turnServerRepository.deleteAll()
    }

    @ParameterizedTest
    @ValueSource(strings = ["api.ru.faforever.com", "API.RU.faforever.com:443"])
    fun `players on a regional domain also get the servers of their region`(host: String) {
        getAs(host, "/session/game/100")
            .body("servers.id", containsInAnyOrder("turn.eu.example.com", "turn.ru.example.com"))
            .body(
                "servers.find { it.id == 'turn.ru.example.com' }.urls",
                contains(
                    "stun://turn.ru.example.com:3478",
                    "turn://turn.ru.example.com:3478?transport=udp",
                    "turn://turn.ru.example.com:3478?transport=tcp",
                ),
            )
        getAs(host, "/server")
            .body("servers.id", containsInAnyOrder("turn.eu.example.com", "turn.ru.example.com"))
    }

    @ParameterizedTest
    @ValueSource(strings = ["api.faforever.com", "api.eu.faforever.com", "api.ru.example.org"])
    fun `everybody else does not get the servers of a region`(host: String) {
        getAs(host, "/session/game/100").body("servers.id", contains("turn.eu.example.com"))
        getAs(host, "/server").body("servers.id", contains("turn.eu.example.com"))
    }

    private fun getAs(host: String, path: String): ValidatableResponse = given()
        .header("Authorization", "Bearer $testJwt")
        .header("Host", host)
        .`when`().get(path)
        .then()
        .statusCode(200)

    private fun turnServer(region: String, host: String) = TurnServerEntity(
        id = 0L, // Will be auto-generated
        region = region,
        host = host,
        stunPort = 3478,
        turnUdpPort = 3478,
        turnTcpPort = 3478,
        turnsTcpPort = null,
        presharedKey = "test-preshared-key",
        contactEmail = "test@example.com",
        active = true,
        hetznerFirewall = false,
    )
}
