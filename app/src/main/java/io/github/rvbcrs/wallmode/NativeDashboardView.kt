package io.github.rvbcrs.wallmode

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextPaint
import android.text.TextUtils
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

internal data class NativeDashboardConfig(
    val baseUrl: String,
    val token: String,
    /** Home Assistant dashboard `url_path`; `lovelace` = the default dashboard, empty = none chosen. */
    val dashboardPath: String,
    /** The last `lovelace/config` result drawn for [dashboardPath], shown until Home Assistant answers. */
    val cachedConfig: String? = null,
    /** RTSP address the first camera card plays directly (no HLS delay); empty = Home Assistant's stream. */
    val cameraStream: String = "",
    /** Agenda covers the calendar card's HA view; false = today and tomorrow. */
    val agendaFollowsCard: Boolean = true,
) {
    // The token and the camera address carry credentials: keep them out of logs and crash reports.
    override fun toString() = "NativeDashboardConfig(dashboard=$dashboardPath, cached=${cachedConfig != null})"
}

/**
 * Native screen that draws the first view of a Home Assistant dashboard (see [LovelaceLayout]) as
 * translucent "glass" cards over a blurred copy of the last slideshow photo: fast on slow devices, and
 * edited with Home Assistant's own dashboard editor. Saving the dashboard rebuilds the screen
 * (`lovelace_updated`). Only tile entities are subscribed to; calendars are read over REST every
 * [CALENDAR_REFRESH_MS]. Camera cards run only while [setCameraActive] allows it.
 */
class NativeDashboardView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    /** Tap on a camera card: its entity and the HLS stream it plays (null while it shows snapshots). */
    var onCameraTap: ((entityId: String, stream: String?) -> Unit)? = null

    /** A dashboard config from Home Assistant was drawn: keep it for the next start. */
    var onConfigLoaded: ((path: String, json: String) -> Unit)? = null

    private var config: NativeDashboardConfig? = null
    private var client: HomeAssistantClient? = null
    private var scope: CoroutineScope? = null
    private var store: EntityStateStore? = null
    private var drawnConfig: String? = null
    private var connected = false
    private val tiles = HashMap<String, MutableList<LightTileView>>()
    private val clocks = ArrayList<ClockFace>()
    private class AgendaCard(val entities: List<String>, val view: String, val list: LinearLayout)

    private val calendars = ArrayList<AgendaCard>()
    private var calendarJob: Job? = null
    private val cameras = ArrayList<CameraCard>()
    private var cameraActive = false
    private val backdrop = ImageView(context).apply { scaleType = ImageView.ScaleType.FIT_XY; visibility = GONE }
    private var content: View? = null
    private val status = text(14f, MUTED).apply { visibility = GONE }
    private val clockTick = object : Runnable {
        override fun run() {
            showTime()
            val now = System.currentTimeMillis()
            postDelayed(this, MINUTE_MS - now % MINUTE_MS + 50)
        }
    }

    private class ClockFace(val digits: List<TextView>, val greeting: TextView)

    private class CameraCard(val entity: String, val view: CameraTakeoverView, val live: Boolean) {
        var running = false
        var stream: String? = null
        /** The current stream showed frames: an error then means it ended, not that it never works. */
        var played = false
    }

    init {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(NAVY_TOP, NAVY_BOTTOM))
        addView(backdrop, LayoutParams(MATCH, MATCH))
        addView(View(context).apply { setBackgroundColor(SCRIM) }, LayoutParams(MATCH, MATCH))
        addView(status, LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(24), 0, dp(24), dp(6)) })
        isClickable = true
    }

    internal fun start(newConfig: NativeDashboardConfig) {
        // The cache changes after every fetch; only a different server, token or dashboard restarts.
        if (newConfig.copy(cachedConfig = null) == config?.copy(cachedConfig = null) && client != null) return
        stop()
        config = newConfig
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val client = HomeAssistantClient(
            baseUrl = newConfig.baseUrl,
            token = newConfig.token,
            onStatesChanged = { states, changed ->
                store = states
                changed.forEach { id -> tiles[id]?.forEach { it.bind(states[id]) } }
                // Entities Home Assistant did not report by now do not exist: show them unavailable.
                tiles.forEach { (id, views) -> if (states[id] == null) views.forEach { it.bind(EntityState.missing(id)) } }
            },
            onConnectionChanged = ::onConnection,
        ).also { client = it }
        val cached = newConfig.cachedConfig
        when {
            newConfig.dashboardPath.isEmpty() -> return showMessage(context.getString(R.string.native_dashboard_not_set))
            cached != null -> draw(cached, fromServer = false)
            else -> showMessage(context.getString(R.string.native_loading))
        }
        if (!client.isConfigured) return onConnection(HomeAssistantClient.Status.AUTH_FAILED)
        client.start()
    }

    internal fun stop() {
        clearCards()
        scope?.cancel()
        scope = null
        // Clear the field first: stopping fails pending requests, whose callbacks must see a stale client.
        val old = client
        client = null
        old?.stop()
        config = null
        store = null
        drawnConfig = null
        connected = false
    }

    /** Shows [bitmap] (small and blurred, see [FrameoLook.backdrop]) behind the cards. */
    internal fun setBackdrop(bitmap: Bitmap) {
        backdrop.setImageBitmap(bitmap)
        backdrop.visibility = VISIBLE
    }

    /** Lets camera cards run; the activity turns this off while the screen is used for anything else. */
    internal fun setCameraActive(active: Boolean) {
        cameraActive = active
        updateCameras()
    }

    private fun onConnection(state: HomeAssistantClient.Status) {
        connected = state == HomeAssistantClient.Status.CONNECTED
        showStatus(state)
        updateCameras()
        val client = client ?: return
        val path = config?.dashboardPath.orEmpty()
        if (!connected || path.isEmpty()) return
        // Calendars that failed while Home Assistant was away refresh now, not at the next round.
        calendarJob?.cancel()
        startCalendars()
        fetchConfig(client, path)
        client.subscribeEvents("lovelace_updated") { data ->
            if ((data.opt("url_path") as? String ?: DEFAULT_DASHBOARD) == path) fetchConfig(client, path)
        }
    }

    private fun fetchConfig(client: HomeAssistantClient, path: String) {
        val message = JSONObject().put("type", "lovelace/config")
        if (path != DEFAULT_DASHBOARD) message.put("url_path", path)
        client.request(message) { result ->
            if (client !== this.client) return@request
            when {
                result != null -> draw(result.toString(), fromServer = true)
                // Keep a drawn layout when Home Assistant does not answer: it is the last good one.
                drawnConfig == null -> showMessage(context.getString(R.string.native_dashboard_not_found, path))
            }
        }
    }

    /** Draws [json] unless it is what is already on screen, so repeated saves do not flicker. */
    private fun draw(json: String, fromServer: Boolean) {
        if (json == drawnConfig) return
        val path = config?.dashboardPath ?: return
        val layout = runCatching { LovelaceLayout.parse(JSONObject(json)) }.getOrNull()
        drawnConfig = json
        if (fromServer) onConfigLoaded?.invoke(path, json)
        if (layout == null) return showMessage(context.getString(R.string.native_dashboard_unsupported, path))
        buildLayout(layout)
        client?.setEntityIds(layout.tileEntityIds)
    }

    private fun clearCards() {
        tiles.clear()
        clocks.clear()
        calendars.clear()
        calendarJob?.cancel()
        calendarJob = null
        cameras.forEach { it.running = false; it.view.stop() }
        cameras.clear()
    }

    private fun setContent(view: View) {
        content?.let(::removeView)
        content = view
        addView(view, indexOfChild(status), LayoutParams(MATCH, MATCH))
    }

    private fun showMessage(message: String) {
        clearCards()
        setContent(FrameLayout(context).apply {
            addView(card().apply {
                addView(text(18f, Color.WHITE).apply { text = message; gravity = Gravity.CENTER })
            }, LayoutParams(WRAP, WRAP, Gravity.CENTER).apply { setMargins(dp(40), 0, dp(40), 0) })
        })
    }

    private fun buildLayout(layout: DashLayout) {
        clearCards()
        val pad = dp(20)
        val sectionGap = dp(SECTION_GAP_DP)
        val unit = (resources.displayMetrics.widthPixels - 2 * pad - sectionGap * (layout.maxColumns - 1)).toFloat() /
            layout.maxColumns
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        var row: LinearLayout? = null
        var used = 0
        layout.sections.forEach { section ->
            if (row == null || used + section.columnSpan > layout.maxColumns) {
                // A short row keeps its sections at their share of the width, as Home Assistant does.
                row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; weightSum = layout.maxColumns.toFloat() }
                root.addView(row, LinearLayout.LayoutParams(MATCH, WRAP, 1f).apply { if (root.childCount > 0) topMargin = sectionGap })
                used = 0
            }
            val width = (unit * section.columnSpan + sectionGap * (section.columnSpan - 1)).toInt()
            row!!.addView(sectionView(section.cards, width), LinearLayout.LayoutParams(0, MATCH, section.columnSpan.toFloat()).apply {
                if (used > 0) leftMargin = sectionGap
            })
            used += section.columnSpan
        }
        setContent(ScrollView(context).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            addView(root)
        })
        showTime()
        startCalendars()
        updateCameras()
    }

    /** Cards flowing in a 12-column grid; rows holding an agenda or camera share the spare height. */
    private fun sectionView(cards: List<DashCard>, width: Int): LinearLayout {
        val section = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        var row: LinearLayout? = null
        var used = 0
        cards.forEach { card ->
            if (row == null || used + card.columns > GRID) {
                row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; weightSum = GRID.toFloat() }
                section.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { if (section.childCount > 0) topMargin = dp(CARD_GAP_DP) })
                used = 0
            }
            val cardWidth = width * card.columns / GRID
            row!!.addView(cardView(card, cardWidth), LinearLayout.LayoutParams(0, heightFor(card), card.columns.toFloat()).apply {
                if (used > 0) leftMargin = dp(CARD_GAP_DP)
            })
            if (fills(card)) (row!!.layoutParams as LinearLayout.LayoutParams).weight = 1f
            used += card.columns
        }
        return section
    }

    // A camera keeps its 16:9 picture, as in HA; only the agenda stretches.
    private fun fills(card: DashCard) = card.rows == null && card is DashCard.Calendar

    private fun heightFor(card: DashCard): Int {
        val rows = card.rows
        return when {
            rows != null -> dp(rows * ROW_DP + (rows - 1) * CARD_GAP_DP)
            fills(card) -> MATCH
            else -> WRAP
        }
    }

    private fun cardView(card: DashCard, width: Int): View = when (card) {
        is DashCard.Clock -> clockCard(width)
        is DashCard.Calendar -> calendarCard(card)
        is DashCard.Tile -> tileView(card)
        is DashCard.Heading -> text(18f, Color.WHITE, bold = true).apply {
            text = card.text
            setPadding(dp(4), dp(6), dp(4), 0)
        }
        is DashCard.Camera -> cameraCard(card, width)
        is DashCard.Container -> LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val childWidth = width / card.perRow
            card.cards.chunked(card.perRow).forEachIndexed { index, group ->
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; weightSum = card.perRow.toFloat() }
                group.forEachIndexed { i, child ->
                    row.addView(cardView(child, childWidth), LinearLayout.LayoutParams(0, heightFor(child), 1f).apply {
                        if (i > 0) leftMargin = dp(CARD_GAP_DP)
                    })
                }
                addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { if (index > 0) topMargin = dp(CARD_GAP_DP) })
            }
        }
        is DashCard.Unsupported -> card().apply {
            addView(text(14f, MUTED).apply {
                text = context.getString(R.string.native_card_unsupported, card.type.ifEmpty { "?" })
            })
        }
    }

    private fun clockCard(width: Int): View {
        // Four digit tiles and a colon fit the card: full size on wide cards, smaller in narrow sections.
        val tileWidth = min(dp(92), (width - dp(40) - dp(52)) / 4).coerceAtLeast(dp(36))
        val tileHeight = tileWidth * 120 / 92
        val digits = List(4) { digitTile(tileHeight * 0.7f) }
        val greeting = text(20f, Color.WHITE, bold = true)
        clocks += ClockFace(digits.map { it.getChildAt(0) as TextView }, greeting)
        return card().apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                digits.forEachIndexed { index, tile ->
                    if (index == 2) addView(TextView(context).apply {
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, tileHeight * 0.5f)
                        setTextColor(Color.WHITE)
                        typeface = Typeface.DEFAULT_BOLD
                        text = ":"
                    }, LinearLayout.LayoutParams(WRAP, WRAP).apply { leftMargin = dp(6); rightMargin = dp(6) })
                    addView(tile, LinearLayout.LayoutParams(tileWidth, tileHeight).apply { if (index % 2 == 1) leftMargin = dp(8) })
                }
            }, LinearLayout.LayoutParams(WRAP, WRAP))
            addView(greeting, LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(14) })
            addView(TextClock(context).apply {
                format24Hour = "EEEE d MMMM"
                format12Hour = "EEEE d MMMM"
                setTextColor(MUTED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            }, LinearLayout.LayoutParams(WRAP, WRAP))
        }
    }

    private fun calendarCard(card: DashCard.Calendar): View {
        val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        calendars += AgendaCard(card.entities, card.view, list)
        showAgendaMessage(list, R.string.native_loading)
        return card().apply {
            orientation = LinearLayout.VERTICAL
            card.title?.let { title ->
                addView(text(18f, Color.WHITE, bold = true).apply { text = title },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { bottomMargin = dp(10) })
            }
            addView(ScrollView(context).apply { isVerticalScrollBarEnabled = false; addView(list) },
                LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
    }

    private fun tileView(card: DashCard.Tile): View {
        val domain = card.entity.substringBefore('.')
        val mode = when (domain) {
            in TOGGLE_DOMAINS -> LightTileView.Mode.TOGGLE
            in ACTIVATE_DOMAINS -> LightTileView.Mode.ACTIVATE
            else -> LightTileView.Mode.READ_ONLY
        }
        return LightTileView(context, card.entity, card.name, mode, slider = domain == "light" && card.brightness).apply {
            onToggle = {
                when (domain) {
                    in TOGGLE_DOMAINS -> client?.callService(domain, "toggle", card.entity)
                    "scene", "script" -> client?.callService(domain, "turn_on", card.entity)
                    "button", "input_button" -> client?.callService(domain, "press", card.entity)
                }
            }
            onBrightness = { percent ->
                if (percent <= 0) client?.callService("light", "turn_off", card.entity)
                else client?.callService("light", "turn_on", card.entity, JSONObject().put("brightness_pct", percent))
            }
            tiles.getOrPut(card.entity) { ArrayList() } += this
            bind(store?.let { it[card.entity] ?: EntityState.missing(card.entity) })
        }
    }

    private fun cameraCard(card: DashCard.Camera, width: Int): View {
        val live = text(13f, Color.WHITE, bold = true).apply {
            text = "● " + context.getString(R.string.camera_live)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(LIVE_BADGE) }
            visibility = GONE
        }
        val view = CameraTakeoverView(context)
        // One hardware decoder in practice: only the first camera on screen plays live.
        val camera = CameraCard(card.entity, view, live = cameras.none { it.live })
        cameras += camera
        view.onLive = { isLive ->
            live.visibility = if (isLive) VISIBLE else GONE
            if (isLive) camera.played = true
        }
        view.onStreamError = {
            camera.stream = null
            val client = client
            if (camera.played) {
                // A stream that played and ended (HA restart, idle stream): ask for a fresh URL.
                camera.played = false
                postDelayed({ if (camera.running && camera in cameras) requestStream(camera) }, STREAM_RETRY_MS)
            } else if (camera.running && client != null) {
                // Never played (camera unreachable from HA): snapshots until the dashboard is shown again.
                view.start(client, camera.entity, SNAPSHOT_MS)
            }
        }
        view.setOnClickListener { onCameraTap?.invoke(card.entity, camera.stream) }
        val ownHeight = width * 9 / 16
        return object : FrameLayout(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                // The picture must not size the card (a snapshot reports its own pixel height):
                // 16:9 of the card's width unless the grid gives it an exact height.
                val exact = MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
                val height = if (exact) MeasureSpec.getSize(heightMeasureSpec) else ownHeight
                super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY))
            }
        }.apply {
            background = glass()
            clipToOutline = true
            addView(view, LayoutParams(MATCH, MATCH))
            addView(live, LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(14), dp(14), 0) })
        }
    }

    private fun updateCameras() {
        val client = client
        val run = cameraActive && connected && isShown && client != null
        cameras.forEach { camera ->
            if (run && !camera.running) {
                camera.running = true
                if (camera.live) requestStream(camera) else camera.view.start(client!!, camera.entity, SNAPSHOT_MS)
            } else if (!run && camera.running) {
                camera.running = false
                camera.stream = null
                camera.played = false
                camera.view.stop()
            }
        }
    }

    private fun requestStream(camera: CameraCard) {
        val client = client ?: return
        // Only the live card asks for a stream, so the address set in WallMode goes to the first camera card.
        config?.cameraStream?.takeIf { it.isNotEmpty() }?.let { direct ->
            camera.stream = direct
            camera.view.play(direct, audio = false)
            return
        }
        val message = JSONObject().put("type", "camera/stream").put("entity_id", camera.entity).put("format", "hls")
        client.request(message) { result ->
            if (!camera.running || camera !in cameras || client !== this.client) return@request
            val url = result?.optString("url")?.takeIf { it.isNotEmpty() }?.let(client::absoluteUrl)
            camera.stream = url
            // No stream feature (or it failed): snapshots, like the other camera cards.
            if (url != null) camera.view.play(url, audio = false) else camera.view.start(client, camera.entity, SNAPSHOT_MS)
        }
    }

    private fun startCalendars() {
        val client = client ?: return
        val scope = scope ?: return
        if (calendars.isEmpty() || !client.isConfigured) return
        val targets = calendars.toList()
        calendarJob = scope.launch {
            while (isActive) {
                targets.forEach { refreshAgenda(client, it) }
                delay(CALENDAR_REFRESH_MS)
            }
        }
    }

    private fun showTime() {
        val now = LocalTime.now()
        val text = now.format(DateTimeFormatter.ofPattern(if (DateFormat.is24HourFormat(context)) "HHmm" else "hhmm"))
        clocks.forEach { face ->
            face.digits.forEachIndexed { index, digit -> digit.text = text[index].toString() }
            face.greeting.setText(NativeAgenda.greetingFor(now.hour))
        }
    }

    private fun showStatus(state: HomeAssistantClient.Status) {
        val message = when (state) {
            HomeAssistantClient.Status.CONNECTED -> null
            HomeAssistantClient.Status.CONNECTING -> R.string.native_connecting
            HomeAssistantClient.Status.AUTH_FAILED -> R.string.native_auth_failed
            HomeAssistantClient.Status.DISCONNECTED -> R.string.native_disconnected
        }
        status.visibility = if (message == null) GONE else VISIBLE
        message?.let(status::setText)
        if (state == HomeAssistantClient.Status.AUTH_FAILED && drawnConfig == null) {
            showMessage(context.getString(R.string.native_auth_failed))
        }
    }

    private suspend fun refreshAgenda(client: HomeAssistantClient, card: AgendaCard) {
        val (entities, list) = card.entities to card.list
        if (entities.isEmpty()) return showAgendaMessage(list, R.string.native_no_events)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val followsCard = config?.agendaFollowsCard != false
        val days = if (followsCard) NativeAgenda.daysFor(card.view, today) else AGENDA_DAYS
        val start = today.atStartOfDay(zone).toOffsetDateTime().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val end = today.plusDays(days.toLong()).atStartOfDay(zone).toOffsetDateTime()
            .format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)
        val bodies = withContext(Dispatchers.IO) {
            entities.map { id -> async { id to client.fetchCalendar(id, start, end) } }.awaitAll()
        }
        if (bodies.all { it.second == null }) return showAgendaMessage(list, R.string.native_calendar_unavailable)
        val events = bodies.flatMap { (id, body) -> body?.let { NativeAgenda.parse(id, it, zone) }.orEmpty() }
        val grouped = NativeAgenda.group(events, today, days)
        // HA's list views skip free days; today and tomorrow always show both.
        val shown = if (followsCard) grouped.filter { it.events.isNotEmpty() } else grouped
        if (shown.isEmpty()) return showAgendaMessage(list, R.string.native_no_events)
        renderAgenda(list, shown, entities, today)
    }

    private fun renderAgenda(list: LinearLayout, days: List<AgendaDay>, calendars: List<String>, today: LocalDate) {
        list.removeAllViews()
        val time = DateTimeFormatter.ofPattern("HH:mm")
        // Android's own date names, as the clock card uses (java.time capitalises Dutch months here).
        val dayFormat = DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEdMMMM")
        days.forEachIndexed { dayIndex, day ->
            val offset = day.date.toEpochDay() - today.toEpochDay()
            val label = if (offset <= 1) {
                val zone = ZoneId.systemDefault()
                DateUtils.getRelativeTimeSpanString(
                    day.date.atStartOfDay(zone).toInstant().toEpochMilli(),
                    today.atStartOfDay(zone).toInstant().toEpochMilli(),
                    DateUtils.DAY_IN_MILLIS
                ).toString()
            } else DateFormat.format(dayFormat, day.date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()).toString()
            list.addView(text(15f, ACCENT, bold = true).apply { text = label.replaceFirstChar { it.titlecase() } },
                LinearLayout.LayoutParams(WRAP, WRAP).apply { if (dayIndex > 0) topMargin = dp(14); bottomMargin = dp(8) })
            if (day.events.isEmpty()) list.addView(text(16f, MUTED).apply { setText(R.string.native_no_events) })
            day.events.forEach { event ->
                val color = CALENDAR_COLORS[calendars.indexOf(event.calendarId).coerceAtLeast(0) % CALENDAR_COLORS.size]
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.TOP }
                row.addView(text(15f, MUTED).apply {
                    text = if (event.allDay) context.getString(R.string.native_all_day)
                    else "${event.startTime!!.format(time)}–${event.endTime!!.format(time)}"
                }, LinearLayout.LayoutParams(dp(104), WRAP).apply { topMargin = dp(2) })
                row.addView(View(context).apply {
                    background = GradientDrawable().apply { cornerRadius = dp(2).toFloat(); setColor(color) }
                }, LinearLayout.LayoutParams(dp(4), dp(22)).apply { rightMargin = dp(12); topMargin = dp(1) })
                row.addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(18f, Color.WHITE).apply { text = event.summary; maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
                    if (event.location.isNotEmpty()) addView(text(13f, MUTED).apply {
                        text = event.location; maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                    })
                }, LinearLayout.LayoutParams(0, WRAP, 1f))
                list.addView(row, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(10) })
            }
        }
    }

    private fun showAgendaMessage(list: LinearLayout, message: Int) {
        list.removeAllViews()
        list.addView(text(16f, MUTED).apply { setText(message) })
    }

    /** A translucent card: dark navy fill, thin light edge, large radius. */
    private fun glass() = GradientDrawable().apply {
        cornerRadius = dp(24).toFloat()
        setColor(GLASS_FILL)
        setStroke(dp(1), GLASS_EDGE)
    }

    private fun card() = LinearLayout(context).apply {
        background = glass()
        setPadding(dp(20), dp(18), dp(20), dp(18))
    }

    /** One clock digit on a dark tile, split across the middle like a flip clock. */
    private fun digitTile(digitPx: Float) = FrameLayout(context).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(TILE_TOP, TILE_BOTTOM)).apply {
            cornerRadius = dp(14).toFloat()
        }
        addView(TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, digitPx)
            setTextColor(Color.WHITE)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            includeFontPadding = false
        }, LayoutParams(MATCH, MATCH))
        addView(View(context).apply { setBackgroundColor(TILE_SPLIT) }, LayoutParams(MATCH, dp(2), Gravity.CENTER_VERTICAL))
    }

    private fun text(sizeSp: Float, color: Int, bold: Boolean = false) = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        clockTick.run()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateCameras()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(clockTick)
        stop()
    }

    private companion object {
        const val MATCH = LinearLayout.LayoutParams.MATCH_PARENT
        const val WRAP = LinearLayout.LayoutParams.WRAP_CONTENT
        const val DEFAULT_DASHBOARD = "lovelace"
        const val GRID = 12
        /** Home Assistant's sections grid: 56 px rows, 8 px gaps. */
        const val ROW_DP = 56
        const val CARD_GAP_DP = 8
        const val SECTION_GAP_DP = 16
        const val AGENDA_DAYS = 2
        const val CALENDAR_REFRESH_MS = 10 * 60 * 1000L
        const val SNAPSHOT_MS = 10_000L
        const val STREAM_RETRY_MS = 2_000L
        const val MINUTE_MS = 60_000L
        val TOGGLE_DOMAINS = setOf("light", "switch", "fan", "input_boolean")
        val ACTIVATE_DOMAINS = setOf("scene", "script", "button", "input_button")
        val NAVY_TOP = Color.rgb(27, 44, 85)
        val NAVY_BOTTOM = Color.rgb(10, 17, 36)
        val SCRIM = Color.argb(110, 6, 12, 30)
        val GLASS_FILL = Color.argb(140, 22, 36, 70)
        val GLASS_EDGE = Color.argb(46, 255, 255, 255)
        val TILE_TOP = Color.rgb(44, 48, 58)
        val TILE_BOTTOM = Color.rgb(20, 23, 30)
        val TILE_SPLIT = Color.argb(150, 0, 0, 0)
        val LIVE_BADGE = Color.argb(200, 200, 30, 40)
        val MUTED = Color.rgb(170, 180, 200)
        val ACCENT = Color.rgb(138, 180, 248)
        val CALENDAR_COLORS = intArrayOf(
            Color.rgb(138, 180, 248), Color.rgb(242, 139, 130), Color.rgb(253, 214, 99), Color.rgb(129, 201, 149),
            Color.rgb(197, 138, 249), Color.rgb(120, 217, 236), Color.rgb(252, 173, 112), Color.rgb(255, 139, 203)
        )
    }
}

/**
 * One entity tile, drawn like Home Assistant's tile card: icon badge, name and state, and with
 * [slider] a brightness bar below them. [Mode.TOGGLE]: tap toggles, the bar sets the brightness.
 * [Mode.ACTIVATE]: tap runs the scene, script or button. [Mode.READ_ONLY]: shows the state.
 */
@SuppressLint("ViewConstructor")
internal class LightTileView(
    context: Context,
    private val entityId: String,
    private val nameOverride: String? = null,
    private val mode: Mode = Mode.TOGGLE,
    private val slider: Boolean = false,
) : View(context) {
    enum class Mode { TOGGLE, ACTIVATE, READ_ONLY }

    var onToggle: (() -> Unit)? = null
    var onBrightness: ((Int) -> Unit)? = null

    private var state: EntityState? = null
    private var dragPercent: Int? = null
    private var sliding = false
    private var moved = false
    private var downX = 0f
    private var downY = 0f
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity
    private val pad = PAD_DP * density
    private val rect = RectF()
    private val bar = RectF()
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density; color = EDGE }
    private val namePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); textSize = 15 * scaledDensity
    }
    private val statePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * scaledDensity }
    private val icons = HashMap<Int, Drawable>()

    /** The bar shows only for a light that can dim, as HA hides features the entity does not support. */
    private val showsBar: Boolean get() = slider && mode == Mode.TOGGLE && state?.isDimmable == true

    fun bind(newState: EntityState?) {
        state = newState
        if (!sliding) dragPercent = null
        contentDescription = nameOverride ?: newState?.name ?: entityId
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bar.set(pad, h - pad - BAR_DP * density, w - pad, h - pad)
    }

    // ponytail: always HA's horizontal tile; narrow tiles ellipsize instead of switching to HA's vertical layout.
    override fun onDraw(canvas: Canvas) {
        val s = state
        val available = s?.isAvailable == true
        val on = available && s!!.isOn
        val accent = s?.rgbColor?.let { it or 0xFF000000.toInt() }?.takeIf { luminance(it) > 0.15 } ?: WARM
        val color = when {
            !available -> UNAVAILABLE
            mode != Mode.TOGGLE -> ACTIVE
            on -> accent
            else -> INACTIVE
        }
        val radius = RADIUS_DP * density
        rect.set(density / 2, density / 2, width - density / 2, height - density / 2)
        fill.color = FILL
        canvas.drawRoundRect(rect, radius, radius, fill)
        canvas.drawRoundRect(rect, radius, radius, edge)

        // Header: icon badge, then name over state, centred in the space above the bar.
        val cy = (if (slider) bar.top else height.toFloat()) / 2
        val badge = ICON_DP * density / 2
        val cx = pad + badge
        fill.color = withAlpha(color, 0x33)
        canvas.drawCircle(cx, cy, badge, fill)
        val half = (12 * density).toInt()
        icons.getOrPut(iconRes(s)) { context.getDrawable(iconRes(s))!!.mutate() }.apply {
            setTint(color)
            setBounds((cx - half).toInt(), (cy - half).toInt(), (cx + half).toInt(), (cy + half).toInt())
            draw(canvas)
        }

        val percent = if (mode != Mode.TOGGLE) 0 else dragPercent ?: if (on) s!!.brightnessPercent ?: 100 else 0
        val label = when {
            s == null -> ""
            !available -> context.getString(R.string.native_unavailable)
            mode == Mode.ACTIVATE -> ""
            mode == Mode.READ_ONLY -> readOnlyLabel(s)
            percent > 0 && (dragPercent != null || s.brightnessPercent != null) -> "$percent%"
            on -> context.getString(R.string.native_light_on)
            else -> context.getString(R.string.native_light_off)
        }
        val textX = pad + ICON_DP * density + 10 * density
        val textWidth = width - textX - pad
        namePaint.color = if (available) Color.WHITE else UNAVAILABLE
        val name = TextUtils.ellipsize(nameOverride ?: s?.name ?: entityId, namePaint, textWidth, TextUtils.TruncateAt.END)
        if (label.isEmpty()) {
            canvas.drawText(name, 0, name.length, textX, cy + namePaint.textSize * 0.35f, namePaint)
        } else {
            canvas.drawText(name, 0, name.length, textX, cy - 3 * density, namePaint)
            statePaint.color = MUTED
            val shown = TextUtils.ellipsize(label, statePaint, textWidth, TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, textX, cy + statePaint.textSize + density, statePaint)
        }

        if (!showsBar) return
        val barRadius = RADIUS_DP * density
        fill.color = withAlpha(if (percent > 0) accent else INACTIVE, 0x33)
        canvas.drawRoundRect(bar, barRadius, barRadius, fill)
        if (percent <= 0) return
        val end = bar.left + bar.width() * percent / 100f
        canvas.save()
        canvas.clipRect(bar.left, bar.top, end, bar.bottom)
        fill.color = accent
        canvas.drawRoundRect(bar, barRadius, barRadius, fill)
        canvas.restore()
        // White handle just inside the end of the fill.
        val handleX = (end - 8 * density).coerceAtLeast(bar.left + 6 * density)
        val handleHalf = bar.height() / 4
        fill.color = Color.WHITE
        rect.set(handleX - 2 * density, bar.centerY() - handleHalf, handleX + 2 * density, bar.centerY() + handleHalf)
        canvas.drawRoundRect(rect, 2 * density, 2 * density, fill)
    }

    /** HA's default icons: bulb (a group of bulbs for a light group), struck through when off. */
    private fun iconRes(s: EntityState?): Int {
        val off = s?.isOn != true
        val group = s?.attributes?.has("entity_id") == true
        return when {
            !entityId.startsWith("light.") -> when (mode) {
                // ponytail: one stand-in icon per tile kind; the entity's own `icon` is not drawn.
                Mode.TOGGLE -> R.drawable.ic_tile_power
                Mode.ACTIVATE -> R.drawable.ic_tile_play
                Mode.READ_ONLY -> R.drawable.ic_tile_eye
            }
            group && off -> R.drawable.ic_tile_lightbulb_group_off
            group -> R.drawable.ic_tile_lightbulb_group
            off -> R.drawable.ic_tile_lightbulb_off
            else -> R.drawable.ic_tile_lightbulb
        }
    }

    private fun readOnlyLabel(s: EntityState): String = when (s.state) {
        "on" -> context.getString(R.string.native_light_on)
        "off" -> context.getString(R.string.native_light_off)
        else -> listOf(s.state, s.attributes.optString("unit_of_measurement")).filter { it.isNotEmpty() }.joinToString(" ")
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val s = state ?: return false
        if (!s.isAvailable || mode == Mode.READ_ONLY) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                moved = false
                sliding = showsBar && event.y >= bar.top - pad
                if (sliding) {
                    // Like HA's slider: a touch on the bar sets the brightness right away.
                    parent?.requestDisallowInterceptTouchEvent(true)
                    dragPercent = percentAt(event.x)
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (sliding) {
                    dragPercent = percentAt(event.x)
                    invalidate()
                } else if (abs(event.x - downX) > touchSlop || abs(event.y - downY) > touchSlop) {
                    moved = true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (sliding) dragPercent?.let { onBrightness?.invoke(it) } else if (!moved) performClick()
                sliding = false
            }
            MotionEvent.ACTION_CANCEL -> {
                sliding = false
                dragPercent = null
                invalidate()
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        onToggle?.invoke()
        return true
    }

    /** HA's brightness slider runs 1..100: turning off is a tap on the tile. */
    private fun percentAt(x: Float) = ((x - bar.left) / bar.width() * 100).roundToInt().coerceIn(1, 100)

    private fun luminance(color: Int) =
        (0.2126 * Color.red(color) + 0.7152 * Color.green(color) + 0.0722 * Color.blue(color)) / 255.0

    private fun withAlpha(color: Int, alpha: Int) = (color and 0x00FFFFFF) or (alpha shl 24)

    private companion object {
        // HA tile card sizes.
        const val PAD_DP = 10
        const val ICON_DP = 36
        const val BAR_DP = 42
        const val RADIUS_DP = 12
        val WARM = Color.rgb(255, 179, 71)
        val ACTIVE = Color.rgb(138, 180, 248)
        val INACTIVE = Color.rgb(140, 148, 160)
        val UNAVAILABLE = Color.rgb(90, 96, 106)
        val MUTED = Color.rgb(170, 180, 200)
        // Same glass as the dashboard cards.
        val FILL = Color.argb(140, 22, 36, 70)
        val EDGE = Color.argb(46, 255, 255, 255)
    }
}
