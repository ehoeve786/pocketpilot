package app.pocketpilot.core.tools

import app.pocketpilot.capability.api.screen.Bounds
import app.pocketpilot.capability.api.screen.Element
import app.pocketpilot.capability.api.screen.ImageFormat
import app.pocketpilot.capability.api.screen.Role
import app.pocketpilot.capability.api.screen.ScreenCapturer
import app.pocketpilot.capability.api.screen.ScreenReader
import app.pocketpilot.capability.api.screen.Snapshot
import app.pocketpilot.capability.api.screen.SnapshotOptions
import app.pocketpilot.core.imaging.CaptureRequest
import app.pocketpilot.core.imaging.ImagePipeline
import app.pocketpilot.core.imaging.Transform
import app.pocketpilot.core.model.CapabilityId
import app.pocketpilot.core.model.ContentPart
import app.pocketpilot.core.model.RiskTier
import app.pocketpilot.core.model.Scope
import app.pocketpilot.core.model.Session
import app.pocketpilot.core.model.ToolAnnotations
import app.pocketpilot.core.model.ToolCall
import app.pocketpilot.core.model.ToolErrorCode
import app.pocketpilot.core.model.ToolException
import app.pocketpilot.core.model.ToolResult
import app.pocketpilot.core.model.ToolSpec
import app.pocketpilot.core.model.boolean
import app.pocketpilot.core.model.int
import app.pocketpilot.core.model.long
import app.pocketpilot.core.model.string
import app.pocketpilot.core.orchestrator.ToolHandler
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.util.Base64

private fun readSpec(
    name: String,
    title: String,
    description: String,
    inputSchema: String,
    capability: CapabilityId = CapabilityId.READ_UI,
) = ToolSpec(
    name = name,
    title = title,
    description = description,
    inputSchema = schema(inputSchema),
    riskTier = RiskTier.READ,
    requiredScopes = setOf(Scope.SCREEN_READ),
    requiredCapabilities = setOf(capability),
    annotations = ToolAnnotations(readOnly = true),
)

/** `screen.snapshot`: the UI as a flat element list (spec section 6). */
class ScreenSnapshotTool(
    private val reader: ScreenReader,
) : ToolHandler {
    override val spec =
        readSpec(
            name = "screen.snapshot",
            title = "Screen snapshot",
            description =
                "Returns what is on screen. ${SnapshotText.FORMAT} Use element IDs with ui.* tools; they are only " +
                    "valid for this snapshot. The status and navigation bars are left out unless includeSystemBars is " +
                    "true. Prefer this over screen.capture: it is cheaper and exact.",
            inputSchema =
                """{"type":"object","properties":{
                "maxNodes":{"type":"integer","description":"Element limit (default 300)"},
                "includeInvisible":{"type":"boolean","description":"Include elements not visible to the user"},
                "includeSystemBars":{"type":"boolean","description":"Include the status bar, navigation bar and taskbar"}
                },"additionalProperties":false}""",
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val max = call.arguments.int("maxNodes") ?: SnapshotOptions.DEFAULT_MAX_ELEMENTS
        if (max !in 1..MAX_NODES) invalid("maxNodes must be between 1 and $MAX_NODES")
        val options =
            SnapshotOptions(
                maxElements = max,
                includeInvisible = call.arguments.boolean("includeInvisible") ?: false,
                includeSystemBars = call.arguments.boolean("includeSystemBars") ?: false,
            )
        return ToolResult.success(reader.snapshot(options).toText())
    }

    private companion object {
        const val MAX_NODES = 2_000
    }
}

/** `screen.find`: elements matching a selector in a fresh snapshot. */
class ScreenFindTool(
    private val reader: ScreenReader,
) : ToolHandler {
    override val spec =
        readSpec(
            name = "screen.find",
            title = "Find on screen",
            description =
                "Finds elements on the current screen. text and description match case-insensitively by substring; " +
                    "text also matches an element's accessibility label, where icons and Quick Settings tiles keep theirs. " +
                    "resourceId by suffix (\"title\" matches \"android:id/title\"), role exactly. Returns the snapshot ID " +
                    "and one line per match, in screen.snapshot's format. includeInvisible also matches elements scrolled out of view.",
            inputSchema = selectorSchema(""","includeInvisible":{"type":"boolean"}"""),
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val selector = Selector.from(call.arguments)
        val hidden = call.arguments.boolean("includeInvisible") ?: false
        val options = if (hidden) SnapshotOptions(maxElements = MAX_HIDDEN_NODES, includeInvisible = true) else SnapshotOptions()
        val snapshot = reader.snapshot(options)
        val matches = selector.match(snapshot)
        if (matches.isEmpty() && selector.role != null) {
            // Models often guess the role (checkbox for a switch tile); the text is the stronger hint.
            val loose = selector.copy(role = null).match(snapshot)
            if (loose.isNotEmpty()) {
                val found = SnapshotText.matches(snapshot.id, loose)
                return ToolResult.success("No element with role ${selector.role.name.lowercase()} matched; these match the rest:\n$found")
            }
        }
        if (matches.isEmpty()) {
            throw ToolException(
                ToolErrorCode.ELEMENT_NOT_FOUND,
                "Nothing on screen matches $selector",
                "Take a screen.snapshot to see what is there, or scroll with ui.swipe and try again",
            )
        }
        return ToolResult.success(SnapshotText.matches(snapshot.id, matches))
    }

    private companion object {
        const val MAX_HIDDEN_NODES = 2_000
    }
}

/** `screen.wait_for`: polls until a selector matches. */
class ScreenWaitForTool(
    private val reader: ScreenReader,
) : ToolHandler {
    override val spec =
        readSpec(
            name = "screen.wait_for",
            title = "Wait for element",
            description =
                "Waits until an element matching the selector is on screen (same matching as screen.find) and returns " +
                    "it, or fails with TIMEOUT. timeoutMs defaults to 10000, at most 30000.",
            inputSchema = selectorSchema(""","timeoutMs":{"type":"integer"}"""),
        )

    override val timeoutMs: Long = MAX_WAIT_MS + 5_000

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val selector = Selector.from(call.arguments)
        val wait = (call.arguments.long("timeoutMs") ?: DEFAULT_WAIT_MS).coerceIn(0, MAX_WAIT_MS)

        suspend fun look(): FindResult? {
            val snapshot = reader.snapshot()
            return selector.match(snapshot).takeIf { it.isNotEmpty() }?.let { FindResult(snapshot.id, it) }
        }

        // The screen is read once whatever the wait, so a wait of 0 still answers "is it there now".
        val found =
            look() ?: withTimeoutOrNull(wait) {
                var result: FindResult? = null
                while (result == null) {
                    reader.awaitChange(POLL_MS)
                    result = look()
                }
                result
            }
        found ?: throw ToolException(
            ToolErrorCode.TIMEOUT,
            "Nothing matched $selector within $wait ms",
            "Take a screen.snapshot to see what is on screen instead",
        )
        return ToolResult.success(SnapshotText.matches(found.snapshotId, found.matches))
    }

    private companion object {
        const val DEFAULT_WAIT_MS = 10_000L
        const val MAX_WAIT_MS = 30_000L
        const val POLL_MS = 500L
    }
}

/** `screen.wait_for_change`: returns the next settled screen. */
class ScreenWaitForChangeTool(
    private val reader: ScreenReader,
) : ToolHandler {
    override val spec =
        readSpec(
            name = "screen.wait_for_change",
            title = "Wait for screen change",
            description =
                "Waits for the screen to change and settle, then returns the new snapshot. If nothing changes within " +
                    "timeoutMs (default 5000, at most 30000) it says so and returns the current snapshot.",
            inputSchema = """{"type":"object","properties":{"timeoutMs":{"type":"integer"}},"additionalProperties":false}""",
        )

    override val timeoutMs: Long = 35_000

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val wait = (call.arguments.long("timeoutMs") ?: 5_000L).coerceIn(0, 30_000)
        val changed = reader.awaitChange(wait)
        val snapshot = reader.snapshot()
        val lead = if (changed) "The screen changed." else "No change within $wait ms."
        return ToolResult.success("$lead\n${snapshot.toText()}")
    }
}

/** `screen.capture`: a screenshot, scaled and redacted, with the transform back to screen pixels. */
class ScreenCaptureTool(
    private val capturer: ScreenCapturer,
    private val pipeline: ImagePipeline,
    private val reader: ScreenReader,
) : ToolHandler {
    override val spec =
        readSpec(
            name = "screen.capture",
            title = "Screenshot",
            description =
                "Takes a screenshot. The long edge is scaled to maxEdge (default 1280, 512 to native). Password fields " +
                    "and apps PocketPilot keeps private are blacked out. The text part gives the image size and a " +
                    "transform: screenX = offsetX + imageX * scaleX, screenY = offsetY + imageY * scaleY; ui.tap takes " +
                    "screen pixels. Use screen.snapshot when " +
                    "you only need text and element IDs.",
            inputSchema =
                """{"type":"object","properties":{
                "maxEdge":{"type":"integer"},
                "format":{"type":"string","enum":["webp","jpeg","png"]},
                "quality":{"type":"integer","description":"30 to 100, default 80"},
                "region":{"type":"object","description":"Crop to this screen rectangle","properties":{
                  "left":{"type":"integer"},"top":{"type":"integer"},"right":{"type":"integer"},"bottom":{"type":"integer"}},
                  "required":["left","top","right","bottom"]}
                },"additionalProperties":false}""",
            capability = CapabilityId.CAPTURE_SCREEN,
        )

    override suspend fun execute(
        call: ToolCall,
        session: Session,
    ): ToolResult {
        val args = call.arguments
        val region =
            args["region"]?.jsonObject?.let { r ->
                Bounds(r.int("left") ?: 0, r.int("top") ?: 0, r.int("right") ?: 0, r.int("bottom") ?: 0)
                    .also { if (it.isEmpty) invalid("region must have right > left and bottom > top") }
            }
        val format = args.string("format")?.let { ImageFormat.valueOf(it.uppercase()) } ?: ImageFormat.WEBP
        // The frame comes first and the snapshot after it, so a password field that showed in the frame is in the snapshot too.
        // Without the reader the password fields cannot be found, so no frame is taken at all.
        if (!reader.available.value) {
            throw ToolException(
                ToolErrorCode.CAPABILITY_UNAVAILABLE,
                "The screenshot is not taken: the accessibility service is off, so password fields could not be hidden",
                "Turn on PocketPilot's accessibility service, then try again.",
            )
        }
        // Read before the frame as well as after it: a banking app that closes, or a notification that leaves, between
        // the two would be in the picture but in neither list alone.
        val hiddenBefore = reader.snapshot(WHOLE_SCREEN).let { passwordBounds(it) + it.hidden }
        val frame = capturer.capture()
        // Password fields and whatever ScreenPrivacy hid from the snapshot, such as a banking app in split screen.
        // The whole screen is read for this, not the first 300 elements a snapshot shows: a password field far down a
        // busy page, or one in a system bar's window, is in the frame too.
        val passwords = hiddenBefore + reader.snapshot(WHOLE_SCREEN).let { passwordBounds(it) + it.hidden }
        val image =
            pipeline.process(
                frame,
                CaptureRequest(
                    maxEdge = args.int("maxEdge") ?: CaptureRequest.DEFAULT_MAX_EDGE,
                    format = format,
                    quality = args.int("quality") ?: CaptureRequest.DEFAULT_QUALITY,
                    region = region,
                    redact = passwords,
                ),
            )
        if (image.bytes.size > MAX_IMAGE_BYTES) {
            throw ToolException(
                ToolErrorCode.INVALID_ARGUMENTS,
                "The picture is ${image.bytes.size / KILOBYTE} KB, over the limit of ${MAX_IMAGE_BYTES / KILOBYTE} KB",
                "Ask for a smaller maxEdge, a region, or webp or jpeg in place of png.",
            )
        }
        val info = CaptureInfo(image.width, image.height, frame.width, frame.height, image.transform, "%016x".format(image.hash))
        return ToolResult(
            content =
                listOf(
                    ContentPart.Image(Base64.getEncoder().encodeToString(image.bytes), image.format.mimeType),
                    ContentPart.Text(compactJson.encodeToString(CaptureInfo.serializer(), info)),
                ),
        )
    }

    private fun passwordBounds(snapshot: Snapshot): List<Bounds> = snapshot.elements.filter(Element::password).map(Element::bounds)

    private companion object {
        const val KILOBYTE = 1024

        /** The largest picture returned; a full-size PNG of a busy screen is several times this. */
        const val MAX_IMAGE_BYTES = 4 * 1024 * KILOBYTE
    }

    @Serializable
    private data class CaptureInfo(
        val imageWidth: Int,
        val imageHeight: Int,
        val screenWidth: Int,
        val screenHeight: Int,
        val transform: Transform,
        val hash: String,
    )
}

private fun selectorSchema(extraProperties: String = "") =
    """{"type":"object","properties":{
    "text":{"type":"string"},
    "description":{"type":"string"},
    "resourceId":{"type":"string"},
    "role":{"type":"string","enum":[${Role.entries.joinToString(",") { "\"${it.name.lowercase()}\"" }}]}
    $extraProperties},"additionalProperties":false}"""

@Serializable
internal data class FindResult(
    val snapshotId: String,
    val matches: List<Element>,
)

internal data class Selector(
    val text: String?,
    val description: String?,
    val resourceId: String?,
    val role: Role?,
) {
    fun match(snapshot: Snapshot): List<Element> =
        snapshot.elements.filter { e ->
            // Text is what a person reads, and many tiles and icons (Quick Settings on Samsung) carry it only as their label.
            (text == null || listOfNotNull(e.text, e.description).any { it.contains(text, ignoreCase = true) }) &&
                (description == null || e.description?.contains(description, ignoreCase = true) == true) &&
                (resourceId == null || e.resourceId?.let { it == resourceId || it.endsWith("/$resourceId") } == true) &&
                (role == null || e.role == role)
        }

    override fun toString(): String =
        listOfNotNull(
            text?.let { "text \"$it\"" },
            description?.let { "description \"$it\"" },
            resourceId?.let { "resourceId $it" },
            role?.let { "role ${it.name.lowercase()}" },
        ).joinToString(", ")

    companion object {
        fun from(arguments: JsonObject): Selector {
            val selector =
                Selector(
                    text = arguments.string("text"),
                    description = arguments.string("description"),
                    resourceId = arguments.string("resourceId"),
                    role = arguments.string("role")?.let { Role.valueOf(it.uppercase()) },
                )
            if (selector.text == null && selector.description == null && selector.resourceId == null && selector.role == null) {
                invalid("Give at least one of text, description, resourceId or role")
            }
            return selector
        }
    }
}
