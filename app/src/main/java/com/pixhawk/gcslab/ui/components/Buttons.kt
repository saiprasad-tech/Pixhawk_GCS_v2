package com.pixhawk.gcslab.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonColors
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixhawk.gcslab.ui.theme.GcsColors

/**
 * Neutral "tonal" pill button used for secondary actions everywhere. It deliberately has the
 * same shape as Material's OutlinedButton so screens can import this one instead; the colour and
 * border arguments are accepted for source compatibility but the app style always wins.
 */
@Suppress("UNUSED_PARAMETER")
@Composable
fun OutlinedButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    shape: Shape = CircleShape,
    colors: ButtonColors? = null,
    border: BorderStroke? = null,
    content: @Composable RowScope.() -> Unit,
) {
    Button(
        onClick = onClick, modifier = modifier, enabled = enabled, shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = GcsColors.SurfaceTop, contentColor = GcsColors.Text,
            disabledContainerColor = GcsColors.SurfaceHigh, disabledContentColor = GcsColors.TextFaint,
        ),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        content = content,
    )
}

/** Segmented pill tabs (replaces Material's underlined TabRow). */
@Composable
fun PillTabs(tabs: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.horizontalScroll(rememberScrollState()).clip(CircleShape).background(GcsColors.Surface).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tabs.forEachIndexed { i, t ->
            Box(
                Modifier.height(32.dp).clip(CircleShape)
                    .background(if (i == selected) GcsColors.SurfaceTop else Color.Transparent)
                    .clickable { onSelect(i) }.padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(t, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (i == selected) GcsColors.Text else GcsColors.TextDim, maxLines = 1)
            }
        }
    }
}
