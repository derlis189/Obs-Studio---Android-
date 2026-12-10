// SPDX-License-Identifier: GPL-2.0-or-later
package org.obsandroid.kmp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color

@Composable
actual fun ObsVideoPreview(
    modifier: Modifier,
    onSurfaceReady: (Any, Int, Int) -> Unit,
    onSurfaceDestroyed: (() -> Unit) -> Unit,
) {
    Box(modifier = modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        Text("OBS Desktop Preview", color = ObsColors.TextSecondary)
    }
}
