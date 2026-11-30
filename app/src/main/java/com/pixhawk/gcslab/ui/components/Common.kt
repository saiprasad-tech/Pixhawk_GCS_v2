package com.pixhawk.gcslab.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.pixhawk.gcslab.ui.theme.GcsColors
import com.pixhawk.gcslab.ui.theme.GcsType
import kotlin.math.roundToInt

// ------------------------------------------------------------------ surfaces

/** Translucent dark chrome used for everything floating over the map/video. */
fun Modifier.glass(shape: Shape = RoundedCornerShape(14.dp), strong: Boolean = false): Modifier =
    this.clip(shape)
        .background(if (strong) GcsColors.GlassStrong else GcsColors.Glass, shape)
        .border(0.5.dp, GcsColors.Outline, shape)

/** Grouped settings block: small caps title outside, rounded dark container inside. */
@Composable
fun SectionCard(title: String, modifier: Modifier = Modifier, subtitle: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth()) {
        Text(title.uppercase(), style = GcsType.Label, modifier = Modifier.padding(start = 6.dp, bottom = 6.dp))
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(GcsColors.Surface).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (subtitle != null) Text(subtitle, style = GcsType.Caption)
            content()
        }
    }
}

/** A tappable row inside a [SectionCard]: label on the left, value and chevron on the right. */
@Composable
fun NavRow(label: String, value: String? = null, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Icon(icon, null, tint = GcsColors.TextDim, modifier = Modifier.size(20.dp)); HSpace(12) }
        Text(label, style = GcsType.Body, modifier = Modifier.weight(1f))
        if (value != null) Text(value, style = GcsType.Caption)
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = GcsColors.TextFaint)
    }
}

// ------------------------------------------------------------------ small widgets

@Composable
fun StatTile(label: String, value: String, modifier: Modifier = Modifier, color: Color = GcsColors.Text) {
    Column(modifier.padding(horizontal = 6.dp, vertical = 2.dp)) {
        Text(label.uppercase(), style = GcsType.Label, maxLines = 1)
        Text(value, style = GcsType.NumberSmall.copy(color = color), maxLines = 1)
    }
}

/** Telemetry readout in the style "H 32.4 m": tiny label, big light number, small unit. */
@Composable
fun TelemetryValue(label: String, value: String, unit: String, modifier: Modifier = Modifier, color: Color = GcsColors.Text) {
    val shadow = androidx.compose.ui.graphics.Shadow.None
    Row(modifier, verticalAlignment = Alignment.Bottom) {
        Text(label, style = GcsType.Label.copy(fontSize = 11.sp, shadow = shadow), modifier = Modifier.padding(bottom = 5.dp, end = 5.dp))
        Text(value, style = GcsType.Number.copy(color = color, shadow = shadow))
        Text(unit, style = GcsType.Caption.copy(fontSize = 11.sp, shadow = shadow), modifier = Modifier.padding(bottom = 4.dp, start = 2.dp))
    }
}

@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    Box(modifier.size(size).background(color, CircleShape))
}

/** Coloured status capsule, e.g. "Ready to fly (GPS)". */
@Composable
fun StatusPill(text: String, color: Color, modifier: Modifier = Modifier, onClick: (() -> Unit)? = null) {
    Row(
        modifier
            .clip(CircleShape)
            .background(color.copy(alpha = 0.22f))
            .border(0.5.dp, color.copy(alpha = 0.55f), CircleShape)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(color, size = 7.dp)
        HSpace(7)
        Text(text, color = GcsColors.Text, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Four rising bars; [level] 0..4. */
@Composable
fun SignalBars(level: Int, modifier: Modifier = Modifier, color: Color = GcsColors.Text) {
    Row(modifier.height(12.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(1.5.dp)) {
        for (i in 1..4) {
            Box(
                Modifier.width(3.dp).fillMaxHeight(i / 4f)
                    .background(if (i <= level) color else GcsColors.TextFaint, RoundedCornerShape(1.dp))
            )
        }
    }
}

/** Battery outline with fill proportional to [percent]. */
@Composable
fun BatteryGlyph(percent: Int, modifier: Modifier = Modifier) {
    val color = when { percent < 0 -> GcsColors.TextFaint; percent <= 20 -> GcsColors.Bad; percent <= 35 -> GcsColors.Warn; else -> GcsColors.Good }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(22.dp, 11.dp).border(1.dp, GcsColors.TextDim, RoundedCornerShape(2.5.dp)).padding(1.5.dp)) {
            Box(Modifier.fillMaxHeight().fillMaxWidth((percent.coerceIn(0, 100)) / 100f).background(color, RoundedCornerShape(1.dp)))
        }
        Box(Modifier.size(2.dp, 5.dp).background(GcsColors.TextDim, RoundedCornerShape(topEnd = 1.dp, bottomEnd = 1.dp)))
    }
}

/** Circular glass icon button used for the flight controls. */
@Composable
fun RoundIconButton(
    icon: ImageVector,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 46.dp,
    tint: Color = GcsColors.Text,
    active: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(if (active) GcsColors.Text else GcsColors.Glass)
            .border(0.5.dp, GcsColors.Outline, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon, contentDescription,
            tint = if (!enabled) GcsColors.TextFaint else if (active) Color.Black else tint,
            modifier = Modifier.size(size * 0.48f),
        )
    }
}

/** Primary pill button (white on dark, like a hero "Go" action). */
@Composable
fun PillButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = GcsColors.Text, textColor: Color = Color.Black, onClick: () -> Unit) {
    Button(
        onClick = onClick, enabled = enabled, modifier = modifier.height(46.dp), shape = CircleShape,
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = textColor, disabledContainerColor = GcsColors.SurfaceTop),
    ) { Text(text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
}

// ------------------------------------------------------------------ dialogs & inputs

@Composable
fun ConfirmDialog(
    title: String,
    text: String,
    confirmLabel: String = "Confirm",
    danger: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GcsColors.GlassStrong,
        shape = RoundedCornerShape(20.dp),
        title = { Text(title, style = GcsType.Title) },
        text = { Text(text, style = GcsType.Body.copy(color = GcsColors.TextDim)) },
        confirmButton = {
            Button(
                onClick = { onConfirm(); onDismiss() }, shape = CircleShape,
                colors = if (danger) ButtonDefaults.buttonColors(containerColor = GcsColors.Bad, contentColor = Color.White) else ButtonDefaults.buttonColors(),
            ) { Text(confirmLabel) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = GcsColors.TextDim) } },
    )
}

@Composable
fun NumberDialog(
    title: String,
    label: String,
    initial: Float,
    confirmLabel: String = "OK",
    onConfirm: (Float) -> Unit,
    onDismiss: () -> Unit,
) {
    var text by remember { mutableStateOf(trimFloat(initial)) }
    val value = text.toFloatOrNull()
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = GcsColors.GlassStrong,
        shape = RoundedCornerShape(20.dp),
        title = { Text(title, style = GcsType.Title) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, label = { Text(label) }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                isError = value == null, colors = fieldColors(),
            )
        },
        confirmButton = { Button(enabled = value != null, shape = CircleShape, onClick = { onConfirm(value!!); onDismiss() }) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel", color = GcsColors.TextDim) } },
    )
}

@Composable
fun fieldColors() = OutlinedTextFieldDefaults.colors(
    focusedBorderColor = GcsColors.Accent,
    unfocusedBorderColor = Color(0x26FFFFFF),
    focusedContainerColor = GcsColors.SurfaceHigh,
    unfocusedContainerColor = GcsColors.SurfaceHigh,
    focusedLabelColor = GcsColors.Accent,
    unfocusedLabelColor = GcsColors.TextDim,
    cursorColor = GcsColors.Accent,
)

@Composable
fun NumberField(label: String, value: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    var text by remember(value) { mutableStateOf(trimFloat(value)) }
    OutlinedTextField(
        value = text,
        onValueChange = { t -> text = t; t.toFloatOrNull()?.let(onChange) },
        label = { Text(label, maxLines = 1) },
        singleLine = true,
        isError = text.toFloatOrNull() == null,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        shape = RoundedCornerShape(10.dp),
        colors = fieldColors(),
        modifier = modifier,
    )
}

@Composable
fun LabeledSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, description: String? = null) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = GcsType.Body)
            if (description != null) Text(description, style = GcsType.Caption)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = GcsColors.Good, checkedThumbColor = Color.White, uncheckedTrackColor = GcsColors.SurfaceTop),
        )
    }
}

/** Slide-to-confirm for arming, takeoff and other actions that must not happen by accident. */
@Composable
fun SlideToConfirm(label: String, color: Color, modifier: Modifier = Modifier, onConfirmed: () -> Unit) {
    var widthPx by remember { mutableFloatStateOf(0f) }
    var offset by remember { mutableFloatStateOf(0f) }
    val knob = 48.dp
    val knobPx = with(LocalDensity.current) { knob.toPx() }
    val travel = (widthPx - knobPx).coerceAtLeast(1f)
    Box(
        modifier
            .height(56.dp)
            .fillMaxWidth()
            .clip(CircleShape)
            .background(Color(0x66000000))
            .border(0.5.dp, GcsColors.Outline, CircleShape)
            .onSizeChanged { widthPx = it.width.toFloat() },
        contentAlignment = Alignment.CenterStart,
    ) {
        // progress fill
        Box(
            Modifier.fillMaxHeight().width(with(LocalDensity.current) { (offset + knobPx).toDp() })
                .background(Brush.horizontalGradient(listOf(color.copy(alpha = 0.15f), color.copy(alpha = 0.55f))), CircleShape)
        )
        Text(
            label, Modifier.align(Alignment.Center).padding(start = 40.dp),
            color = GcsColors.Text.copy(alpha = 1f - (offset / travel) * 0.7f), fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
        )
        Box(
            Modifier
                .offset { IntOffset(offset.roundToInt(), 0) }
                .padding(4.dp)
                .size(knob)
                .background(color, CircleShape)
                .pointerInput(widthPx) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            if (offset > travel * 0.9f) onConfirmed()
                            offset = 0f
                        },
                        onDragCancel = { offset = 0f },
                    ) { _, drag -> offset = (offset + drag).coerceIn(0f, travel - with(this) { 8.dp.toPx() }) }
                },
            contentAlignment = Alignment.Center,
        ) { Text("›››", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold) }
    }
}

@Composable
fun HSpace(w: Int = 8) = Spacer(Modifier.width(w.dp))

@Composable
fun VSpace(h: Int = 8) = Spacer(Modifier.height(h.dp))

fun trimFloat(v: Float): String =
    if (v == v.toLong().toFloat() && kotlin.math.abs(v) < 1e7) v.toLong().toString() else "%.4f".format(v).trimEnd('0').trimEnd('.')
