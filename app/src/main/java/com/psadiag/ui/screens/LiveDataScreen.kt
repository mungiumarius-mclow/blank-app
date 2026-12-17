package com.psadiag.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.psadiag.ui.viewmodel.DiagViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveDataScreen(
    viewModel: DiagViewModel,
    onBack: () -> Unit
) {
    val engineData by viewModel.engineData.collectAsState()
    val isLive by viewModel.isLive.collectAsState()
    val errorMessage by viewModel.errorMessage.collectAsState()

    DisposableEffect(Unit) {
        viewModel.startLiveData()
        onDispose {
            viewModel.stopLiveData()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Date Live Motor") },
                navigationIcon = {
                    IconButton(onClick = {
                        viewModel.stopLiveData()
                        onBack()
                    }) {
                        Icon(Icons.Default.ArrowBack, "Inapoi")
                    }
                },
                actions = {
                    // Live toggle
                    IconButton(onClick = {
                        if (isLive) {
                            viewModel.stopLiveData()
                        } else {
                            viewModel.startLiveData()
                        }
                    }) {
                        Icon(
                            imageVector = if (isLive) Icons.Default.Pause else Icons.Default.PlayArrow,
                            contentDescription = if (isLive) "Opreste" else "Porneste",
                            tint = if (isLive) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surface)
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(8.dp)
        ) {
            // Status bar
            if (isLive) {
                LinearProgressIndicator(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                )
            }

            errorMessage?.let {
                ErrorCard(it, modifier = Modifier.padding(bottom = 8.dp))
            }

            // Gauge grid
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item {
                    GaugeCard(
                        label = "RPM",
                        value = engineData.rpm.fmt("%.0f"),
                        unit = "rpm",
                        color = if ((engineData.rpm ?: 4500.0) > 4500) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Viteza",
                        value = engineData.vehicleSpeed.fmt("%.0f"),
                        unit = "km/h",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Temp. Apa",
                        value = engineData.coolantTemp.fmt("%.1f"),
                        unit = "°C",
                        color = when {
                            (engineData.coolantTemp ?: 100.0) > 100 -> MaterialTheme.colorScheme.error
                            (engineData.coolantTemp ?: 90.0) > 90 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.secondary
                        }
                    )
                }
                item {
                    GaugeCard(
                        label = "Temp. Ulei",
                        value = engineData.oilTemp.fmt("%.1f"),
                        unit = "°C",
                        color = when {
                            (engineData.oilTemp ?: 120.0) > 120 -> MaterialTheme.colorScheme.error
                            (engineData.oilTemp ?: 100.0) > 100 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.secondary
                        }
                    )
                }
                item {
                    GaugeCard(
                        label = "Presiune Turbo",
                        value = engineData.boostPressure.fmt("%.2f"),
                        unit = "bar",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Cuplu Motor",
                        value = engineData.engineTorque.fmt("%.0f"),
                        unit = "N·m",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Acceleratie",
                        value = engineData.acceleratorPedal.fmt("%.1f"),
                        unit = "%",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Aer Admisie",
                        value = engineData.intakeAirTemp.fmt("%.1f"),
                        unit = "°C",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                item {
                    GaugeCard(
                        label = "Tensiune Bat.",
                        value = engineData.batteryVoltage.fmt("%.2f"),
                        unit = "V",
                        color = when {
                            (engineData.batteryVoltage ?: 12.0) < 12.0 -> MaterialTheme.colorScheme.error
                            (engineData.batteryVoltage ?: 12.6) < 12.6 -> MaterialTheme.colorScheme.tertiary
                            else -> MaterialTheme.colorScheme.secondary
                        }
                    )
                }
                item {
                    GaugeCard(
                        label = "Pres. Rampa",
                        value = engineData.fuelRailPressure.fmt("%.0f"),
                        unit = "bar",
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }
    }
}

@Composable
fun GaugeCard(
    label: String,
    value: String,
    unit: String,
    color: Color
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = value,
                fontSize = 28.sp,
                fontWeight = FontWeight.Bold,
                color = color,
                textAlign = TextAlign.Center
            )
            Text(
                text = unit,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
