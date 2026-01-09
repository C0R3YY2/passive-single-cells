package com.example.single_cell_advertising_packet_for_adc_temp_2

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import com.example.single_cell_advertising_packet_for_adc_temp_2.ui.theme.Single_Cell_Advertising_Packet_for_ADC_TEMP_2Theme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// Enum to manage the display state of the circle
enum class DisplayMode {
    FULL,
    TEMPERATURE,
    VOLTAGE,
    TIME
}

// Data class to hold the state for a device
data class DeviceState(
    var adcValue: String = "--",
    var rawVoltage: Double = 0.0,
    var tempValue: String = "--",
    var rawTemp: Double = 0.0, // Raw temperature value
    var timeDeltaMs: Long = 0L,
    var lastPacketTimestamp: Long = 0L
)

class MainActivity : ComponentActivity() {

    // Interval after which scanning is restarted
    private val SCAN_RESTART_INTERVAL_MS = 10000L
    private var scanRestartJob: Job? = null

    // OPTIMIZATION 1: Use mutableStateMapOf instead of replacing the whole Map.
    // This prevents creating thousands of Map objects and triggering Garbage Collection pauses.
    private val deviceStates = mutableStateMapOf<String, DeviceState>()

    // Define the target BLE device addresses as constants
    companion object {
        const val DEVICE_ADDRESS_1 = "00:8D:DC:0F:35:A8" //passive tag 1 on single cell (mark gave me)
        const val DEVICE_ADDRESS_ACTIVE = "01:8D:DC:0F:35:A8" //passive tag 2 on single cell (mark gave me)

        val GRID_DEVICE_ADDRESSES = listOf(
            "12:34:56:78:9A:BC",
            "58:35:0F:DC:8D:A8",
            "58:35:0F:DC:8D:0A",
            "58:35:0F:DC:8D:FA",
            "58:35:0F:DC:8D:8A",
            "58:35:0F:DC:8D:9B"
        )

        // Group of addresses that use the second parsing algorithm
        val DEVICE_GROUP_2_ADDRESSES = listOf(DEVICE_ADDRESS_ACTIVE) + GRID_DEVICE_ADDRESSES
    }

    // Combine all addresses into a single list for scanning and UI
    private val targetDeviceAddresses = (listOf(DEVICE_ADDRESS_1) + DEVICE_GROUP_2_ADDRESSES).distinct()

    private val bluetoothAdapter: BluetoothAdapter? by lazy { BluetoothAdapter.getDefaultAdapter() }
    private val permissionsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { results ->
            if (results.values.all { it }) {
                startScan()
            }
        }

    private fun arePermissionsGranted(): Boolean {
        return ActivityCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_SCAN
        ) == PackageManager.PERMISSION_GRANTED &&
                ActivityCompat.checkSelfPermission(
                    this,
                    Manifest.permission.BLUETOOTH_CONNECT
                ) == PackageManager.PERMISSION_GRANTED &&
                ActivityCompat.checkSelfPermission(
                    this,
                    Manifest.permission.ACCESS_FINE_LOCATION
                ) == PackageManager.PERMISSION_GRANTED
    }

    // --- Conversion functions for DEVICE_ADDRESS_1 ---
    private fun convertAdcToVoltage_Addr1(bytes: List<Byte>): Pair<String, Double> {
        // Voltage uses bytes at index 28 (LSB) and 29 (MSB).
        val adcLsb = bytes[28].toInt() and 0xFF
        val adcMsb = bytes[29].toInt() and 0xFF
        val adcValue = (adcMsb shl 8) or adcLsb
        val voltageInVolts = adcValue / 1000.0 * (178.0 + 150.0) / (150.0)
        val formattedString = String.format("%.3f V", voltageInVolts)
        return formattedString to voltageInVolts
    }

    private fun convertToTemperature_Addr1(bytes: List<Byte>): Pair<String, Double> {
        // Temperature uses bytes at index 26 (LSB) and 27 (MSB).
        val tempLsb = bytes[26].toInt() and 0xFF
        val tempMsb = bytes[27].toInt() and 0xFF
        val tempValue = (tempMsb shl 8) or tempLsb
        val tempCelsius = -45.0 + (175.0 * tempValue / 65535.0)
        val formattedString = String.format("%.2f°C", tempCelsius)
        return formattedString to tempCelsius
    }

    // --- Conversion functions for DEVICE_GROUP_2_ADDRESSES ---
    private fun convertAdcToVoltage_Group2(bytes: List<Byte>): Pair<String, Double> {
        val adcMsb = bytes[0].toInt() and 0xFF
        val adcLsb = bytes[1].toInt() and 0xFF
        val adcValue = (adcMsb shl 8) or adcLsb
        val voltageInVolts = adcValue / 1000.0 * (178.0 + 150.0) / (150.0)
        val formattedString = String.format("%.3f V", voltageInVolts)
        return formattedString to voltageInVolts
    }

    private fun convertToTemperature_Group2(bytes: List<Byte>): Pair<String, Double> {
        val tempMsb = bytes[2].toInt() and 0xFF
        val tempLsb = bytes[3].toInt() and 0xFF
        val tempValue = (tempMsb shl 8) or tempLsb
        val tempCelsius = -45.0 + (175.0 * tempValue / 65535.0)
        val formattedString = String.format("%.2f°C", tempCelsius)
        return formattedString to tempCelsius
    }

    private val scanResults = MutableSharedFlow<ScanResult>(extraBufferCapacity = 64)

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            if (targetDeviceAddresses.contains(result.device.address)) {
                scanResults.tryEmit(result)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Initialize states (clear first to be safe, then add defaults)
        deviceStates.clear()
        targetDeviceAddresses.forEach { deviceStates[it] = DeviceState() }

        // OPTIMIZATION 3: Run parsing on Default dispatcher (background thread)
        lifecycleScope.launch(Dispatchers.Default) {
            scanResults
                .conflate() // OPTIMIZATION 2: Drop older packets if UI is busy
                .collect { result ->
                    val deviceAddress = result.device.address

                    // Safe to read from concurrent map
                    val currentState = deviceStates[deviceAddress] ?: return@collect

                    val currentTime = System.currentTimeMillis()
                    val lastTimestamp = currentState.lastPacketTimestamp
                    val timeDeltaMs = if (lastTimestamp != 0L) currentTime - lastTimestamp else 0L

                    val bytes = result.scanRecord?.bytes?.toList() ?: return@collect

                    // Parsing logic (same as before)
                    val (formattedVoltage, rawVoltage) = when {
                        deviceAddress == DEVICE_ADDRESS_1 -> {
                            if (bytes.size < 30) return@collect
                            convertAdcToVoltage_Addr1(bytes)
                        }
                        deviceAddress in DEVICE_GROUP_2_ADDRESSES -> {
                            if (bytes.size < 4) return@collect
                            convertAdcToVoltage_Group2(bytes)
                        }
                        else -> return@collect
                    }

                    val (formattedTemp, rawTemp) = when {
                        deviceAddress == DEVICE_ADDRESS_1 -> {
                            if (bytes.size < 30) return@collect
                            convertToTemperature_Addr1(bytes)
                        }
                        deviceAddress in DEVICE_GROUP_2_ADDRESSES -> {
                            if (bytes.size < 4) return@collect
                            convertToTemperature_Group2(bytes)
                        }
                        else -> return@collect
                    }

                    // Create the new state object
                    val newState = currentState.copy(
                        adcValue = formattedVoltage,
                        rawVoltage = rawVoltage,
                        tempValue = formattedTemp,
                        rawTemp = rawTemp,
                        timeDeltaMs = timeDeltaMs,
                        lastPacketTimestamp = currentTime
                    )

                    // Switch to Main thread ONLY to update the map
                    withContext(Dispatchers.Main) {
                        deviceStates[deviceAddress] = newState
                    }
                }
        }

        if (arePermissionsGranted()) {
            startScan()
        } else {
            permissionsLauncher.launch(
                arrayOf(
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT,
                    Manifest.permission.ACCESS_FINE_LOCATION
                )
            )
        }

        setContent {
            Single_Cell_Advertising_Packet_for_ADC_TEMP_2Theme {
                var selectedDeviceAddress by remember { mutableStateOf(targetDeviceAddresses.first()) }
                var displayMode by remember { mutableStateOf(DisplayMode.FULL) }
                val selectedDeviceState = deviceStates[selectedDeviceAddress] ?: DeviceState()
                var showDeviceSelectionMenu by remember { mutableStateOf(false) }

                Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.White)
                            .padding(innerPadding)
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {

                        // Box to anchor the dropdown menu to the button
                        Box(modifier = Modifier.wrapContentSize(Alignment.TopCenter)) {
                            Button(onClick = { showDeviceSelectionMenu = true }) {
                                Text("Select a Device")
                            }

                            DropdownMenu(
                                expanded = showDeviceSelectionMenu,
                                onDismissRequest = { showDeviceSelectionMenu = false }
                            ) {
                                targetDeviceAddresses.forEach { deviceAddress ->
                                    val isSelected = deviceAddress == selectedDeviceAddress
                                    val itemModifier = if (isSelected) {
                                        Modifier.background(Color(0xFFD8BFFF)) // Purple highlight
                                    } else {
                                        Modifier
                                    }
                                    val textColor = if (isSelected) {
                                        Color.Black
                                    } else {
                                        Color.Unspecified // Use default text color
                                    }

                                    DropdownMenuItem(
                                        text = { Text(deviceAddress, color = textColor) },
                                        onClick = {
                                            selectedDeviceAddress = deviceAddress
                                            showDeviceSelectionMenu = false
                                        },
                                        modifier = itemModifier
                                    )
                                }
                            }
                        }

                        // The main container for the central part of the screen.
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    displayMode = DisplayMode.FULL
                                }
                        ) {
                            // Position the top element differently and independently based on the selected device.
                            when (selectedDeviceAddress) {
                                DEVICE_ADDRESS_1, DEVICE_ADDRESS_ACTIVE -> {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .padding(top = 60.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = if (selectedDeviceAddress == DEVICE_ADDRESS_1) "Passive" else "Active",
                                            fontSize = 48.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.Gray
                                        )
                                    }
                                }
                                in GRID_DEVICE_ADDRESSES -> {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .padding(top = 60.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        MultiCellGrid(
                                            allDeviceStates = deviceStates,
                                            gridAddresses = GRID_DEVICE_ADDRESSES,
                                            selectedAddress = selectedDeviceAddress
                                        )
                                    }
                                }
                            }

                            // The main circle, perfectly centered within the parent Box.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .aspectRatio(1f)
                                    .align(Alignment.Center),
                                contentAlignment = Alignment.Center
                            ) {
                                DeviceCircle(device = selectedDeviceState, displayMode = displayMode)
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 16.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly
                        ) {
                            Button(onClick = { displayMode = DisplayMode.TEMPERATURE }) {
                                Text("Temperature")
                            }
                            Button(onClick = { displayMode = DisplayMode.VOLTAGE }) {
                                Text("Voltage")
                            }
                            Button(onClick = { displayMode = DisplayMode.TIME }) {
                                Text("Time")
                            }
                        }
                    }
                }
            }
        }
    }

    private fun startScan() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
            val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
            val filters = targetDeviceAddresses.map { address ->
                ScanFilter.Builder().setDeviceAddress(address).build()
            }
            // MODIFIED: Aggressive scan settings for rapid packet processing
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
                .setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
                .setReportDelay(0)
                .build()
            scanner.startScan(filters, settings, scanCallback)

            scanRestartJob?.cancel()
            scanRestartJob = lifecycleScope.launch {
                delay(SCAN_RESTART_INTERVAL_MS)
                restartScan()
            }
        }
    }

    private fun restartScan() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
            val scanner = bluetoothAdapter?.bluetoothLeScanner ?: return
            scanner.stopScan(scanCallback)
            startScan()
        }
    }

    private fun stopScan() {
        if (ActivityCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED) {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(scanCallback)
            scanRestartJob?.cancel()
        }
    }

    override fun onDestroy() {
        stopScan()
        super.onDestroy()
    }
}


@Composable
fun DeviceListItem(address: String, isSelected: Boolean, onClick: () -> Unit) {
    val backgroundColor = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
    val textColor = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant
    val shortAddress = "..." + address.takeLast(8)

    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(12.dp))
            .background(backgroundColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text(
            text = shortAddress,
            color = textColor,
            fontWeight = FontWeight.SemiBold,
            style = MaterialTheme.typography.bodyMedium
        )
    }
}

private fun getGradientColor(factor: Float): Color {
    val colors = listOf(
        Color.Blue,
        Color(0f, 1f, 1f), // Turquoise
        Color.Green,
        Color.Yellow,
        Color(1f, 0.647f, 0f), // Orange
        Color.Red
    )
    val stops = listOf(0.0f, 0.2f, 0.4f, 0.6f, 0.8f, 1.0f)

    return when {
        factor <= stops.first() -> colors.first()
        factor >= stops.last() -> colors.last()
        else -> {
            val end = stops.indexOfFirst { it >= factor }
            val start = end - 1
            val startStop = stops[start]
            val endStop = stops[end]
            val startColor = colors[start]
            val endColor = colors[end]
            val localFactor = (factor - startStop) / (endStop - startStop)
            Color(
                red = startColor.red + localFactor * (endColor.red - startColor.red),
                green = startColor.green + localFactor * (endColor.green - startColor.green),
                blue = startColor.blue + localFactor * (endColor.blue - startColor.blue)
            )
        }
    }
}

@Composable
fun MultiCellGrid(
    allDeviceStates: Map<String, DeviceState>,
    gridAddresses: List<String>,
    selectedAddress: String
) {
    // We expect exactly 6 addresses for a 3x2 grid
    if (gridAddresses.size != 6) return

    Row(
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left Column
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[0]] ?: DeviceState(),
                isShaded = gridAddresses[0] == selectedAddress
            )
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[2]] ?: DeviceState(),
                isShaded = gridAddresses[2] == selectedAddress
            )
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[4]] ?: DeviceState(),
                isShaded = gridAddresses[4] == selectedAddress
            )
        }
        // Right Column
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[1]] ?: DeviceState(),
                isShaded = gridAddresses[1] == selectedAddress
            )
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[3]] ?: DeviceState(),
                isShaded = gridAddresses[3] == selectedAddress
            )
            SmallStatusCircle(
                deviceState = allDeviceStates[gridAddresses[5]] ?: DeviceState(),
                isShaded = gridAddresses[5] == selectedAddress
            )
        }
    }
}

@Composable
fun SmallStatusCircle(
    deviceState: DeviceState,
    isShaded: Boolean,
    modifier: Modifier = Modifier
) {
    val backgroundColor = if (isShaded) Color.Black else Color.White
    Box(
        modifier = modifier
            .size(15.dp)
            .background(backgroundColor, CircleShape)
            .border(3.dp, Color.Black, CircleShape),
        contentAlignment = Alignment.Center
    ) {
    }
}


@Composable
fun DeviceCircle(device: DeviceState, displayMode: DisplayMode, modifier: Modifier = Modifier) {
    val elapsedTime by produceState(initialValue = 0L, key1 = device.lastPacketTimestamp) {
        if (device.lastPacketTimestamp > 0) {
            while (true) {
                value = System.currentTimeMillis() - device.lastPacketTimestamp
                delay(33)
            }
        } else {
            value = 0L
        }
    }

    val backgroundColor = when (displayMode) {
        DisplayMode.TIME -> {
            val maxTimeForGradientMs = 1000f
            val colorFactor = (1.0f - (elapsedTime.toFloat() / maxTimeForGradientMs)).coerceIn(0f, 1f)
            Color(red = colorFactor, green = colorFactor, blue = colorFactor)
        }
        DisplayMode.VOLTAGE -> {
            val factor = ((device.rawVoltage - 3.2) / (4.2 - 3.2)).coerceIn(0.0, 1.0).toFloat()
            getGradientColor(factor)
        }
        DisplayMode.TEMPERATURE -> {
            val factor = ((device.rawTemp - 25.0) / (35.0 - 25.0)).coerceIn(0.0, 1.0).toFloat()
            getGradientColor(factor)
        }
        DisplayMode.FULL -> Color.Transparent
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .aspectRatio(1f)
            .background(backgroundColor, CircleShape)
            .border(4.dp, Color.Black, CircleShape)
            .padding(16.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            val textColor = when(displayMode) {
                DisplayMode.TIME -> if ((1.0f - (elapsedTime.toFloat() / 1000f)).coerceIn(0f, 1f) < 0.5f) Color.White else Color.Black
                else -> Color.Black
            }

            when (displayMode) {
                DisplayMode.FULL -> {
                    val fontSize = 48.sp
                    Text(
                        text = device.adcValue,
                        color = Color.Black,
                        fontSize = fontSize,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = device.tempValue,
                        color = Color.Black,
                        fontSize = fontSize,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(16.dp))
                    Text(
                        text = "${device.timeDeltaMs} ms",
                        color = Color.Black,
                        fontSize = fontSize,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                DisplayMode.VOLTAGE -> {
                    Text(
                        text = device.adcValue,
                        color = textColor,
                        fontSize = 64.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                DisplayMode.TEMPERATURE -> {
                    Text(
                        text = device.tempValue,
                        color = textColor,
                        fontSize = 64.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                DisplayMode.TIME -> {
                    Text(
                        text = "${device.timeDeltaMs} ms",
                        color = textColor,
                        fontSize = 64.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}