package app.pocketpilot.capability.api.screen

import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SnapshotBuilderTest {
    private val screen = ScreenSize(1080, 2400)
    private val full = Bounds(0, 0, 1080, 2400)

    private fun build(
        nodes: List<RawNode>,
        options: SnapshotOptions = SnapshotOptions(),
    ) = SnapshotBuilder.build("s1", "com.android.settings", screen, nodes, options)

    @Test
    fun `status and navigation bars are left out unless asked for, heads-up notifications stay`() {
        val nodes =
            listOf(
                RawNode(parent = null, bounds = Bounds(0, 0, 1080, 94), windowTitle = "status", packageName = "com.android.systemui"),
                RawNode(parent = null, bounds = Bounds(0, 0, 1080, 300), windowTitle = "heads-up", packageName = "com.android.systemui"),
                RawNode(parent = null, bounds = Bounds(0, 2293, 1080, 2400), windowTitle = "nav", packageName = "com.android.systemui"),
                RawNode(parent = null, bounds = full, windowTitle = "Settings", packageName = "com.android.settings"),
            )
        val titles = { options: SnapshotOptions -> build(nodes, options).snapshot.elements.mapNotNull(Element::text) }
        assertEquals(listOf("heads-up", "Settings"), titles(SnapshotOptions()))
        assertEquals(listOf("status", "heads-up", "nav", "Settings"), titles(SnapshotOptions(includeSystemBars = true)))
    }

    @Test
    fun `private apps and their notification text are left out and their areas reported`() {
        val bankPane = Bounds(0, 1200, 1080, 2400)
        val row = Bounds(0, 100, 1080, 200)
        val nodes =
            listOf(
                RawNode(
                    parent = null,
                    bounds = Bounds(0, 0, 1080, 1200),
                    windowTitle = "Notification shade",
                    packageName = "com.android.systemui",
                ),
                RawNode(parent = 0, className = "android.widget.TextView", text = "Your code is 123456", bounds = row),
                RawNode(parent = 0, className = "android.widget.TextView", text = "Lunch at noon?", bounds = Bounds(0, 200, 1080, 300)),
                RawNode(parent = null, bounds = bankPane, windowTitle = "TD", packageName = "com.td"),
                RawNode(parent = 3, className = "android.widget.TextView", text = "Balance", bounds = bankPane, packageName = "com.td"),
            )
        val snapshot =
            SnapshotBuilder
                .build(
                    "s1",
                    "com.android.systemui",
                    screen,
                    nodes,
                    hidePackage = { it == "com.td" },
                    hiddenTexts = setOf("Your code is 123456"),
                ).snapshot
        val texts = snapshot.elements.mapNotNull(Element::text)
        assertTrue("Lunch at noon?" in texts)
        assertFalse(texts.any { "123456" in it || it == "Balance" || it == "TD" }, texts.toString())
        assertEquals(listOf(row, bankPane), snapshot.hidden)
        val json = Json.encodeToString(Snapshot.serializer(), snapshot)
        assertFalse(json.contains("hidden"), json)
    }

    @Test
    fun `app only keeps the app in front and leaves out overlays drawn by other apps`() {
        val nodes =
            listOf(
                RawNode(parent = null, bounds = full, windowTitle = "Settings", packageName = "com.android.settings"),
                RawNode(
                    parent = 0,
                    className = "android.widget.TextView",
                    text = "Wi-Fi",
                    bounds = full,
                    packageName = "com.android.settings",
                ),
                RawNode(
                    parent = null,
                    bounds = Bounds(900, 1200, 1080, 1400),
                    windowTitle = "com.arlosoft.macrodroid",
                    packageName = "com.arlosoft.macrodroid",
                ),
                RawNode(
                    parent = 2,
                    className = "android.widget.TextView",
                    text = "Screenshot",
                    bounds = Bounds(900, 1200, 1080, 1400),
                    packageName = "com.arlosoft.macrodroid",
                ),
            )
        val texts = { options: SnapshotOptions -> build(nodes, options).snapshot.elements.mapNotNull(Element::text) }
        assertEquals(listOf("Settings", "Wi-Fi", "com.arlosoft.macrodroid", "Screenshot"), texts(SnapshotOptions()))
        assertEquals(listOf("Settings", "Wi-Fi"), texts(SnapshotOptions(appOnly = true)))
    }

    @Test
    fun `a settings row keeps its clickable container and texts and drops layout wrappers`() {
        val nodes =
            listOf(
                RawNode(parent = null, className = "android.widget.FrameLayout", bounds = full, windowTitle = "Settings"),
                RawNode(parent = 0, className = "android.widget.LinearLayout", bounds = full),
                RawNode(parent = 1, className = "androidx.recyclerview.widget.RecyclerView", bounds = full, scrollable = true),
                RawNode(parent = 2, className = "android.widget.LinearLayout", bounds = Bounds(0, 200, 1080, 350), clickable = true),
                RawNode(parent = 3, className = "android.widget.RelativeLayout", bounds = Bounds(40, 210, 900, 340)),
                RawNode(parent = 4, className = "android.widget.TextView", text = "Display", bounds = Bounds(40, 210, 400, 260)),
                RawNode(
                    parent = 3,
                    className = "android.widget.Switch",
                    bounds = Bounds(950, 250, 1040, 300),
                    checkable = true,
                    checked = false,
                ),
            )
        val snapshot = build(nodes).snapshot
        assertEquals(listOf(Role.WINDOW, Role.LIST, Role.LISTITEM, Role.TEXT, Role.SWITCH), snapshot.elements.map(Element::role))
        val row = snapshot.elements[2]
        assertTrue(row.clickable)
        assertEquals(row.id, snapshot.elements[3].parent, "the text hangs off the row once the wrapper is collapsed")
        assertEquals(false, snapshot.elements[4].checked)
        assertEquals("Settings", snapshot.elements[0].text)
    }

    @Test
    fun `invisible nodes are dropped unless asked for`() {
        val nodes =
            listOf(
                RawNode(parent = null, bounds = full, windowTitle = "App"),
                RawNode(parent = 0, className = "android.widget.TextView", text = "Shown", bounds = Bounds(0, 0, 100, 50)),
                RawNode(
                    parent = 0,
                    className = "android.widget.TextView",
                    text = "Hidden",
                    bounds = Bounds(0, 0, 100, 50),
                    visible = false,
                ),
            )
        assertEquals(listOf("App", "Shown"), build(nodes).snapshot.elements.map { it.text })
        assertEquals(3, build(nodes, SnapshotOptions(includeInvisible = true)).snapshot.elements.size)
    }

    @Test
    fun `password text is never exposed`() {
        val nodes =
            listOf(
                RawNode(parent = null, bounds = full, windowTitle = "Login"),
                RawNode(
                    parent = 0,
                    className = "android.widget.EditText",
                    text = "hunter2",
                    bounds = Bounds(0, 0, 500, 100),
                    editable = true,
                    password = true,
                ),
            )
        val field = build(nodes).snapshot.elements[1]
        assertNull(field.text)
        assertTrue(field.password)
        assertFalse(Json.encodeToString(Snapshot.serializer(), build(nodes).snapshot).contains("hunter2"))
    }

    @Test
    fun `long lists keep the first ten and last five items`() {
        val nodes = mutableListOf(RawNode(parent = null, bounds = full, windowTitle = "List"))
        nodes += RawNode(parent = 0, className = "android.widget.ListView", bounds = full, scrollable = true)
        repeat(30) {
            nodes +=
                RawNode(
                    parent = 1,
                    className = "android.widget.TextView",
                    text = "Item $it",
                    bounds = Bounds(0, it * 10, 1080, it * 10 + 10),
                )
        }
        val elements = build(nodes).snapshot.elements
        val list = elements[1]
        assertEquals(15, list.omitted)
        val items = elements.drop(2).map { it.text }
        assertEquals((0..9).map { "Item $it" } + (25..29).map { "Item $it" }, items)
        assertTrue(elements.drop(2).all { it.role == Role.LISTITEM })
    }

    @Test
    fun `the element limit truncates and maps IDs back to raw nodes`() {
        val nodes = mutableListOf(RawNode(parent = null, bounds = full, windowTitle = "Many"))
        repeat(10) {
            nodes +=
                RawNode(
                    parent = 0,
                    className = "android.widget.Button",
                    text = "B$it",
                    bounds = Bounds(0, it * 10, 100, it * 10 + 10),
                    clickable = true,
                )
        }
        val built = build(nodes, SnapshotOptions(maxElements = 4))
        assertTrue(built.snapshot.truncated)
        assertEquals(4, built.snapshot.elements.size)
        assertEquals(3, built.sources.getValue("e4"))
    }

    @Test
    fun `a reader that skips the children skipsChildren names gets the same snapshot`() {
        val hidePackage = { pkg: String -> pkg == "com.td" }
        val secrets = setOf("Your code is 123456")
        val nodes =
            listOf(
                RawNode(parent = null, bounds = Bounds(0, 0, 1080, 94), windowTitle = "status", packageName = "com.android.systemui"),
                RawNode(parent = 0, className = "android.widget.TextView", text = "12:00", bounds = Bounds(0, 0, 100, 94)),
                RawNode(parent = null, bounds = Bounds(0, 0, 1080, 1200), windowTitle = "TD", packageName = "com.td"),
                RawNode(parent = 2, className = "android.widget.TextView", text = "Balance", bounds = Bounds(0, 0, 1080, 100)),
                RawNode(parent = null, bounds = full, windowTitle = "Settings", packageName = "com.android.settings"),
                RawNode(parent = 4, className = "android.widget.FrameLayout", visible = false, bounds = Bounds(0, 0, 1080, 500)),
                RawNode(parent = 5, className = "android.widget.Button", text = "Hidden", clickable = true, bounds = Bounds(0, 0, 10, 10)),
                RawNode(
                    parent = 4,
                    className = "android.widget.TextView",
                    text = "Your code is 123456",
                    bounds = Bounds(0, 600, 1080, 700),
                ),
                RawNode(parent = 7, className = "android.widget.TextView", text = "Inner", bounds = Bounds(0, 600, 1080, 650)),
                RawNode(parent = 4, className = "android.widget.TextView", text = "Wi-Fi", bounds = Bounds(0, 800, 1080, 900)),
                RawNode(parent = null, bounds = Bounds(800, 800, 1000, 1000), windowTitle = "bubble", packageName = "com.chat"),
                RawNode(parent = 10, className = "android.widget.TextView", text = "Hi", bounds = Bounds(800, 800, 1000, 900)),
            )
        val optionSets =
            listOf(
                SnapshotOptions(),
                SnapshotOptions(appOnly = true),
                SnapshotOptions(includeInvisible = true, includeSystemBars = true),
            )
        for (options in optionSets) {
            // As a backend walks: each node is listed, but the children of a skipped one are never read.
            val pruned = mutableListOf<RawNode>()
            val newIndex = HashMap<Int, Int>()
            val skipped = HashSet<Int>()
            nodes.forEachIndexed { index, node ->
                val parent = node.parent
                if (parent != null && (parent in skipped || parent !in newIndex)) {
                    skipped += index
                    return@forEachIndexed
                }
                val listed = node.copy(parent = parent?.let(newIndex::getValue))
                newIndex[index] = pruned.size
                pruned += listed
                if (SnapshotBuilder.skipsChildren(
                        listed,
                        "com.android.settings",
                        screen,
                        options,
                        hidePackage,
                        SnapshotBuilder.secretsOf(secrets),
                    )
                ) {
                    skipped +=
                        index
                }
            }
            assertTrue(pruned.size < nodes.size)
            val whole = SnapshotBuilder.build("s1", "com.android.settings", screen, nodes, options, hidePackage, secrets).snapshot
            val walked = SnapshotBuilder.build("s1", "com.android.settings", screen, pruned, options, hidePackage, secrets).snapshot
            assertEquals(whole, walked, options.toString())
        }
    }

    @Test
    fun `bounds serialize as a four number array`() {
        val json = Json.encodeToString(Bounds.serializer(), Bounds(1, 2, 3, 4))
        assertEquals("[1,2,3,4]", json)
        assertEquals(Bounds(1, 2, 3, 4), Json.decodeFromString(Bounds.serializer(), json))
    }
}
