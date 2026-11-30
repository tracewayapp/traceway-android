package com.tracewayapp.traceway.wireframe

import com.tracewayapp.traceway.replay.ClipPictures

/**
 * Limit the raster data actually emitted in one independently playable clip. Each picture or
 * glyph has its own rrweb style node. Removing its rule exposes the normal layout placeholder.
 *
 * With [pictures], the clip also keeps to the session's image budget: a picture (not a glyph) that
 * the session has not uploaded yet is emitted only while it fits, and is noted there so that it is
 * counted when the clip is taken for upload. One that does not fit loses its rule on its own.
 */
internal class ClipImageBudget(private val pictures: ClipPictures? = null) {
    private var remaining = 128 * 1024
    private val included = ArrayList<MutableMap<String, String?>>()

    fun attributes(attributes: Map<String, String?>): Map<String, String?> {
        val css = attributes["_cssText"] ?: return attributes
        val first = rasterUrl.find(css) ?: return attributes
        val encoded = LinkedHashMap(attributes)
        if (remaining >= 0 && pictures != null) {
            val picture = if (css.startsWith(".im.")) pictureRule.find(css) else null
            if (picture != null && !pictures.take(picture.groupValues[1], encodedBytes(first.groupValues[1])) { encoded["_cssText"] = "" }) {
                // No room in the session's image budget: the placeholder, and none of the clip's own limit used.
                encoded["_cssText"] = ""
                return encoded
            }
        }
        if (remaining >= 0) {
            var match: MatchResult? = first
            while (match != null) {
                // Only the data URL characters count. CSS url(…) is outside the URL.
                remaining -= match.groups[1]!!.range.count()
                if (remaining < 0) break
                match = match.next()
            }
            if (remaining >= 0) {
                // Keep only the emitted attribute copies, never mutate the recorder's frames.
                included.add(encoded)
                return encoded
            }
            for (previous in included) previous["_cssText"] = ""
            included.clear()
            // Nothing of this clip leaves the device as a picture: it counts none.
            pictures?.clear()
        }
        encoded["_cssText"] = ""
        return encoded
    }

    private companion object {
        val rasterUrl = Regex("""url\((data:image/(?:jpeg|png);base64,[A-Za-z0-9+/=]*)\)""")

        /** The rule of a picture ([WireframeImages]): `.im.p<N>{…}`. A glyph's rule starts with `.ic.`. */
        val pictureRule = Regex("""^\.im\.(p\d+)\{""")

        /** The bytes a base64 data URL holds: what the picture took when it was encoded. */
        fun encodedBytes(dataUrl: String): Long {
            val data = dataUrl.length - dataUrl.indexOf(',') - 1
            val padding = if (dataUrl.endsWith("==")) 2 else if (dataUrl.endsWith("=")) 1 else 0
            return data / 4L * 3 - padding
        }
    }
}

/**
 * One node of the wireframe DOM: an element or a text node.
 *
 * Nodes are immutable. A capture reuses the previous frame's node when
 * nothing about it changed, so consecutive frames share their unchanged
 * subtrees: a frame costs memory only for what moved, and a diff skips
 * every subtree that is the same object in both frames.
 */
internal class VNode private constructor(
    /** The rrweb node id. The same view keeps its id from frame to frame. */
    val id: Int,
    /** Null for a text node. */
    val tag: String?,
    val text: String?,
    val attributes: Map<String, String>,
    val children: List<VNode>,
) {
    val isText: Boolean get() = tag == null

    /**
     * Whether this node shows the same as [other]: same tag, text and
     * attributes, and children that are the very same objects.
     */
    fun sameAs(other: VNode): Boolean {
        if (id != other.id || tag != other.tag || text != other.text) return false
        if (attributes.size != other.attributes.size) return false
        for ((key, value) in attributes) {
            if (other.attributes[key] != value) return false
        }
        if (children.size != other.children.size) return false
        for (i in children.indices) {
            if (children[i] !== other.children[i]) return false
        }
        return true
    }

    /**
     * The node in rrweb's serialized form. A full snapshot nests the whole
     * subtree; a mutation adds every node on its own, so it leaves the
     * children out.
     */
    fun serialize(withChildren: Boolean = true, images: ClipImageBudget? = null): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>(8)
        if (isText) {
            out["type"] = 3
            out["textContent"] = text
            out["id"] = id
            return out
        }
        out["type"] = 2
        out["tagName"] = tag
        out["attributes"] = images?.attributes(attributes) ?: attributes
        out["childNodes"] = if (withChildren) children.map { it.serialize(images = images) } else emptyList<Any?>()
        out["id"] = id
        return out
    }

    override fun toString(): String = if (isText) "#$id\"$text\"" else "#$id<$tag $attributes>$children"

    companion object {
        fun element(id: Int, tag: String, attributes: Map<String, String>, children: List<VNode>): VNode =
            VNode(id, tag, null, attributes, children)

        fun text(id: Int, text: String): VNode = VNode(id, null, text, emptyMap(), emptyList())
    }
}

/** One captured screen: the wireframe DOM of what the app's windows drew. */
internal class WireframeFrame(
    /**
     * The element holding the screen ([screenNodeId]); null while nothing is
     * on screen (the app is in the background, the recorder stopped).
     */
    val screen: VNode?,
    /** Size of the screen in dp. */
    val width: Float,
    val height: Float,
    val timestampMs: Long,
    /** The screen on top when the frame was taken, the replay's address. */
    val href: String? = null,
) {
    /**
     * When the recorder kept the frame, on the clock of [timestampMs]: a moment after it, since a frame is read on
     * the main thread and kept from the capture thread. Set by the recorder, under its lock.
     */
    @JvmField
    var keptAtMs: Long = timestampMs

    fun sameSize(other: WireframeFrame): Boolean = width == other.width && height == other.height
}

/** Ids of the document skeleton around the captured screen. */
internal const val documentNodeId = 1
private const val doctypeNodeId = 2
private const val htmlNodeId = 3
private const val headNodeId = 4
private const val charsetNodeId = 5
private const val styleNodeId = 6
private const val bodyNodeId = 7

/** The element that holds the screen; every captured node is inside it. */
internal const val screenNodeId = 8

/**
 * Fixed ids of nodes the recorder draws itself (below the first captured
 * id), the same on every platform: the screen shown while the app is in the
 * background, and the keyboard box.
 */
internal const val awayScreenTextBoxId = 9
internal const val awayScreenTextId = 10
internal const val keyboardNodeId = 12
internal const val keyboardLabelBoxId = 13
internal const val keyboardLabelTextId = 14

/** The first id handed to a captured node. */
internal const val firstCapturedNodeId = 16

/** The rrweb document of a full snapshot, with [screen] inside its body. */
internal fun serializeDocument(screen: VNode, images: ClipImageBudget? = null): Map<String, Any?> = linkedMapOf(
    "type" to 0,
    "id" to documentNodeId,
    "childNodes" to listOf(
        linkedMapOf(
            "type" to 1,
            "name" to "html",
            "publicId" to "",
            "systemId" to "",
            "id" to doctypeNodeId,
        ),
        linkedMapOf(
            "type" to 2,
            "tagName" to "html",
            "attributes" to emptyMap<String, String>(),
            "id" to htmlNodeId,
            "childNodes" to listOf(
                linkedMapOf(
                    "type" to 2,
                    "tagName" to "head",
                    "attributes" to emptyMap<String, String>(),
                    "id" to headNodeId,
                    "childNodes" to listOf(
                        linkedMapOf(
                            "type" to 2,
                            "tagName" to "meta",
                            "attributes" to mapOf("charset" to "utf-8"),
                            "childNodes" to emptyList<Any?>(),
                            "id" to charsetNodeId,
                        ),
                        linkedMapOf(
                            "type" to 2,
                            "tagName" to "style",
                            "attributes" to mapOf("_cssText" to wireframeCss),
                            "childNodes" to emptyList<Any?>(),
                            "id" to styleNodeId,
                        ),
                    ),
                ),
                linkedMapOf(
                    "type" to 2,
                    "tagName" to "body",
                    "attributes" to emptyMap<String, String>(),
                    "id" to bodyNodeId,
                    "childNodes" to listOf(screen.serialize(images = images)),
                ),
            ),
        ),
    ),
)
