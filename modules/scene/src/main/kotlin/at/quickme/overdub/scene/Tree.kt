package at.quickme.overdub.scene

import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.AnnotatedString
import kotlinx.serialization.json.*

internal class Unreadable(val code: String) : Exception(code)

/**
 * Snapshot the merged tree on the rendering thread. Never transfer callbacks or editable values.
 */
internal class Tree(owners: Collection<SemanticsOwner>) {
    private val handles = mutableListOf<SemanticsNode>()
    private val records = mutableListOf<JsonObject>()
    val nodes: JsonArray

    init {
        // A parent may clear child semantics while leaving a password visible in the image.
        var inspected = 0
        fun checkCapture(node: SemanticsNode, depth: Int) {
            if (depth > 100 || ++inspected > 2000) throw Unreadable("incomplete_tree")
            if (SemanticsProperties.Password in node.config) throw Unreadable("sensitive")
            for (child in node.children) checkCapture(child, depth + 1)
        }
        for (owner in owners) checkCapture(owner.unmergedRootSemanticsNode, 0)
        for (owner in owners) visit(owner.rootSemanticsNode, null, 0)
        if (handles.isEmpty()) throw Unreadable("incomplete_tree")
        nodes = JsonArray(records)
    }

    private fun visit(node: SemanticsNode, parent: Int?, depth: Int) {
        if (depth > 100 || handles.size >= 2000) throw Unreadable("incomplete_tree")
        val c = node.config
        val id = handles.size
        handles.add(node)
        val label =
            c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                ?: c.getOrNull(SemanticsProperties.Text)?.joinToString()
        records += buildJsonObject {
            put("node", id)
            put("identity", node.id)
            put("parent", parent)
            put("tag", c.getOrNull(SemanticsProperties.TestTag)?.take(128))
            put("role", c.getOrNull(SemanticsProperties.Role)?.toString())
            put("label", label?.take(512))
            put("enabled", SemanticsProperties.Disabled !in c)
            val bounds = node.boundsInRoot
            put(
                "bounds",
                JsonArray(
                    listOf(bounds.left, bounds.top, bounds.right, bounds.bottom)
                        .map(::JsonPrimitive)
                ),
            )
            put(
                "actions",
                buildJsonArray {
                    if (SemanticsActions.OnClick in c) add("press")
                    if (SemanticsActions.SetText in c) add("set-text")
                    if (SemanticsActions.ScrollBy in c) add("scroll")
                },
            )
        }
        for (child in node.children) visit(child, id, depth + 1)
    }

    fun perform(request: JsonObject): String? {
        val tag = request.str("tag")
        if (tag != null && request.str("node") != null) return "ambiguous_target"
        val target =
            if (tag != null) {
                val matches = handles.filter {
                    it.config.getOrNull(SemanticsProperties.TestTag) == tag
                }
                if (matches.size > 1) return "ambiguous_target"
                matches.singleOrNull()
            } else request.str("node")?.toIntOrNull()?.let(handles::getOrNull)
        val c = target?.config ?: return "missing_node"
        if (SemanticsProperties.Disabled in c) return "disabled"
        val accepted =
            when (request.str("op")) {
                "press" -> c.getOrNull(SemanticsActions.OnClick)?.action?.invoke()
                "set-text" ->
                    c.getOrNull(SemanticsActions.SetText)
                        ?.action
                        ?.invoke(AnnotatedString(requireNotNull(request.str("text"))))
                "scroll" -> {
                    val dx = request.str("dx")?.toFloat() ?: 0f
                    val dy = request.str("dy")?.toFloat() ?: 0f
                    require(dx.isFinite() && dy.isFinite() && (dx != 0f || dy != 0f))
                    c.getOrNull(SemanticsActions.ScrollBy)?.action?.invoke(dx, dy)
                }
                else -> null
            }
        return when (accepted) {
            true -> null
            false -> "rejected"
            null -> "unsupported"
        }
    }
}

internal class Capture(
    private val frame: Long,
    private val generation: String,
    private val tree: Tree,
    private val image: String?,
) {
    fun act(request: JsonObject): String? {
        val snapshot = request.str("snapshot")
        if ((snapshot != null || request.str("tag") == null) && snapshot != generation)
            return "stale_snapshot"
        return tree.perform(request)
    }

    fun json(before: Capture? = null) = buildJsonObject {
        put("frame", frame)
        put("snapshot", generation)
        put("capturedAt", System.currentTimeMillis())
        put("nodes", tree.nodes)
        if (image != null) put("image", image)
        if (before != null) {
            val old = before.tree.nodes
            put(
                "changed",
                JsonArray(
                    tree.nodes
                        .filterIndexed { i, n -> old.getOrNull(i) != n }
                        .map { it.jsonObject.getValue("node") }
                ),
            )
            put("removed", JsonArray((tree.nodes.size until old.size).map(::JsonPrimitive)))
        }
    }
}
