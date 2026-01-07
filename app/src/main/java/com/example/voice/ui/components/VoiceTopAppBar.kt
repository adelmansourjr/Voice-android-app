package com.example.voice.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarColors
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import com.example.voice.R

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceTopAppBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    navigationIcon: (@Composable () -> Unit)? = null,
    titleContent: (@Composable RowScope.() -> Unit)? = null,
    actions: @Composable (() -> Unit) = {},
    colors: TopAppBarColors = TopAppBarDefaults.topAppBarColors(),
) {
    // top app bar uses center aligned layout to keep title visually balanced with the logo
    // center alignment helps on phones where leading icons can otherwise crowd the title
    CenterAlignedTopAppBar(
        modifier = modifier.fillMaxWidth(),
        colors = colors,
        navigationIcon = {
            // choose which navigation icon to show
            // prefer an explicit navigationIcon when provided to allow custom ui
            // fallback to a default back icon when an onBack callback exists
            // leaving the slot empty when neither option is present prevents layout shift
            when {
                navigationIcon != null -> navigationIcon()
                onBack != null -> IconButton(onClick = onBack) {
                    // auto mirrored arrow supports rtl without extra handling
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                    )
                }
                else -> Unit
            }
        },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start,
            ) {
                // app logo placed before the title for brand recognition
                // size and rounded clipping keep the icon visually compact
                Image(
                    painter = painterResource(id = R.drawable.app_logo),
                    contentDescription = null,
                    modifier = Modifier
                        .size(26.dp)
                        .clip(RoundedCornerShape(6.dp)),
                )
                Spacer(modifier = Modifier.width(10.dp))
                // provide a consistent text style for the title area
                // composition local is used so custom title content inherits the same typography
                CompositionLocalProvider(LocalTextStyle provides MaterialTheme.typography.titleLarge) {
                    if (titleContent != null) {
                        // when a custom title composable is provided, render it directly
                        titleContent()
                    } else {
                        // default title uses a single line with ellipsis to avoid layout overflow
                        Text(
                            text = title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        },
        // actions slot is delegated to the caller to keep the bar flexible
        // keep actions lightweight to avoid heavy recomposition inside the top bar
        actions = { actions() },
    )
}
