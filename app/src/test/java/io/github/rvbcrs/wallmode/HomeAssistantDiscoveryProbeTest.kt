package io.github.rvbcrs.wallmode

import fi.iki.elonen.NanoHTTPD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class HomeAssistantDiscoveryProbeTest {
    private val homeAssistantIndex =
        """<!DOCTYPE html><html lang="en"><head><meta charset="utf-8"><title>Home Assistant</title></head><body></body></html>"""

    @Test
    fun homeAssistantIsRecognizedWithoutRequestingItsApi() {
        withServer(rootStatus = 200, rootBody = homeAssistantIndex, apiStatus = 401) { url, requests ->
            assertTrue(HomeAssistantDiscovery.probeHomeAssistant(url, 2_000))
            assertEquals(listOf("GET /"), requests)
        }
    }

    @Test
    fun homeAssistantBehindAnAuthenticatingProxyIsStillRecognized() {
        withServer(rootStatus = 401, rootBody = "Unauthorized", apiStatus = 401) { url, requests ->
            assertTrue(HomeAssistantDiscovery.probeHomeAssistant(url, 2_000))
            assertEquals(listOf("GET /", "GET /api/"), requests)
        }
    }

    @Test
    fun unrelatedServerIsNotHomeAssistant() {
        withServer(rootStatus = 200, rootBody = "<html><head><title>Router</title></head></html>", apiStatus = 404) {
            url, requests ->
            assertFalse(HomeAssistantDiscovery.probeHomeAssistant(url, 2_000))
            assertEquals(listOf("GET /", "GET /api/"), requests)
        }
    }

    private fun withServer(
        rootStatus: Int,
        rootBody: String,
        apiStatus: Int,
        checkResult: (String, List<String>) -> Unit
    ) {
        val requests = Collections.synchronizedList(mutableListOf<String>())
        val server = object : NanoHTTPD("127.0.0.1", 0) {
            override fun serve(session: IHTTPSession): Response {
                requests += "${session.method} ${session.uri}"
                return when (session.uri) {
                    "/" -> newFixedLengthResponse(Response.Status.lookup(rootStatus), "text/html", rootBody)
                    "/api/" -> newFixedLengthResponse(Response.Status.lookup(apiStatus), "application/json", "{}")
                    else -> newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "")
                }
            }
        }
        server.start()
        try {
            checkResult("http://127.0.0.1:${server.listeningPort}", requests)
        } finally {
            server.stop()
        }
    }
}
