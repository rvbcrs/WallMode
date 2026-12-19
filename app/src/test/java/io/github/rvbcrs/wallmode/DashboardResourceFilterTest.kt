package io.github.rvbcrs.wallmode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DashboardResourceFilterTest {
    private val dashboard = "http://192.168.0.248:8123/wallmode-frame/home"

    @Test
    fun customCardScriptsOnTheDashboardOriginAreSkipped() {
        listOf(
            "http://192.168.0.248:8123/hacsfiles/button-card/button-card.js?hacstag=1",
            "http://192.168.0.248:8123/local/my-card.js",
            "http://192.168.0.248:8123/neerslag-card.js",
            "http://192.168.0.248:8123/browser_mod.js?automatically-added&3.1.0",
            "http://192.168.0.248:8123/hacsfiles/frigate-hass-card/chunk-1.mjs",
        ).forEach { assertTrue(it, DashboardResourceFilter.shouldSkip(it, dashboard)) }
    }

    @Test
    fun homeAssistantFrontendAndNonScriptRequestsAreKept() {
        listOf(
            "http://192.168.0.248:8123/frontend_latest/app.f3f3475f96e7d7cd.js",
            "http://192.168.0.248:8123/frontend_es5/core.f1176acb68c133c2.js",
            "http://192.168.0.248:8123/static/polyfills/webcomponents-bundle.js",
            "http://192.168.0.248:8123/api/hassio/app/entrypoint.js",
            "http://192.168.0.248:8123/sw-modern.js",
            "http://192.168.0.248:8123/hacsfiles/some-card/icon.png",
            "http://192.168.0.248:8123/wallmode-frame/home",
        ).forEach { assertFalse(it, DashboardResourceFilter.shouldSkip(it, dashboard)) }
    }

    @Test
    fun otherOriginsAndMalformedUrlsAreKept() {
        assertFalse(DashboardResourceFilter.shouldSkip("https://unpkg.com/some-card.js", dashboard))
        assertFalse(DashboardResourceFilter.shouldSkip("http://192.168.0.248:8124/local/card.js", dashboard))
        assertFalse(DashboardResourceFilter.shouldSkip("not a url", dashboard))
        assertFalse(DashboardResourceFilter.shouldSkip("http://192.168.0.248:8123/local/card.js", "::bad"))
    }
}
