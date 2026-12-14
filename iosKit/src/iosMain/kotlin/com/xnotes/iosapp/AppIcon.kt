package com.xnotes.iosapp

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import platform.UIKit.UIApplication
import platform.UIKit.UIImage
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.alternateIconName
import platform.UIKit.setAlternateIconName
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_main_queue

/** The icons the asset catalog carries: the iPad's own, then Android's. */
internal enum class AppIcon(private val asset: String, val label: String) {
    DEFAULT("Default", "icon_default"), BUBBLEGUM("Bubblegum", "icon_bubblegum"), CREAM_ROSE("CreamRose", "icon_cream_rose"),
    INK_TILE("InkTile", "icon_ink_tile"), GRAPHITE("Graphite", "icon_graphite"), SUMI("Sumi", "icon_sumi"),
    POW("Pow", "icon_pow"), MARBLING("Marbling", "icon_marbling"), CLASSIC("Classic", "icon_classic");

    private val alternate get() = if (this == DEFAULT) null else "AppIcon$asset"

    fun picture(): ImageBitmap? = UIImage.imageNamed("IconPreview$asset")?.let(::UIImagePNGRepresentation)
        ?.let { org.jetbrains.skia.Image.makeFromEncoded(it.toByteArray()).toComposeImageBitmap() }

    fun use(done: (Boolean) -> Unit) {
        if (this == current) return done(true)
        UIApplication.sharedApplication.setAlternateIconName(alternate) { error ->
            dispatch_async(dispatch_get_main_queue()) { done(error == null) }
        }
    }

    companion object {
        val current get() = UIApplication.sharedApplication.alternateIconName.let { name -> entries.firstOrNull { it.alternate == name } ?: DEFAULT }
    }
}
