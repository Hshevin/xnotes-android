package com.xnotes.iosapp.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import com.xnotes.iosapp.AppPreferences

/** A chrome corner, as round as Preferences ask. Paper, hairlines and circles keep their own corners. */
internal fun uiShape(corner: Dp) = RoundedCornerShape(corner * AppPreferences.corners.scale)
