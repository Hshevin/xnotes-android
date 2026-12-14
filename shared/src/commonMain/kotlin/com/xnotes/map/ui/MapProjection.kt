package com.xnotes.map.ui

import com.xnotes.core.geometry.Affine
import com.xnotes.core.geometry.Pt
import com.xnotes.core.geometry.Rect
import com.xnotes.core.infinite.InkPass
import com.xnotes.core.infinite.ItemMesher
import com.xnotes.core.infinite.MeshPart
import com.xnotes.core.infinite.ShapeTessellator
import com.xnotes.core.model.CanvasItem
import com.xnotes.core.model.ConnectorEnd
import com.xnotes.core.model.ConnectorItem
import com.xnotes.core.model.FixedGeometry
import com.xnotes.core.model.GeometrySnapshot
import com.xnotes.core.model.Rgba
import com.xnotes.core.model.Routing
import com.xnotes.core.model.ShapeItem
import com.xnotes.core.model.ShapeLabel
import com.xnotes.core.model.TextStyle
import com.xnotes.core.pal.Renderer
import com.xnotes.core.pal.TextMeasurer
import com.xnotes.core.vector.VectorContour
import com.xnotes.core.shapes.Axis
import com.xnotes.core.shapes.Elbow
import com.xnotes.core.shapes.Head
import com.xnotes.core.shapes.ShapeKind
import com.xnotes.map.GrowSide
import com.xnotes.map.MapLayoutResult
import com.xnotes.map.MapNode
import com.xnotes.map.MapState
import com.xnotes.map.NodeFrame
import com.xnotes.map.NodeId
import com.xnotes.map.NodeMetrics
import com.xnotes.map.NodeShape
import com.xnotes.map.Relation
import com.xnotes.map.RelationArrow
import com.xnotes.map.RelationId
import com.xnotes.map.TreeEdge
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

sealed class MapPart : CanvasItem {
    override var layerId: String? = null
    override val resizable: Boolean get() = false
    override var locked: Boolean
        get() = true
        set(_) {}
    // Pieces and meshes stay local. Hit testing, culling and the canvas index use world bounds.
    var origin = Pt.ZERO
        private set
    var localBounds = Rect(0.0, 0.0, 0.0, 0.0)
        private set
    private var box = localBounds
    internal var pieces: List<MapPiece> = emptyList()

    internal fun place(at: Pt, bounds: Rect = localBounds) {
        origin = at
        localBounds = bounds
        box = bounds.translate(at.x, at.y)
    }

    override fun paint(r: Renderer) = paint(r, null)

    fun paint(r: Renderer, drawItem: ((CanvasItem) -> Unit)?) {
        r.save()
        r.translate(origin.x, origin.y)
        for (p in pieces) if (drawItem != null && p is MapPiece.Item) drawItem(p.item) else p.paint(r)
        r.restore()
    }
    override fun bounds(): Rect = box
    override fun translate(dx: Double, dy: Double) {}
    override fun contains(p: Pt): Boolean = box.contains(p)
    override fun centroid(): Pt = box.center
    override fun intersectsCircle(cx: Double, cy: Double, radius: Double): Boolean = false
    override fun snapshotGeometry(): GeometrySnapshot = FixedGeometry
    override fun restoreGeometry(snap: GeometrySnapshot) {}
    override fun applyTransform(t: Affine) {}
}

class MapNodePart(val id: NodeId) : MapPart() { override val kind: String get() = "map_node" }
class MapEdgePart(val child: NodeId) : MapPart() { override val kind: String get() = "map_edge" }
class MapRelationPart(val id: RelationId) : MapPart() { override val kind: String get() = "map_relation" }

sealed interface MapPiece {
    fun mesh(): List<MeshPart>
    fun paint(r: Renderer)

    class Item(val item: CanvasItem) : MapPiece {
        override fun mesh(): List<MeshPart> = ItemMesher.mesh(item)?.parts.orEmpty()
        override fun paint(r: Renderer) = item.paint(r)
    }

    class Glyphs(val contours: List<VectorContour>, val color: Rgba, val dx: Double, val dy: Double) : MapPiece {
        override fun mesh(): List<MeshPart> =
            listOfNotNull(ShapeTessellator.textPart(contours, color) { Pt(dx + it.x, dy + it.y) })
        override fun paint(r: Renderer) {
            if (contours.isEmpty()) return
            r.save(); r.translate(dx, dy); r.fillPath(contours, color); r.restore()
        }
    }

    class Fill(val rect: Rect, val color: Rgba) : MapPiece {
        override fun mesh(): List<MeshPart> {
            val b = com.xnotes.core.infinite.MeshBuilder(4, 6)
            b.rect(rect.left, rect.top, rect.w, rect.h)
            return listOf(MeshPart(b.build(), color, if (color.a == 255) InkPass.OPAQUE else InkPass.TRANSLUCENT))
        }
        override fun paint(r: Renderer) = r.fillRect(rect, color)
    }
}

interface MapSceneSink {
    val wantsMeshes: Boolean get() = true
    fun batch(block: () -> Unit) = block()
    fun upsert(item: MapPart, parts: List<MeshPart>)
    fun move(item: MapPart) {}
    fun remove(item: MapPart)
}

class MapProjection(private val titles: MapTitles, private val labels: TextMeasurer, private val metrics: NodeMetrics) {

    private data class NodeLook(
        val node: MapNode, val rect: Rect, val root: Boolean, val hidden: Int, val side: GrowSide,
        val titleShown: Boolean, val night: Boolean,
    )

    private data class EdgeLook(val edge: TreeEdge, val color: Rgba, val width: Double, val kind: Routing)
    private data class RelationLook(val relation: Relation, val from: Rect, val to: Rect)

    private val nodes = LinkedHashMap<NodeId, Pair<MapNodePart, NodeLook>>()
    private val edges = LinkedHashMap<NodeId, Pair<MapEdgePart, EdgeLook>>()
    private val relations = LinkedHashMap<RelationId, Pair<MapRelationPart, RelationLook>>()

    private val chips = HashMap<NodeId, List<Pair<Rect, String?>>>()

    var items: List<MapPart> = emptyList()
        private set

    fun node(id: NodeId): MapNodePart? = nodes[id]?.first

    fun update(
        state: MapState,
        layout: MapLayoutResult,
        sink: MapSceneSink,
        untitled: NodeId? = null,
        night: Boolean = false,
        layerFor: (String?) -> String? = { it },
    ): Boolean {
        var changed = false
        var restack = false

        fun reuse(part: MapPart, at: Pt, nextLayer: String?, sameGeometry: Boolean): Boolean {
            if (part.layerId != nextLayer) {
                part.layerId = nextLayer
                restack = true
                return false
            }
            if (!sameGeometry) return false
            if (part.origin != at) {
                part.place(at)
                sink.move(part)
                changed = true
            }
            return true
        }

        // Layout visits parents first. Inherit their resolved layer instead of walking to the root per node.
        for ((id, placement) in layout.placements) {
            val node = state.nodes[id] ?: continue
            val at = placement.rect.topLeft
            val look = NodeLook(
                node, placement.rect.copy(x = 0.0, y = 0.0), id !in state.parent, layout.hiddenCount[id] ?: 0, placement.side,
                id != untitled, night,
            )
            val old = nodes[id]
            val part = old?.first ?: MapNodePart(id)
            val parent = state.parent[id]
            val layer = if (parent == null) layerFor(state.layers[id]) else nodes.getValue(parent).first.layerId
            if (reuse(part, at, layer, old?.second == look)) continue
            val (pieces, bounds) = nodePieces(look)
            part.place(at, bounds)
            part.pieces = pieces
            nodes[id] = part to look
            sink.upsert(part, if (sink.wantsMeshes) pieces.flatMap { it.mesh() } else emptyList())
            changed = true
        }
        for (id in nodes.keys.filter { it !in layout.placements || it !in state.nodes }) {
            chips.remove(id)
            sink.remove(nodes.remove(id)!!.first)
            changed = true
        }

        // Tree edges, keyed by the child.
        val seenEdges = HashSet<NodeId>()
        for (edge in layout.edges) {
            val child = state.nodes[edge.child] ?: continue
            seenEdges += edge.child
            val routing = if (edge.side == GrowSide.RIGHT || edge.side == GrowSide.LEFT) Routing.CURVED else Routing.ROUNDED
            val old = edges[edge.child]
            val local = edge.copy(from = Pt.ZERO, to = relative(edge.to, edge.from, old?.second?.edge?.to))
            val look = EdgeLook(local, child.style.border, EDGE_WIDTH, routing)
            val part = old?.first ?: MapEdgePart(edge.child)
            if (reuse(part, edge.from, nodes.getValue(edge.child).first.layerId, old?.second == look)) continue
            updateLine(part, edge.from, edgeItem(look), sink)
            edges[edge.child] = part to look
            changed = true
        }
        for (id in edges.keys.filter { it !in seenEdges }) {
            sink.remove(edges.remove(id)!!.first)
            changed = true
        }

        // Relation lines, shown only while both ends are.
        val seenRelations = HashSet<RelationId>()
        for (relation in state.relations.values) {
            val from = layout.rectOf(relation.from) ?: continue
            val to = layout.rectOf(relation.to) ?: continue
            seenRelations += relation.id
            val old = relations[relation.id]
            val end = relative(to.topLeft, from.topLeft, old?.second?.to?.topLeft)
            val look = RelationLook(relation, from.copy(x = 0.0, y = 0.0), to.copy(x = end.x, y = end.y))
            val part = old?.first ?: MapRelationPart(relation.id)
            if (reuse(part, from.topLeft, nodes.getValue(relation.from).first.layerId, old?.second == look)) continue
            val line = relationItem(look)
            if (line == null) {
                part.place(from.topLeft, look.from.union(look.to))
                part.pieces = emptyList()
                sink.remove(part)
            } else updateLine(part, from.topLeft, line, sink)
            relations[relation.id] = part to look
            changed = true
        }
        for (id in relations.keys.filter { it !in seenRelations }) {
            sink.remove(relations.remove(id)!!.first)
            changed = true
        }

        val ordered = buildList {
            for (edge in layout.edges) edges[edge.child]?.let { add(it.first) }
            for (id in state.relations.keys) relations[id]?.first?.takeIf { it.pieces.isNotEmpty() }?.let { add(it) }
            for (id in layout.placements.keys) nodes[id]?.let { add(it.first) }
        }
        if (restack || ordered != items) {
            items = ordered
            changed = true
        }
        return changed
    }

    // Subtracting distant world coordinates can change the last few bits of an unchanged segment.
    // Compare with the baked end, never the previous drag sample, so small edits still accumulate.
    private fun relative(to: Pt, from: Pt, baked: Pt?): Pt {
        val end = to - from
        return if (baked != null && abs(end.x - baked.x) < 1e-7 && abs(end.y - baked.y) < 1e-7) baked else end
    }

    private fun updateLine(part: MapPart, at: Pt, line: ConnectorItem, sink: MapSceneSink) {
        part.pieces = listOf(MapPiece.Item(line))
        val mesh = if (sink.wantsMeshes) ItemMesher.mesh(line) else null
        part.place(at, mesh?.bounds ?: line.paintBounds())
        if (sink.wantsMeshes && mesh == null) sink.remove(part)
        else sink.upsert(part, mesh?.parts.orEmpty())
    }

    fun forget() {
        nodes.clear(); edges.clear(); relations.clear(); chips.clear()
        items = emptyList()
    }

    fun clear(sink: MapSceneSink) {
        for ((part, _) in nodes.values) sink.remove(part)
        for ((part, _) in edges.values) sink.remove(part)
        for ((part, _) in relations.values) sink.remove(part)
        nodes.clear(); edges.clear(); relations.clear(); chips.clear()
        items = emptyList()
    }

    fun chipAt(p: Pt): Pair<NodeId, String?>? {
        for (part in items.asReversed()) {
            if (part !is MapNodePart) continue
            val row = chips[part.id] ?: continue
            val local = p - part.origin
            for ((r, source) in row) if (r.contains(local)) return part.id to source
        }
        return null
    }

    fun relationAt(p: Pt, reach: Double): RelationId? {
        for (part in items.asReversed()) {
            if (part !is MapRelationPart) continue
            val look = relations.getValue(part.id).second
            val (a, b) = relationEnds(look.from, look.to) ?: continue
            if (distanceToSegment(p - part.origin, a, b) <= reach) return part.id
        }
        return null
    }

    private fun nodePieces(look: NodeLook): Pair<List<MapPiece>, Rect> {
        val node = look.node
        val style = node.style
        val frame = metrics.frame(node, look.root, look.rect.topLeft)
        val r = look.rect
        val parts = ArrayList<MapPiece>()
        var bounds = r.outset(style.borderWidth)
        val fill = style.fill?.let { if (look.night && it.r == 255 && it.g == 255 && it.b == 255) NIGHT_PAPER.withAlpha(it.a) else it }
        val box = when (style.shape) {
            NodeShape.ROUNDED -> ShapeItem(ShapeKind.ROUNDED_RECT, r.topLeft, Pt(r.right, r.bottom), style.border, style.borderWidth, fill).also {
                it.adj = doubleArrayOf((CORNER / max(1.0, min(r.w, r.h))).coerceIn(0.0, 0.5))
            }
            NodeShape.ELLIPSE -> {
                val e = Rect(r.left - r.w * ELLIPSE_GROW, r.top - r.h * ELLIPSE_GROW, r.w * (1 + 2 * ELLIPSE_GROW), r.h * (1 + 2 * ELLIPSE_GROW))
                bounds = bounds.union(e.outset(style.borderWidth))
                ShapeItem(ShapeKind.ELLIPSE, e.topLeft, Pt(e.right, e.bottom), style.border, style.borderWidth, fill)
            }
            NodeShape.UNDERLINE -> null
        }
        if (box != null) {
            parts += MapPiece.Item(box)
        } else {
            // No box: the paper behind the content keeps lines under it from showing through, then the rule.
            fill?.let { parts += MapPiece.Fill(r, it) }
            parts += MapPiece.Item(ShapeItem(ShapeKind.LINE, Pt(r.left, r.bottom), Pt(r.right, r.bottom), style.border, style.borderWidth))
        }
        if (look.titleShown) frame.title?.let { t -> parts += titlePiece(node, t, metrics.titleWrap(node, look.root)) }
        frame.ink?.let { area ->
            for (stroke in node.ink.strokes) {
                val placed = stroke.copyForWrite().also { it.translate(area.left, area.top) }
                parts += MapPiece.Item(placed)
                bounds = bounds.union(placed.paintBounds())
            }
        }
        chips.remove(node.id)
        frame.sources?.let { row ->
            parts += chipParts(node, row)
            chips[node.id]?.lastOrNull()?.let { bounds = bounds.union(it.first.outset(1.0)) }
        }
        if (look.hidden > 0) {
            val text = look.hidden.toString()
            val badge = badgeRect(r, look.side, text)
            parts += badgeParts(badge, text, style.border, fill ?: if (look.night) NIGHT_PAPER else Rgba(255, 255, 255))
            bounds = bounds.union(badge.outset(EDGE_WIDTH))
        }
        return parts to bounds
    }

    private fun titlePiece(node: MapNode, title: Rect, wrap: Double): MapPiece =
        MapPiece.Glyphs(titles.outline(node.title, node.style.textSize, node.style.bold, wrap), node.style.text, title.left, title.top)

    private fun chipParts(node: MapNode, row: Rect): List<MapPiece> {
        val out = ArrayList<MapPiece>()
        val placed = ArrayList<Pair<Rect, String?>>()
        var x = row.left
        val sources = node.sources
        for ((i, source) in sources.withIndex()) {
            val rest = sources.size - i - 1
            val label = source.label.ifBlank { "?" }
            var w = min(titles.width(label, CHIP_TEXT) + 2 * CHIP_PAD, CHIP_MAX_W)
            val overflowW = if (rest > 0) titles.width("+$rest", CHIP_TEXT) + 2 * CHIP_PAD + CHIP_GAP else 0.0
            // The first chip always shows, cut (its label ellipsized) to leave room for the "+N" after it.
            if (i == 0) w = max(CHIP_MIN_W, min(w, row.right - x - overflowW))
            if (x + w + overflowW > row.right && i > 0) {
                val more = Rect(x, row.top, titles.width("+${sources.size - i}", CHIP_TEXT) + 2 * CHIP_PAD, row.h)
                out += chip(more, "+${sources.size - i}")
                placed += more to null
                break
            }
            val r = Rect(x, row.top, w, row.h)
            out += chip(r, label)
            placed += r to source.id
            x += w + CHIP_GAP
        }
        chips[node.id] = placed
        return out
    }

    private fun chip(r: Rect, text: String): List<MapPiece> {
        val pill = ShapeItem(ShapeKind.ROUNDED_RECT, r.topLeft, Pt(r.right, r.bottom), CHIP_BORDER, 1.0, CHIP_FILL).also {
            it.adj = doubleArrayOf(0.5)
        }
        val h = titles.lineHeight(CHIP_TEXT)
        val glyphs = titles.outlineLine(titles.fit(text, CHIP_TEXT, r.w - 2 * CHIP_PAD), CHIP_TEXT)
        return listOf(MapPiece.Item(pill), MapPiece.Glyphs(glyphs, CHIP_INK, r.left + CHIP_PAD, r.top + (r.h - h) / 2))
    }

    private fun badgeRect(r: Rect, side: GrowSide, text: String): Rect {
        val d = BADGE
        val w = max(d, titles.width(text, BADGE_TEXT) + 8)
        val c = when (side) {
            GrowSide.RIGHT -> Pt(r.right + d / 2 + 2, r.centerY)
            GrowSide.LEFT -> Pt(r.left - d / 2 - 2, r.centerY)
            GrowSide.DOWN -> Pt(r.centerX, r.bottom + d / 2 + 2)
            GrowSide.INDENT -> Pt(r.left + NodeMetrics.PAD_X, r.bottom + d / 2 + 2)
        }
        return Rect(c.x - w / 2, c.y - d / 2, w, d)
    }

    private fun badgeParts(pill: Rect, text: String, ink: Rgba, paper: Rgba): List<MapPiece> {
        val shape = ShapeItem(ShapeKind.ROUNDED_RECT, pill.topLeft, Pt(pill.right, pill.bottom), ink, EDGE_WIDTH, paper).also {
            it.adj = doubleArrayOf(0.5)
        }
        val tw = titles.width(text, BADGE_TEXT)
        val th = titles.lineHeight(BADGE_TEXT)
        return listOf(MapPiece.Item(shape), MapPiece.Glyphs(titles.outlineLine(text, BADGE_TEXT), ink, pill.centerX - tw / 2, pill.centerY - th / 2))
    }

    private fun edgeItem(look: EdgeLook): ConnectorItem {
        val e = look.edge
        val elbow = when (e.side) {
            GrowSide.RIGHT, GrowSide.LEFT -> Elbow(Axis.H, doubleArrayOf((e.from.x + e.to.x) / 2))
            GrowSide.DOWN -> Elbow(Axis.V, doubleArrayOf((e.from.y + e.to.y) / 2))
            GrowSide.INDENT -> Elbow(Axis.V, doubleArrayOf())
        }
        val c = ConnectorItem(look.kind, ConnectorEnd(e.from), ConnectorEnd(e.to), look.color, look.width)
        c.elbow = elbow
        return c
    }

    private fun relationItem(look: RelationLook): ConnectorItem? {
        val (a, b) = relationEnds(look.from, look.to) ?: return null
        val r = look.relation
        val c = ConnectorItem(
            Routing.STRAIGHT, ConnectorEnd(a), ConnectorEnd(b), r.color, RELATION_WIDTH,
            headStart = if (r.arrow == RelationArrow.BACKWARD || r.arrow == RelationArrow.BOTH) Head.FILLED else Head.NONE,
            headEnd = if (r.arrow == RelationArrow.FORWARD || r.arrow == RelationArrow.BOTH) Head.FILLED else Head.NONE,
            dashed = true, dashLength = RELATION_DASH, dashGap = RELATION_GAP,
        )
        if (r.label.isNotBlank()) {
            c.label = ShapeLabel(r.label, TextStyle(r.color, RELATION_LABEL_PT, MapTitles.FACE), labels)
        }
        return c
    }

    companion object {
        const val EDGE_WIDTH = 2.0
        const val RELATION_WIDTH = 2.0
        const val RELATION_DASH = 10.0
        const val RELATION_GAP = 7.0
        const val RELATION_LABEL_PT = 9.0
        const val CORNER = 10.0
        const val ELLIPSE_GROW = 0.12
        const val BADGE = 24.0
        const val BADGE_TEXT = 15.0
        const val CHIP_TEXT = 15.0
        const val CHIP_PAD = 8.0
        const val CHIP_GAP = 6.0
        const val CHIP_MAX_W = 200.0
        const val CHIP_MIN_W = 2 * CHIP_PAD + 12.0
        val CHIP_FILL = Rgba(238, 238, 238)
        val CHIP_BORDER = Rgba(170, 170, 170)
        val CHIP_INK = Rgba(60, 60, 60)

        val NIGHT_PAPER = Rgba(1, 1, 1)

        fun relationEnds(from: Rect, to: Rect): Pair<Pt, Pt>? {
            val a = from.center
            val b = to.center
            val pa = exit(from, a, b)
            val pb = exit(to, b, a)
            if (pa.distanceTo(pb) < 1.0 || to.contains(pa) || from.contains(pb)) return null
            return pa to pb
        }

        private fun exit(r: Rect, inside: Pt, toward: Pt): Pt {
            val dx = toward.x - inside.x
            val dy = toward.y - inside.y
            if (abs(dx) < 1e-9 && abs(dy) < 1e-9) return inside
            val tx = if (abs(dx) < 1e-9) Double.MAX_VALUE else (if (dx > 0) r.right - inside.x else r.left - inside.x) / dx
            val ty = if (abs(dy) < 1e-9) Double.MAX_VALUE else (if (dy > 0) r.bottom - inside.y else r.top - inside.y) / dy
            val t = min(tx, ty).coerceIn(0.0, 1.0)
            return Pt(inside.x + dx * t, inside.y + dy * t)
        }

        fun distanceToSegment(p: Pt, a: Pt, b: Pt): Double {
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len2 = dx * dx + dy * dy
            if (len2 < 1e-12) return p.distanceTo(a)
            val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0.0, 1.0)
            return p.distanceTo(Pt(a.x + dx * t, a.y + dy * t))
        }
    }
}
