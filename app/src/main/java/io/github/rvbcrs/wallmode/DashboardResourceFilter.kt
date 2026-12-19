package io.github.rvbcrs.wallmode

import java.net.URI

/**
 * "Built-in dashboard cards only": Home Assistant loads every registered dashboard resource
 * (HACS/Marketplace cards, /local scripts, integration-added modules) on every dashboard.
 * On slow devices those scripts dominate start-up time. This decides which script requests
 * from the dashboard's own origin are such custom resources; everything Home Assistant's own
 * frontend needs, and every request to another origin, is kept.
 */
internal object DashboardResourceFilter {
    private val builtInPrefixes = listOf("/frontend_latest/", "/frontend_es5/", "/static/", "/api/", "/auth/")
    private val builtInRootScripts = setOf("/sw-modern.js", "/sw-legacy.js", "/service_worker.js")

    fun shouldSkip(requestUrl: String, dashboardUrl: String): Boolean {
        val request = parse(requestUrl) ?: return false
        val dashboard = parse(dashboardUrl) ?: return false
        if (!sameOrigin(request, dashboard)) return false
        val path = request.rawPath.orEmpty()
        if (!path.endsWith(".js") && !path.endsWith(".mjs")) return false
        return builtInPrefixes.none(path::startsWith) && path !in builtInRootScripts
    }

    private fun parse(url: String): URI? = runCatching { URI(url) }.getOrNull()?.takeIf { it.host != null }

    private fun sameOrigin(a: URI, b: URI): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        else -> 80
    }
}
