package sols.sync.agent.desktop

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import sols.sync.AppLog
import sols.sync.agent.core.Approver
import sols.sync.agent.core.Desktop
import sols.sync.agent.core.Element
import sols.sync.agent.core.Observation
import sols.sync.agent.core.ScreenImage
import sols.sync.agent.core.Tool
import sols.sync.agent.core.ToolCall
import sols.sync.agent.core.ToolResult
import sols.sync.voice.ActiveWindow
import sols.sync.voice.Box
import sols.sync.voice.Point
import sols.sync.voice.Screen
import sols.sync.voice.ScreenPointer
import sols.sync.voice.ScreenReader
import kotlin.math.roundToInt

/** A picture of the computer's screen; [width] and [height] are the screen's own size. */
class Shot(val bitmap: Bitmap, val width: Int, val height: Int) : ScreenImage

/**
 * Carries out the agent's tools on the computer. Clicks go to a real interface element when the app
 * reports them; otherwise the target is looked for in a picture, as recognised text first.
 */
class DesktopTools(
    private val link: DesktopLink,
    private val reader: ScreenReader,
    private val pointer: ScreenPointer,
) : Desktop {
    private var channel: AgentChannel? = null

    /** Which list of elements the numbers belong to. */
    private var snapshot = -1
    private var elements: List<Element> = emptyList()
    private var shot: Shot? = null
    private var screen: Screen? = null

    /** Where the user works in [shot], learned from what the last steps changed. */
    private var window: Box? = null
    private var settle = 0L

    override val os get() = channel?.hello?.os.orEmpty()

    override suspend fun connect() {
        if (channel?.isOpen != true) channel = link.open()
    }

    fun close() {
        channel?.close()
        channel = null
        reader.close()
    }

    private suspend fun send(tool: String, approver: Approver = NOBODY, args: JsonObjectBuilder.() -> Unit = {}): AgentChannel.Reply {
        connect()
        return channel!!.call(tool, buildJsonObject(args), approver)
    }

    override suspend fun perform(call: ToolCall, seen: Observation?, approver: Approver): ToolResult {
        if (call.tool == Tool.LOOK) {
            val now = look(picture = true)
            return shot?.let { ToolResult(true, "", image = it) } ?: ToolResult(false, now.problem ?: "No picture came back.")
        }
        var marked: ScreenImage? = null
        val reply = when (call.tool) {
            Tool.CLICK -> {
                val element = call.element
                if (element != null) send("click", approver) { put("snapshot", snapshot); put("element", element); kind(call) }
                else {
                    val at = locate(call.arg("target"), call.arg("where")) ?: return cantFind(call.arg("target"))
                    marked = shot?.marked(listOf(at))
                    send("click", approver) { at.onScreen().let { put("x", it.x); put("y", it.y) }; kind(call) }
                }
            }
            Tool.DRAG -> {
                val from = locate(call.arg("from"), "") ?: return cantFind(call.arg("from"))
                val to = locate(call.arg("to"), "") ?: return cantFind(call.arg("to"))
                marked = shot?.marked(listOf(from, to))
                send("drag", approver) {
                    from.onScreen().let { put("from_x", it.x); put("from_y", it.y) }
                    to.onScreen().let { put("to_x", it.x); put("to_y", it.y) }
                }
            }
            Tool.TYPE_TEXT -> send("type_text", approver) {
                put("text", call.arg("text"))
                call.element?.let { put("snapshot", snapshot); put("element", it) }
            }
            Tool.PRESS_KEY -> send("press_key", approver) { put("key", call.arg("key").replace(" ", "")) }
            Tool.SCROLL -> send("scroll", approver) {
                put("direction", call.arg("direction"))
                put("amount", (call.arg("amount").toDoubleOrNull()?.roundToInt() ?: 5).coerceIn(1, 30))
            }
            else -> send(call.tool.id, approver) { call.args.forEach { (k, v) -> put(k, v) } }
        }
        if (call.tool.changesScreen) settle = if (call.tool == Tool.OPEN_APP) APP_START_MS else SETTLE_MS
        val installed = (reply.data["installed"] as? JsonArray)?.joinToString { it.string() }.orEmpty()
        val exit = (reply.data["exit_code"] as? JsonPrimitive)?.intOrNull
        return ToolResult(
            ok = reply.ok && (exit ?: 0) == 0,
            text = reply.text,
            more = if (installed.isEmpty()) "" else "${reply.text} Installed: $installed",
            image = marked,
            refused = reply.reason == "refused",
        )
    }

    private fun JsonObjectBuilder.kind(call: ToolCall) {
        if (call.arg("kind") == "right") put("button", "right")
        if (call.arg("kind") == "double") put("count", 2)
    }

    private fun cantFind(what: String) = ToolResult(false, "Couldn't find “$what” on the screen")

    // ── Seeing ───────────────────────────────────────────────────────────────

    override suspend fun observe(picture: Boolean): Observation {
        delay(settle)
        settle = 0
        return look(picture)
    }

    private suspend fun look(picture: Boolean): Observation {
        connect()
        val before = elements
        val earlier = shot
        var withPicture = picture || channel?.hello?.uiTree == false
        var reply = send("observe") { put("image", withPicture); put("max_width", PICTURE_WIDTH) }
        elements = elements(reply.data)
        // An app that reports next to nothing has to be looked at instead.
        if (elements.count { it.role !in DECORATION } < FEWEST_ELEMENTS) {
            elements = emptyList()
            if (!withPicture) {
                withPicture = true
                reply = send("observe") { put("image", true); put("max_width", PICTURE_WIDTH) }
            }
        }
        snapshot = (reply.data["snapshot"] as? JsonPrimitive)?.intOrNull ?: -1
        val front = reply.data["window"] as? JsonObject
        val problem = if (withPicture) see(reply) else { shot = null; screen = null; null }
        val changed = when {
            before.isNotEmpty() && elements.isNotEmpty() -> before.map { it.copy(id = 0) } != elements.map { it.copy(id = 0) }
            else -> notice(earlier, shot)
        }
        val text = screen
        val area = window
        return Observation(
            app = front?.get("app").string(),
            title = front?.get("title").string(),
            elements = elements,
            text = { goal, max -> text?.describe(goal, max, area).orEmpty() },
            image = shot,
            changed = changed,
            problem = problem.takeIf { elements.isEmpty() },
        )
    }

    private fun elements(data: JsonObject): List<Element> = (data["elements"] as? JsonArray).orEmpty().mapNotNull {
        val e = it as? JsonObject ?: return@mapNotNull null
        Element(
            (e["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null,
            e["role"].string(), e["name"].string(), e["value"].string(), e["focused"].flag(), e["enabled"] == null || e["enabled"].flag()
        )
    }

    /** Takes in the picture and its text. Returns what is wrong with it, if something is. */
    private suspend fun see(reply: AgentChannel.Reply): String? {
        shot = null
        screen = null
        val bitmap = withContext(Dispatchers.Default) {
            runCatching {
                val bytes = Base64.decode(reply.data["image"].string(), Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        } ?: return reply.text.ifBlank { "The computer sent no picture of its screen." }
        if (bitmap.isBlank()) return "The computer sent a blank picture; it may not allow screen capture."
        fun size(name: String, other: Int) = (reply.data[name] as? JsonPrimitive)?.intOrNull ?: other
        shot = Shot(bitmap, size("width", bitmap.width), size("height", bitmap.height))
        screen = try {
            reader.read(bitmap)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLog.w(TAG, "text recognition failed", e)
            null
        }
        return null
    }

    /** Whether the picture changed, and which window that says is in front. */
    private suspend fun notice(before: Shot?, after: Shot?): Boolean? {
        val a = before?.bitmap ?: return null
        val b = after?.bitmap ?: return null
        if (a.width != b.width || a.height != b.height) return null
        val change = withContext(Dispatchers.Default) { ActiveWindow.compare(a.cells(), b.cells(), b.width, b.height) }
        window = ActiveWindow.next(window, change.window)
        return change.any
    }

    /** A position in [shot] for something that is only described. */
    private suspend fun locate(target: String, where: String): Point? {
        if (shot == null) look(picture = true)
        return shot?.let { pointer.locate(it.bitmap, screen, target, where, window) }
    }

    private fun Point.onScreen(): Point {
        val s = shot ?: return this
        return Point(x * s.width / s.bitmap.width, y * s.height / s.bitmap.height)
    }

    private companion object {
        const val TAG = "DesktopTools"
        const val SETTLE_MS = 700L
        const val APP_START_MS = 2500L

        /** Enough to read small text. */
        const val PICTURE_WIDTH = 1920
        const val FEWEST_ELEMENTS = 3
        val DECORATION = setOf("window", "panel", "label", "text", "static", "image")

        /** Looking never needs approval; if the computer asks all the same, the answer is no. */
        val NOBODY = Approver { _, _ -> false }

        /** True for the uniform image some compositors return when capture is refused. */
        fun Bitmap.isBlank(): Boolean {
            val first = getPixel(0, 0)
            for (i in 0 until 40) for (j in 0 until 40) {
                if (getPixel(i * (width - 1) / 39, j * (height - 1) / 39) != first) return false
            }
            return true
        }

        fun Bitmap.cells(): IntArray {
            val small = Bitmap.createScaledBitmap(this, ActiveWindow.COLUMNS, ActiveWindow.ROWS, true)
            return IntArray(ActiveWindow.COLUMNS * ActiveWindow.ROWS).also {
                small.getPixels(it, 0, ActiveWindow.COLUMNS, 0, 0, ActiveWindow.COLUMNS, ActiveWindow.ROWS)
            }
        }

        /** A smaller copy with a ring on each point, for the list of steps. */
        fun Shot.marked(points: List<Point>): Shot {
            val w = minOf(720, bitmap.width)
            val copy = Bitmap.createScaledBitmap(bitmap, w, bitmap.height * w / bitmap.width, true).copy(Bitmap.Config.ARGB_8888, true)
            val scale = copy.width.toFloat() / bitmap.width
            val canvas = Canvas(copy)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            for (p in points) for ((color, stroke) in listOf(Color.WHITE to 7f, 0xFFE53935.toInt() to 4f)) {
                paint.color = color
                paint.strokeWidth = stroke
                canvas.drawCircle(p.x * scale, p.y * scale, 16f, paint)
            }
            return Shot(copy, width, height)
        }
    }
}
