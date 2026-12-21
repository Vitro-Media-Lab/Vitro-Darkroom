package com.vitromedialab.dtdarkroom.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.shape.RoundedCornerShape
import com.vitromedialab.dtdarkroom.ui.theme.Dt
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * darktable "bauhaus"-style slider for touch.
 *
 *  - Relative drag: touching does not jump the value, so scrolling past a
 *    slider never edits it by accident. Full width = the soft range.
 *  - Fine adjust, two ways, multiplied together:
 *      * move the finger up or down away from the slider while dragging:
 *        sensitivity falls to 1/2 at 1 finger-width away, 1/10 at ~5;
 *      * drag slowly (under ~60 dp/s): sensitivity x0.25.
 *    The current factor is shown while dragging.
 *  - Double tap: reset to the default (haptic tick).
 *  - Long press: numeric entry, accepts anything in the hard range, which is
 *    how values outside the soft range are reached (as in darktable).
 *
 * Values are passed in STORED units; display uses the field's factor/offset.
 */
@Composable
fun ParamSlider(
    label: String,
    value: Float,
    default: Float,
    min: Float,
    max: Float,
    softMin: Float,
    softMax: Float,
    modifier: Modifier = Modifier,
    factor: Float = 1f,
    digits: Int = 2,
    unit: String = "",
    integer: Boolean = false,
    enabled: Boolean = true,
    /** optional colors drawn across the track (darktable's slider color stops) */
    gradient: List<Color>? = null,
    onChange: (Float) -> Unit,
) {
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val current by rememberUpdatedState(value)
    val currentDefault by rememberUpdatedState(default)
    val emit by rememberUpdatedState(onChange)
    var dragging by remember { mutableStateOf(false) }
    var fine by remember { mutableFloatStateOf(1f) }
    var editing by remember { mutableStateOf(false) }

    // a value typed outside the soft range widens the drag range around it
    val lo = minOf(softMin, value).coerceAtLeast(min)
    val hi = maxOf(softMax, value).coerceAtMost(max)
    val bipolar = lo < 0f && hi > 0f
    fun frac(v: Float) = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
    fun fmt(v: Float): String {
        val d = v * factor
        val sign = if (bipolar && d > 0f) "+" else ""
        return sign + String.format(Locale.US, "%.${if (integer) 0 else digits}f", d) + unit
    }

    Box(
        modifier
            .fillMaxWidth()
            .height(44.dp)
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(4.dp))
            .background(Dt.track)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                detectTapGestures(
                    onDoubleTap = {
                        emit(currentDefault)
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onLongPress = { editing = true },
                )
            }
            .pointerInput(enabled, lo, hi) {
                if (!enabled) return@pointerInput
                val tracker = VelocityTracker()
                var acc = 0f
                val fingerPx = with(density) { 48.dp.toPx() }
                detectHorizontalDragGestures(
                    onDragStart = { dragging = true; acc = current; tracker.resetTracking() },
                    onDragEnd = { dragging = false; fine = 1f },
                    onDragCancel = { dragging = false; fine = 1f },
                ) { change, dx ->
                    change.consume()
                    tracker.addPosition(change.uptimeMillis, change.position)
                    // distance of the finger from the slider's band, in finger widths
                    val y = change.position.y
                    val away = when {
                        y < 0f -> -y
                        y > size.height -> y - size.height
                        else -> 0f
                    } / fingerPx
                    val vertical = 1f / (1f + 1.0f * away.coerceAtLeast(0f)).pow(1.3f)
                    val speed = abs(tracker.calculateVelocity().x) / density.density // dp/s
                    val slow = if (speed in 0.1f..60f) 0.25f else 1f
                    fine = (vertical * slow).coerceIn(0.02f, 1f)
                    val before = acc
                    acc = (acc + dx / size.width * (hi - lo) * fine).coerceIn(lo, hi)
                    var out = if (integer) acc.roundToInt().toFloat() else acc
                    // gentle detent at the default so it can be hit by feel
                    if (abs(out - currentDefault) < (hi - lo) * 0.004f) out = currentDefault
                    if ((before - currentDefault) * (acc - currentDefault) < 0f) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (out != current) emit(out)
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width; val h = size.height
            val x = frac(value) * w
            val fillColor = if (dragging) Dt.fillActive else Dt.fill
            if (gradient != null && gradient.size > 1) {
                drawRect(Brush.horizontalGradient(gradient), Offset.Zero, Size(w, h), alpha = 0.55f)
            } else if (bipolar) {
                val z = frac(0f) * w
                drawRect(fillColor, Offset(minOf(z, x), 0f), Size(abs(x - z), h))
            } else {
                drawRect(fillColor, Offset.Zero, Size(x, h))
            }
            // default tick and value marker
            val d = frac(default) * w
            drawRect(Dt.textFaint, Offset(d - 1f, h * 0.7f), Size(2f, h * 0.3f))
            drawRect(Dt.text, Offset(x - 1.5f, 0f), Size(3f, h))
        }
        Row(
            Modifier.fillMaxSize().padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = if (enabled) Dt.text else Dt.textFaint, fontSize = 13.sp, maxLines = 1)
            Spacer(Modifier.weight(1f))
            if (dragging && fine < 0.99f) {
                Text("fine ×" + String.format(Locale.US, "%.2f", fine), color = Dt.textDim, fontSize = 11.sp)
                Spacer(Modifier.width(8.dp))
            }
            Text(fmt(value), color = Dt.text, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }

    if (editing) {
        PreciseEntryDialog(label, value, min, max, factor, digits, unit, integer,
            onDismiss = { editing = false },
            onSet = { onChange(it); editing = false })
    }
}

@Composable
private fun PreciseEntryDialog(
    label: String, value: Float, min: Float, max: Float, factor: Float, digits: Int, unit: String,
    integer: Boolean, onDismiss: () -> Unit, onSet: (Float) -> Unit,
) {
    val shownDigits = if (integer) 0 else digits
    var text by remember { mutableStateOf(String.format(Locale.US, "%.${shownDigits}f", value * factor)) }
    val parsed = text.replace(',', '.').toFloatOrNull()?.div(factor)
    val valid = parsed != null && parsed in min..max
    val step = if (integer) 1f else 10f.pow(-shownDigits) / factor
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Dt.panelRaised,
        title = { Text(label, color = Dt.text) },
        text = {
            androidx.compose.foundation.layout.Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it }, singleLine = true,
                    suffix = { Text(unit.trim(), color = Dt.textDim) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    isError = !valid,
                )
                Text(
                    String.format(Locale.US, "range %.${shownDigits}f to %.${shownDigits}f", min * factor, max * factor),
                    color = Dt.textDim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp),
                )
                Row(Modifier.padding(top = 8.dp)) {
                    for ((lbl, mult) in listOf("− 10" to -10f, "− 1" to -1f, "+ 1" to 1f, "+ 10" to 10f)) {
                        TextButton(onClick = {
                            val base = parsed ?: value
                            val v = (base + step * mult).coerceIn(min, max)
                            text = String.format(Locale.US, "%.${shownDigits}f", v * factor)
                        }) { Text(lbl, color = Dt.text) }
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { parsed?.let(onSet) }) { Text("set", color = Dt.text) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("cancel", color = Dt.textDim) } },
    )
}
