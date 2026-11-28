package app.aaps.plugins.aps.openAPSFCL.compose

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.aaps.plugins.aps.openAPSFCL.vnext.CircadianIsf

/**
 * Chart of one day (00:00 to 24:00): the ISF of the profile (grey) against the Circadian ISF (primary colour).
 * [profileMmol] = profile ISF at every full hour (24 values, mmol/L per U), or null when no profile is known.
 * [meanMmol] = the 24 hour average the Circadian ISF is made around.
 * The y axis has three values (top, middle, bottom). A tap on the chart opens a table with the value of every hour.
 */
@Composable
fun CircadianIsfChart(
    profileMmol: List<Double>?,
    meanMmol: Double,
    troughMinute: Int,
    amplitudePct: Int,
    modifier: Modifier = Modifier
) {
    val circadianColor = MaterialTheme.colorScheme.primary
    val profileColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f)
    var showTable by remember { mutableStateOf(false) }

    val circadian = (0..48).map { meanMmol * CircadianIsf.factor((it * 30) % 1440, troughMinute, amplitudePct) }
    val profileValues = profileMmol?.takeIf { it.size == 24 }
    val all = circadian + (profileValues ?: emptyList())
    val rawMin = all.min()
    val rawMax = all.max()
    val pad = ((rawMax - rawMin) * 0.15).coerceAtLeast(0.3)
    val yMin = rawMin - pad
    val yMax = rawMax + pad
    val yMid = (yMin + yMax) / 2.0

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        LegendDot(circadianColor, "Circadian ISF")
        if (profileValues != null) LegendDot(profileColor, "Profiel ISF")
    }

    Row(modifier = Modifier.fillMaxWidth()) {
        // Y axis values: top, middle, bottom of the plot.
        Column(
            modifier = Modifier.height(140.dp).width(32.dp),
            verticalArrangement = Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End
        ) {
            listOf(yMax, yMid, yMin).forEach {
                Text(
                    "%.1f".format(it),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.End
                )
            }
        }

        Canvas(
            modifier = modifier
                .weight(1f)
                .height(140.dp)
                .padding(start = 6.dp)
                .clickable { showTable = true }
        ) {
            val w = size.width
            val h = size.height

            fun xOf(minute: Int): Float = w * minute / 1440f
            fun yOf(v: Double): Float = (h * (1.0 - (v - yMin) / (yMax - yMin))).toFloat()

            // Vertical grid lines every 6 hours, horizontal lines at the three y values.
            for (hour in listOf(0, 6, 12, 18, 24)) {
                drawLine(gridColor, Offset(xOf(hour * 60), 0f), Offset(xOf(hour * 60), h), strokeWidth = 1f)
            }
            for (v in listOf(yMax, yMid, yMin)) {
                drawLine(gridColor, Offset(0f, yOf(v)), Offset(w, yOf(v)), strokeWidth = 1f)
            }

            if (profileValues != null) {
                // Profile ISF is a step line: the value of an hour is kept until the next hour.
                for (hour in 0 until 24) {
                    val y = yOf(profileValues[hour])
                    drawLine(profileColor, Offset(xOf(hour * 60), y), Offset(xOf((hour + 1) * 60), y), strokeWidth = 3f, cap = StrokeCap.Butt)
                    if (hour < 23) {
                        drawLine(profileColor, Offset(xOf((hour + 1) * 60), y), Offset(xOf((hour + 1) * 60), yOf(profileValues[hour + 1])), strokeWidth = 3f)
                    }
                }
            }

            for (i in 0 until 48) {
                drawLine(
                    circadianColor,
                    Offset(xOf(i * 30), yOf(circadian[i])),
                    Offset(xOf((i + 1) * 30), yOf(circadian[i + 1])),
                    strokeWidth = 5f,
                    cap = StrokeCap.Round
                )
            }
        }
    }

    Row(modifier = Modifier.fillMaxWidth().padding(start = 38.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        listOf("00", "06", "12", "18", "24").forEach {
            Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    Text(
        "ISF van ${"%.1f".format(rawMin)} tot ${"%.1f".format(rawMax)} mmol/L per E (gemiddelde ${"%.1f".format(meanMmol)}). " +
            "Tik op de grafiek voor de tabel.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    if (showTable) {
        AlertDialog(
            onDismissRequest = { showTable = false },
            title = { Text("ISF per uur (mmol/L per E)") },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text("Uur", modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
                        Text("Profiel", modifier = Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
                        Text("Circadian", modifier = Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.labelMedium)
                    }
                    for (hour in 0 until 24) {
                        val circadianValue = meanMmol * CircadianIsf.factor(hour * 60, troughMinute, amplitudePct)
                        Row(modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            Text("%02d:00".format(hour), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text(
                                profileValues?.let { "%.1f".format(it[hour]) } ?: "-",
                                modifier = Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                "%.1f".format(circadianValue),
                                modifier = Modifier.weight(1f), textAlign = TextAlign.End, style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showTable = false }) { Text("Sluiten") } }
        )
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Canvas(modifier = Modifier.size(10.dp)) { drawCircle(color) }
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
