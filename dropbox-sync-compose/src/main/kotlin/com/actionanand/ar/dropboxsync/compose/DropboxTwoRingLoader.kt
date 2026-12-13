package com.actionanand.ar.dropboxsync.compose

import android.animation.ValueAnimator
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/** Indeterminate two-ring progress indicator. With animations disabled it shows stationary arcs. */
@Composable
fun DropboxTwoRingLoader(modifier: Modifier = Modifier) {
    val outer = MaterialTheme.colorScheme.primary
    val inner = MaterialTheme.colorScheme.secondary
    val phase = if (ValueAnimator.areAnimatorsEnabled()) {
        val rotation by rememberInfiniteTransition(label = "Backup progress").animateFloat(
            initialValue = 0f, targetValue = 1f,
            animationSpec = infiniteRepeatable(tween(1_400, easing = LinearEasing), RepeatMode.Restart),
            label = "Ring angle",
        )
        rotation
    } else 0.25f
    Canvas(modifier.size(28.dp).semantics { progressBarRangeInfo = ProgressBarRangeInfo.Indeterminate }) {
        val diameter = size.minDimension
        val width = diameter * 0.09f
        val dash = 100f + 180f * (1f - abs(2f * phase - 1f))
        val centerX = (size.width - diameter) / 2f
        val centerY = (size.height - diameter) / 2f
        val style = Stroke(width, cap = StrokeCap.Round)
        drawArc(outer, 360f * phase - 90f, dash, false,
            Offset(centerX + width, centerY + width), Size(diameter - 2 * width, diameter - 2 * width), style = style)
        drawArc(inner, 90f - 360f * phase, 370f - dash, false,
            Offset(centerX + 3 * width, centerY + 3 * width), Size(diameter - 6 * width, diameter - 6 * width), style = style)
    }
}
