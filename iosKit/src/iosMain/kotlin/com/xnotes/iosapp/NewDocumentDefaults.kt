package com.xnotes.iosapp

import com.xnotes.core.infinite.CanvasBackground
import com.xnotes.core.model.*

/** What new notes and canvases start as, in the shape both the preferences and the settings backup keep. */
internal object NewDocumentDefaults {
    private fun Rgba.list() = listOf(r, g, b, a)
    private fun Any?.rgba(): Rgba? = (this as? List<*>)?.takeIf { it.size in 3..4 }
        ?.map { (it as? Number)?.toInt()?.takeIf { n -> n in 0..255 } ?: return null }?.let(Rgba::fromList)
    private fun Any?.number(): Double? = (this as? Number)?.toDouble()?.takeIf(Double::isFinite)

    fun write(s: PageStyle): Map<String, Any> = buildMap {
        s.pageColor?.let { put("page_color", it.list()) }
        s.template?.let { put(if (it == PageTemplates.NONE || PageTemplates.isBuiltIn(it)) "pattern" else "template", it) }
        s.patternColor?.let { put("pattern_color", it.list()) }
        s.spacing?.let { put("spacing", it) }
        s.accentColor?.let { put("accent_color", it.list()) }
        s.params?.takeIf { it.isNotEmpty() }?.let { put("params", it.toMap()) }
        s.colors?.takeIf { it.isNotEmpty() }?.let { m -> put("colors", m.mapValues { it.value.list() }) }
    }

    fun style(raw: Any?): PageStyle? {
        val m = raw as? Map<*, *> ?: return null
        return PageStyle(
            pageColor = m["page_color"].rgba(),
            template = (m["template"] ?: m["pattern"]) as? String,
            patternColor = m["pattern_color"].rgba(),
            spacing = m["spacing"].number()?.coerceIn(PageStyle.MIN_SPACING, PageStyle.MAX_SPACING),
            accentColor = m["accent_color"].rgba(),
            params = (m["params"] as? Map<*, *>)?.mapNotNull { (k, v) -> (k as? String)?.let { key -> v.number()?.let { key to it } } }?.toMap()?.ifEmpty { null },
            colors = (m["colors"] as? Map<*, *>)?.mapNotNull { (k, v) -> (k as? String)?.let { key -> v.rgba()?.let { key to it } } }?.toMap()?.ifEmpty { null },
        )
    }

    fun write(b: CanvasBackground): Map<String, Any> = buildMap {
        put("pattern", b.pattern.id); put("pattern_color", b.patternColor.list()); put("spacing", b.spacing)
        b.paperColor?.let { put("paper_color", it.list()) }
    }

    fun canvas(raw: Any?): CanvasBackground? {
        val m = raw as? Map<*, *> ?: return null
        val d = CanvasBackground()
        return CanvasBackground(
            PagePattern.fromId(m["pattern"] as? String) ?: d.pattern, m["pattern_color"].rgba() ?: d.patternColor,
            m["spacing"].number()?.coerceIn(PageStyle.MIN_SPACING, PageStyle.MAX_SPACING) ?: d.spacing, m["paper_color"].rgba(),
        )
    }
}
