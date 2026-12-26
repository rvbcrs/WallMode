package io.github.rvbcrs.wallmode

import android.os.Handler
import android.os.Looper
import android.util.Log
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Minimal Home Assistant connection for the native screen: one websocket that authenticates with
 * a long-lived access token and subscribes to just the entities on screen (so the device never
 * processes the whole house), commands and event subscriptions over that socket, and REST reads
 * for calendars and camera snapshots. Callbacks arrive on the main thread.
 */
internal class HomeAssistantClient(
    baseUrl: String,
    private val token: String,
    entityIds: Collection<String> = emptyList(),
    private val onStatesChanged: (EntityStateStore, Set<String>) -> Unit = { _, _ -> },
    private val onConnectionChanged: (Status) -> Unit = {},
) {
    enum class Status { CONNECTING, CONNECTED, AUTH_FAILED, DISCONNECTED }

    private val main = Handler(Looper.getMainLooper())
    private val origin: HttpUrl? = baseUrl.trim().toHttpUrlOrNull()?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null)?.build()
    private val store = EntityStateStore()
    private var socket: WebSocket? = null
    private var nextId = 1
    private var subscriptionId = -1
    private var entityIds: Set<String> = entityIds.toSet()
    private var connected = false
    private val pending = HashMap<Int, (JSONObject?) -> Unit>()
    private val eventHandlers = HashMap<Int, (JSONObject) -> Unit>()
    private var stopped = true
    private var retryDelayMs = INITIAL_RETRY_MS
    private val reconnect = Runnable { connect() }

    val isConfigured: Boolean get() = origin != null && token.isNotBlank()

    fun start() {
        if (!stopped) return
        stopped = false
        connect()
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(reconnect)
        socket?.close(1000, null)
        socket = null
        dropCallbacks()
    }

    /**
     * Main thread only, like every method here. Sends [message] as a command; [onResult] gets its `result` object, or null when Home Assistant
     * answers with an error or the socket closes first. Only valid while connected.
     */
    fun request(message: JSONObject, onResult: (JSONObject?) -> Unit) {
        val ws = socket
        if (ws == null || !connected) return onResult(null)
        val id = nextId++
        pending[id] = onResult
        ws.send(message.put("id", id).toString())
    }

    /** Subscribes to [eventType]; [onEvent] gets each event's `data`. Ends with the socket: resubscribe on [Status.CONNECTED]. */
    fun subscribeEvents(eventType: String, onEvent: (JSONObject) -> Unit) {
        val ws = socket
        if (ws == null || !connected) return
        val id = nextId++
        eventHandlers[id] = onEvent
        ws.send(JSONObject().put("id", id).put("type", "subscribe_events").put("event_type", eventType).toString())
    }

    /** Replaces the subscribed entities: now when connected, else at the next connection. */
    fun setEntityIds(ids: Collection<String>) {
        val next = ids.toSet()
        if (next == entityIds) return
        entityIds = next
        val ws = socket
        if (ws == null || !connected) return
        if (subscriptionId > 0) {
            ws.send(JSONObject().put("id", nextId++).put("type", "unsubscribe_events").put("subscription", subscriptionId).toString())
            subscriptionId = -1
        }
        subscribeEntities(ws)
    }

    /** [path] (as Home Assistant returns it, e.g. `/api/hls/…`) on this server, or null when not configured. */
    fun absoluteUrl(path: String): String? = origin?.resolve(path)?.toString()

    fun callService(domain: String, service: String, entityId: String, data: JSONObject = JSONObject()) {
        send(JSONObject()
            .put("type", "call_service")
            .put("domain", domain)
            .put("service", service)
            .put("service_data", data)
            .put("target", JSONObject().put("entity_id", entityId)))
    }

    /** Blocking REST GET of a calendar's events; call off the main thread. Null on any failure. */
    fun fetchCalendar(calendarId: String, startIso: String, endIso: String): String? =
        get(origin?.newBuilder()?.addPathSegments("api/calendars")?.addPathSegment(calendarId)
            ?.addQueryParameter("start", startIso)?.addQueryParameter("end", endIso)?.build())

    /** Blocking REST GET of the calendar list (`[{"entity_id","name"}]`); call off the main thread. */
    fun fetchCalendarList(): String? = get(origin?.newBuilder()?.addPathSegments("api/calendars")?.build())

    /** Blocking REST GET of one entity's state (`{"entity_id","state","attributes",...}`); call off the main thread. */
    fun fetchState(entityId: String): String? =
        get(origin?.newBuilder()?.addPathSegments("api/states")?.addPathSegment(entityId)?.build())

    /** Blocking REST GET of the house's reachable cameras; call off the main thread. Null on any failure. */
    fun fetchCameras(): List<MenuCamera>? =
        get(origin?.newBuilder()?.addPathSegments("api/states")?.build())?.let(CameraMenu::fromStates)

    /**
     * Blocking REST GET of a camera's current snapshot; call off the main thread. Null on any failure.
     * With a size Home Assistant scales a JPEG down to about that, but it may also send the full picture.
     */
    fun fetchCameraImage(entityId: String, width: Int? = null, height: Int? = null): ByteArray? =
        get(origin?.newBuilder()?.addPathSegments("api/camera_proxy")?.addPathSegment(entityId)?.apply {
            if (width != null && height != null) {
                addQueryParameter("width", "$width").addQueryParameter("height", "$height")
            }
        }?.build()) { it.bytes() }

    private fun get(url: HttpUrl?): String? = get(url) { it.string() }

    private fun <T> get(url: HttpUrl?, read: (ResponseBody) -> T): T? {
        url ?: return null
        val request = Request.Builder().url(url).header("Authorization", "Bearer $token").build()
        return try {
            http.newCall(request).execute().use { response -> if (response.isSuccessful) response.body?.let(read) else null }
        } catch (e: IOException) {
            Log.w(TAG, "GET ${url.encodedPath} failed: ${e.message}")
            null
        }
    }

    private fun connect() {
        if (stopped) return
        val origin = origin ?: return onConnectionChanged(Status.DISCONNECTED)
        if (token.isBlank()) return onConnectionChanged(Status.AUTH_FAILED)
        onConnectionChanged(Status.CONNECTING)
        val wsUrl = origin.newBuilder().addPathSegments("api/websocket").build().toString()
            .replaceFirst("http", "ws")
        socket = http.newWebSocket(Request.Builder().url(wsUrl).build(), Listener())
    }

    private fun send(message: JSONObject) {
        val ws = socket ?: return
        main.post {
            message.put("id", nextId++)
            ws.send(message.toString())
        }
    }

    private fun scheduleReconnect() {
        if (stopped) return
        main.removeCallbacks(reconnect)
        main.postDelayed(reconnect, retryDelayMs)
        retryDelayMs = (retryDelayMs * 2).coerceAtMost(MAX_RETRY_MS)
    }

    private inner class Listener : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) {
            val message = runCatching { JSONObject(text) }.getOrNull() ?: return
            main.post { if (webSocket === socket) handle(webSocket, message) }
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // Home Assistant closes on restart; answer now so the reconnect does not wait for a ping timeout.
            webSocket.close(1000, null)
            main.post { if (webSocket === socket) closed() }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Log.w(TAG, "Home Assistant websocket failed: ${t.message}")
            main.post { if (webSocket === socket) closed() }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            main.post { if (webSocket === socket) closed() }
        }
    }

    private fun handle(webSocket: WebSocket, message: JSONObject) {
        when (message.optString("type")) {
            "auth_required" -> webSocket.send(JSONObject().put("type", "auth").put("access_token", token).toString())
            "auth_ok" -> {
                retryDelayMs = INITIAL_RETRY_MS
                connected = true
                subscribeEntities(webSocket)
                onConnectionChanged(Status.CONNECTED)
            }
            "auth_invalid" -> {
                stopped = true
                socket = null
                dropCallbacks()
                webSocket.close(1000, null)
                onConnectionChanged(Status.AUTH_FAILED)
            }
            "event" -> {
                val id = message.optInt("id")
                val event = message.optJSONObject("event") ?: return
                if (id == subscriptionId) {
                    val changed = store.apply(event)
                    if (changed.isNotEmpty()) onStatesChanged(store, changed)
                } else eventHandlers[id]?.invoke(event.optJSONObject("data") ?: JSONObject())
            }
            "result" -> {
                val success = message.optBoolean("success", true)
                // Only the error code and message: a result can carry a tokenized stream URL.
                if (!success) Log.w(TAG, "Home Assistant command failed: ${message.optJSONObject("error")?.optString("code")}")
                pending.remove(message.optInt("id"))?.invoke(if (success) message.optJSONObject("result") ?: JSONObject() else null)
            }
        }
    }

    private fun subscribeEntities(webSocket: WebSocket) {
        val message = entitySubscription(nextId, entityIds) ?: return
        subscriptionId = nextId++
        webSocket.send(message.toString())
    }

    /** Fails every waiting request and forgets event handlers: both die with the socket. */
    private fun dropCallbacks() {
        connected = false
        eventHandlers.clear()
        val waiting = pending.values.toList()
        pending.clear()
        waiting.forEach { it(null) }
    }

    private fun closed() {
        socket = null
        dropCallbacks()
        if (stopped) return
        onConnectionChanged(Status.DISCONNECTED)
        scheduleReconnect()
    }

    private companion object {
        const val TAG = "WallModeHA"
        const val INITIAL_RETRY_MS = 2_000L
        const val MAX_RETRY_MS = 60_000L
        val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .pingInterval(30, TimeUnit.SECONDS)
                .build()
        }
    }
}

/**
 * The `subscribe_entities` command for [ids], or null for none: Home Assistant reads an empty
 * `entity_ids` filter as every entity in the house, far too much for a slow device.
 */
internal fun entitySubscription(id: Int, ids: Set<String>): JSONObject? =
    if (ids.isEmpty()) null
    else JSONObject().put("id", id).put("type", "subscribe_entities").put("entity_ids", JSONArray(ids.toList()))
