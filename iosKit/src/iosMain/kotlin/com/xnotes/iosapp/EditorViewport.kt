package com.xnotes.iosapp

/** What the settings panel asks of the page or canvas on screen. */
internal interface EditorViewport {
    /** Zoom about the middle of the view. */
    fun zoomBy(factor: Double)
    /** The whole page, or everything on the canvas. */
    fun fitAll()
    fun fitWidth() = fitAll()
    fun fitHeight() = fitAll()
    fun showCanvasView(place: com.xnotes.core.infinite.Waypoint) = Unit

    /** The middle of the clear view, in content space. */
    val middle: com.xnotes.core.geometry.Pt? get() = null
    fun turnPage(delta: Int) = Unit
    /** Moves an eighth of the view, as the arrow keys do. */
    fun nudge(dx: Int, dy: Int) = Unit

    companion object { const val ZOOM_STEP = 1.25 }
}
