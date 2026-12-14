@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.xnotes.iosapp.home

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import com.xnotes.iosapp.AppIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.xnotes.iosapp.text
import com.xnotes.iosapp.ui.icons.XnotesIcons
import com.xnotes.iosapp.ui.theme.HomeSize
import com.xnotes.iosapp.ui.theme.MinTouchTarget
import com.xnotes.iosapp.ui.theme.Space
import com.xnotes.iosapp.ui.theme.TextSize
import com.xnotes.iosapp.ui.theme.uiShape
import platform.Foundation.NSBundle
import platform.Foundation.NSCharacterSet
import platform.Foundation.NSString
import platform.Foundation.NSURL
import platform.Foundation.URLQueryAllowedCharacterSet
import platform.Foundation.stringByAddingPercentEncodingWithAllowedCharacters
import platform.UIKit.UIApplication
import platform.UIKit.UIDevice
import platform.UIKit.UIPasteboard

private const val REPO_URL = "https://github.com/Hshevin/xnotes-android"
private const val RELEASES_URL = "$REPO_URL/releases"
private const val ISSUES_URL = "$REPO_URL/issues/new"
private const val LICENSE_URL = "$REPO_URL/blob/master/LICENSE"
private const val UPSTREAM_URL = "https://github.com/shardulvs/xnotes-android"

@Composable
private fun AppIconPicture(icon: AppIcon, modifier: Modifier = Modifier) {
    val picture = remember(icon) { icon.picture() } ?: return
    val shape = RoundedCornerShape(16.dp)
    Image(picture, text(icon.label), Modifier.size(72.dp).clip(shape).border(HomeSize.hairline, LocalHome.current.border, shape).then(modifier))
}

/** Every icon the app can wear on the home screen, opened by holding the one About shows. */

@Composable
private fun AppIconDialog(current: AppIcon, onPick: (AppIcon) -> Unit, onDismiss: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.sheetCorner)
    Dialog(onDismissRequest = onDismiss) {
        Column(Modifier.clip(shape).background(p.sheet).border(HomeSize.hairline, p.border, shape).padding(Space.s24)) {
            Label(text("pref_app_icon"), p.text, TextSize.heading, Modifier.semantics { heading() }, FontWeight.Medium)
            Spacer(Modifier.height(Space.s16))
            FlowRow(maxItemsInEachRow = 3, horizontalArrangement = Arrangement.spacedBy(Space.s12), verticalArrangement = Arrangement.spacedBy(Space.s12)) {
                AppIcon.entries.forEach { icon ->
                    val on = icon == current
                    Box(
                        Modifier.border(2.dp, if (on) p.text else Color.Transparent, RoundedCornerShape(20.dp)).padding(Space.s4)
                            .clickable(role = Role.RadioButton) { onPick(icon) }.semantics { selected = on },
                    ) { AppIconPicture(icon) }
                }
            }
        }
    }
}

/**
 * About pane matching Android's `AboutPane`: app mark, tagline, tappable version string,
 * feedback links, and upstream MIT license credit.
 */
@Composable
internal fun AboutPane(state: HomeState) {
    val p = LocalHome.current
    val version = remember {
        val info = NSBundle.mainBundle.infoDictionary
        val short = (info?.get("CFBundleShortVersionString") as? String).orEmpty()
        val build = (info?.get("CFBundleVersion") as? String).orEmpty()
        when {
            short.isNotEmpty() && build.isNotEmpty() -> "$short ($build)"
            short.isNotEmpty() -> short
            else -> "0.9.9"
        }
    }
    fun openUrl(raw: String) {
        val url = NSURL.URLWithString(raw) ?: return
        UIApplication.sharedApplication.openURL(url, options = emptyMap<Any?, Any>(), completionHandler = null)
    }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = HomeSize.gutter, vertical = Space.s24),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 440.dp).fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            var icon by remember { mutableStateOf(AppIcon.current) }
            var picking by remember { mutableStateOf(false) }
            AppIconPicture(icon, Modifier.combinedClickable(remember { MutableInteractionSource() }, indication = null, role = Role.Button,
                onLongClickLabel = text("pref_app_icon"), onLongClick = { picking = true }) {})
            if (picking) AppIconDialog(icon, { next ->
                next.use { done -> if (done) { icon = next; picking = false } else state.say(text("app_icon_failed")) }
            }) { picking = false }
            Spacer(Modifier.height(Space.s16))
            Label("xnotes", p.text, TextSize.display, weight = FontWeight.Bold)
            Spacer(Modifier.height(Space.s4))
            Label(text("ipad_tagline"), p.textDim, TextSize.body, lines = 2, align = TextAlign.Center)
            Spacer(Modifier.height(Space.s8))
            Row(
                Modifier.heightIn(min = MinTouchTarget).clip(uiShape(HomeSize.chipCorner))
                    .clickable(role = Role.Button) {
                        UIPasteboard.generalPasteboard.string = "xnotes $version"
                        state.say(text("version_copied"))
                    }
                    .padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.s6),
            ) {
                Label(fmt("version_n", version), p.textDim, TextSize.label)
                Icon(XnotesIcons.copy, p.textDim, 13.dp)
            }

            Spacer(Modifier.height(Space.s32))
            Label(text("help_make_better"), p.text, TextSize.title, Modifier.semantics { heading() }, FontWeight.Bold)
            Spacer(Modifier.height(Space.s16))
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(Space.s8)) {
                AboutCard(XnotesIcons.bug, text("report_bug")) { openUrl(bugUrl(version)) }
                AboutCard(XnotesIcons.idea, text("request_feature")) { openUrl(featureUrl()) }
                AboutCard(XnotesIcons.download, text("releases")) { openUrl(RELEASES_URL) }
            }

            Spacer(Modifier.height(Space.s24))
            Row(
                Modifier.heightIn(min = MinTouchTarget).clip(uiShape(HomeSize.chipCorner))
                    .clickable(role = Role.Button) { openUrl(REPO_URL) }.padding(horizontal = Space.s12),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Label(text("enjoying_xnotes"), p.textDim, TextSize.label)
                Spacer(Modifier.width(Space.s4))
                Label(text("star_on_github"), p.text, TextSize.label, weight = FontWeight.Medium)
            }

            Spacer(Modifier.height(Space.s8))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.heightIn(min = MinTouchTarget).clickable(role = Role.Button) { openUrl(LICENSE_URL) }.padding(horizontal = Space.s8), contentAlignment = Alignment.Center) {
                    Label(text("mit_license"), p.textDim, TextSize.caption)
                }
                Label("·", p.textDim, TextSize.caption)
                Box(Modifier.heightIn(min = MinTouchTarget).clickable(role = Role.Button) { openUrl(UPSTREAM_URL) }.padding(horizontal = Space.s8), contentAlignment = Alignment.Center) {
                    Label(text("upstream_project"), p.textDim, TextSize.caption)
                }
            }
        }
    }
}

@Composable
private fun RowScope.AboutCard(icon: ImageVector, label: String, onClick: () -> Unit) {
    val p = LocalHome.current
    val shape = uiShape(HomeSize.tileCorner)
    Column(
        Modifier.weight(1f).fillMaxHeight().heightIn(min = 84.dp).clip(shape).background(p.surface)
            .border(HomeSize.hairline, p.border, shape).clickable(role = Role.Button, onClick = onClick)
            .padding(vertical = Space.s16, horizontal = Space.s8),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, p.text, 22.dp)
        Spacer(Modifier.height(Space.s8))
        Label(label, p.text, TextSize.label, lines = 2, align = TextAlign.Center)
    }
}

private fun encodeQuery(value: String): String =
    (value as NSString).stringByAddingPercentEncodingWithAllowedCharacters(NSCharacterSet.URLQueryAllowedCharacterSet) ?: value

private fun bugUrl(version: String): String {
    val dev = UIDevice.currentDevice
    val body = "**What happened?**\n\n\n**Steps to reproduce**\n1.\n2.\n\n**What did you expect instead?**\n\n\n---\nxnotes $version\n${dev.model} (${dev.systemName} ${dev.systemVersion})"
    return "$ISSUES_URL?title=${encodeQuery("[Bug] ")}&body=${encodeQuery(body)}"
}

private fun featureUrl(): String {
    val body = "**What would you like xnotes to do?**\n\n"
    return "$ISSUES_URL?title=${encodeQuery("[Feature] ")}&body=${encodeQuery(body)}"
}
