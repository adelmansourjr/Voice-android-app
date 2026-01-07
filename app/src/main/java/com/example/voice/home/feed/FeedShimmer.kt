package com.example.voice.home.feed

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Shared skeleton card used by both feeds.
 * Fix: theme-aware shimmer color (works in light + dark).
 */
@Composable
fun MemoSkeletonCard(
    modifier: Modifier = Modifier
) {
    val t = rememberInfiniteTransition(label = "feed-skeleton")
    val phase by t.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1100),
            repeatMode = RepeatMode.Reverse
        ),
        label = "phase"
    )

    // theme-aware base so it remains visible on dark surfaces
    val ink: Color = MaterialTheme.colorScheme.onSurface
    val base = 0.10f + (phase * 0.10f)
    val shape = RoundedCornerShape(14.dp)

    val brush = Brush.linearGradient(
        listOf(
            ink.copy(alpha = base),
            ink.copy(alpha = base * 0.55f),
            ink.copy(alpha = base)
        )
    )

    Card(
        modifier = modifier.padding(vertical = 6.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
    ) {
        Column(Modifier.padding(14.dp)) {
            Spacer(
                modifier = Modifier
                    .height(74.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(brush)
            )

            Spacer(modifier = Modifier.height(12.dp))

            Spacer(
                modifier = Modifier
                    .height(14.dp)
                    .width(210.dp)
                    .clip(shape)
                    .background(brush)
            )

            Spacer(modifier = Modifier.height(10.dp))

            Spacer(
                modifier = Modifier
                    .height(12.dp)
                    .width(160.dp)
                    .clip(shape)
                    .background(brush)
            )
        }
    }
}