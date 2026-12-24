package app.pocketpilot.capability.api.screen

/** A [Snapshot] plus, for each element ID, the index of the [RawNode] it came from. */
data class BuiltSnapshot(
    val snapshot: Snapshot,
    val sources: Map<String, Int>,
)

/**
 * Turns a raw UI tree into the compact snapshot format of spec section 6: invisible nodes are dropped,
 * empty containers are collapsed, long lists keep their first and last items, and the result is cut
 * at the element limit. Shared by every READ_UI backend so all of them produce the same format.
 */
object SnapshotBuilder {
    const val LONG_LIST = 20
    const val LIST_HEAD = 10
    const val LIST_TAIL = 5

    /** System bars are at most this share of the screen's height; a heads-up notification is taller. */
    private const val SYSTEM_BAR_PERCENT = 6

    /** Shorter hidden texts, such as "OK", would remove unrelated nodes. */
    private const val MIN_HIDDEN_TEXT = 4

    fun build(
        id: String,
        packageName: String?,
        screen: ScreenSize,
        nodes: List<RawNode>,
        options: SnapshotOptions = SnapshotOptions(),
        /** Apps whose nodes are left out, with their whole subtree; see [ScreenPrivacy]. */
        hidePackage: (String) -> Boolean = { false },
        /** Nodes showing any of these texts are left out; see [ScreenPrivacy.hiddenTexts]. */
        hiddenTexts: Set<String> = emptySet(),
    ): BuiltSnapshot {
        val secrets = secretsOf(hiddenTexts)
        val hidden = mutableListOf<Bounds>()

        fun RawNode.private(): Boolean = isPrivate(this, hidePackage, secrets)

        val children = Array(nodes.size) { mutableListOf<Int>() }
        val roots = mutableListOf<Int>()
        nodes.forEachIndexed { index, node ->
            val parent = node.parent
            if (parent == null || parent !in nodes.indices || parent >= index) roots += index else children[parent] += index
        }

        fun shape(
            index: Int,
            parentRole: Role?,
        ): List<Shaped> {
            val node = nodes[index]
            if (node.private()) {
                if (!node.bounds.isEmpty) hidden += node.bounds
                return emptyList()
            }
            if (node.dropped(packageName, screen, options)) return emptyList()
            val isRoot = node.isRoot
            val role = roleOf(node, isRoot, parentRole)
            val kids = children[index].flatMap { shape(it, role) }
            val meaningful =
                isRoot || !node.text.isNullOrBlank() || !node.description.isNullOrBlank() || node.actionable || role == Role.LIST
            // Spec section 6: containers with no text and a single child are collapsed; empty ones vanish.
            if (!meaningful && kids.size <= 1) return kids
            if (role == Role.LIST && kids.size > LONG_LIST) {
                val kept = kids.take(LIST_HEAD) + kids.takeLast(LIST_TAIL)
                return listOf(Shaped(index, node, role, kept, omitted = kids.size - kept.size))
            }
            return listOf(Shaped(index, node, role, kids))
        }

        val shaped = roots.flatMap { shape(it, null) }

        val elements = mutableListOf<Element>()
        val sources = mutableMapOf<String, Int>()
        var truncated = false

        fun emit(
            item: Shaped,
            parentId: String?,
        ) {
            if (elements.size >= options.maxElements) {
                truncated = true
                return
            }
            val elementId = "e${elements.size + 1}"
            elements += item.toElement(elementId, parentId)
            sources[elementId] = item.index
            item.children.forEach { emit(it, elementId) }
        }
        shaped.forEach { emit(it, null) }

        return BuiltSnapshot(
            snapshot = Snapshot(id, packageName, screen, elements, truncated, hidden),
            sources = sources,
        )
    }

    /**
     * True when [build] leaves out [node] together with everything under it, whatever its children are, so a
     * backend need not read them. The node itself is still listed: a private node adds its bounds to
     * [Snapshot.hidden]. Takes the same arguments as [build], with [secrets] from [secretsOf].
     */
    fun skipsChildren(
        node: RawNode,
        packageName: String?,
        screen: ScreenSize,
        options: SnapshotOptions,
        hidePackage: (String) -> Boolean = { false },
        secrets: List<String> = emptyList(),
    ): Boolean = isPrivate(node, hidePackage, secrets) || node.dropped(packageName, screen, options)

    /** The hidden texts long enough to match on. Computed once per snapshot or search, then passed around. */
    fun secretsOf(hiddenTexts: Set<String>): List<String> = hiddenTexts.filter { it.length >= MIN_HIDDEN_TEXT }

    /** True when [build] leaves [node] out for privacy: its app is hidden or it shows one of [secrets]. */
    fun isPrivate(
        node: RawNode,
        hidePackage: (String) -> Boolean,
        secrets: List<String>,
    ): Boolean =
        node.packageName?.let(hidePackage) == true ||
            secrets.any { secret -> node.text?.contains(secret) == true || node.description?.contains(secret) == true }

    private val RawNode.isRoot: Boolean get() = windowTitle != null || parent == null

    /** Left out with its subtree for the options alone: another app's node, a system bar, or an invisible node. */
    private fun RawNode.dropped(
        frontPackage: String?,
        screen: ScreenSize,
        options: SnapshotOptions,
    ): Boolean {
        if (options.appOnly && packageName != null && packageName != frontPackage) return true
        if (isRoot) return !options.includeSystemBars && isSystemBar(screen, frontPackage)
        return !options.includeInvisible && (!visible || bounds.isEmpty)
    }

    private class Shaped(
        val index: Int,
        val node: RawNode,
        val role: Role,
        val children: List<Shaped>,
        val omitted: Int? = null,
    )

    private fun Shaped.toElement(
        id: String,
        parentId: String?,
    ): Element =
        Element(
            id = id,
            parent = parentId,
            role = role,
            text = if (node.password) null else (node.text?.takeIf(String::isNotBlank) ?: node.windowTitle),
            // A password field's description can hold the value itself, so it is left out too.
            description = if (node.password) null else node.description?.takeIf(String::isNotBlank),
            resourceId = node.resourceId?.takeIf(String::isNotBlank),
            bounds = node.bounds,
            clickable = node.clickable,
            longClickable = node.longClickable,
            editable = node.editable,
            scrollable = node.scrollable,
            checked = if (node.checkable) node.checked else null,
            selected = node.selected,
            focused = node.focused,
            disabled = !node.enabled,
            password = node.password,
            omitted = omitted,
        )

    /**
     * A thin window along the top or bottom edge that is not the app in front: the status bar, the
     * navigation bar or a taskbar. Heads-up notifications and the shade are taller and stay.
     */
    private fun RawNode.isSystemBar(
        screen: ScreenSize,
        frontPackage: String?,
    ): Boolean {
        if (screen.height <= 0 || (frontPackage != null && packageName == frontPackage)) return false
        val thin = bounds.height <= screen.height * SYSTEM_BAR_PERCENT / 100
        return thin && (bounds.top <= 0 || bounds.bottom >= screen.height)
    }

    private val RawNode.actionable: Boolean
        get() = clickable || longClickable || editable || scrollable || checkable

    internal fun roleOf(
        node: RawNode,
        isRoot: Boolean,
        parentRole: Role?,
    ): Role {
        if (isRoot && node.windowTitle != null) return Role.WINDOW
        val name =
            node.className
                .orEmpty()
                .substringAfterLast('.')
                .substringAfterLast('$')
        return when {
            node.editable || name.contains("EditText") -> Role.TEXTFIELD
            name.contains("Switch") || name.contains("ToggleButton") -> Role.SWITCH
            name.contains("CheckBox") || name.contains("RadioButton") || node.checkable -> Role.CHECKBOX
            name.contains("WebView") -> Role.WEBVIEW
            name == "Tab" || name.endsWith("TabView") -> Role.TAB
            name.endsWith("Button") -> Role.BUTTON
            LIST_CLASSES.any(name::endsWith) || node.scrollable -> Role.LIST
            parentRole == Role.LIST -> Role.LISTITEM
            name.endsWith("ImageView") -> if (node.clickable) Role.BUTTON else Role.IMAGE
            name.endsWith("TextView") -> if (node.clickable) Role.BUTTON else Role.TEXT
            node.clickable -> Role.BUTTON
            else -> Role.CONTAINER
        }
    }

    private val LIST_CLASSES = listOf("RecyclerView", "ListView", "GridView", "ScrollView", "ViewPager", "ViewPager2")
}
