package com.museumglasses.guide.ui.screens

import android.bluetooth.BluetoothAdapter
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.museumglasses.guide.container
import com.museumglasses.guide.glasses.FoundDevice
import com.museumglasses.guide.glasses.GlassesState
import com.museumglasses.guide.ui.components.GuideTopBar
import com.museumglasses.guide.ui.components.Hairline
import com.museumglasses.guide.ui.components.Notice
import com.museumglasses.guide.ui.components.PrimaryButton
import com.museumglasses.guide.ui.components.SecondaryButton
import com.museumglasses.guide.ui.theme.Palette
import com.museumglasses.guide.ui.util.glassesPermissions
import com.museumglasses.guide.ui.util.hasPermissions
import kotlinx.coroutines.launch

/** 目前只知道样机广播名 SZ-AIglass_xxxx；原厂 CID/BID/PID 取值拿到后可改为按型号过滤。 */
private val NAME_PREFIXES = listOf("SZ-AIglass")

@Composable
fun PairingScreen(onBack: () -> Unit) {
    val app = container()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val results by app.glasses.scanResults.collectAsState()
    val scanning by app.glasses.scanning.collectAsState()
    val state by app.glasses.state.collectAsState()
    var showAll by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var permissionVersion by remember { mutableStateOf(0) }

    val hasPerms = remember(permissionVersion) { context.hasPermissions(glassesPermissions()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        permissionVersion++
    }
    val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        permissionVersion++
    }

    fun scan() {
        error = null
        when {
            !hasPerms -> permissionLauncher.launch(glassesPermissions())
            !app.glasses.isBluetoothOn -> runCatching {
                enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            }.onFailure { error = "请先在系统设置中打开蓝牙" }
            else -> app.glasses.startScan(if (showAll) emptyList() else NAME_PREFIXES)
        }
    }

    DisposableEffect(Unit) { onDispose { app.glasses.stopScan() } }

    Column(Modifier.fillMaxSize()) {
        GuideTopBar("连接眼镜", onBack = onBack)
        LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp, vertical = 8.dp)) {
            item {
                Text("配对你的导览眼镜", style = MaterialTheme.typography.headlineMedium, color = Palette.Ink)
                Spacer(Modifier.height(8.dp))
                Text(
                    "请打开眼镜电源，并拔掉 USB 线。配对成功后，下次打开应用会自动连接。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Palette.InkSoft,
                )
                Spacer(Modifier.height(20.dp))

                val current = state
                if (current is GlassesState.Connected) {
                    Notice("已连接：${current.name}", "可以返回首页开始拍照讲解。")
                    Spacer(Modifier.height(12.dp))
                    SecondaryButton("断开连接", onClick = { app.glasses.disconnect() }, modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(24.dp))
                }
                if (!hasPerms) {
                    Notice("需要蓝牙与附近设备权限", "仅用于发现和连接眼镜。")
                    Spacer(Modifier.height(12.dp))
                }
                error?.let {
                    Notice("连接没有成功", it, isError = true)
                    Spacer(Modifier.height(12.dp))
                }

                PrimaryButton(
                    if (scanning) "正在搜索…" else if (!hasPerms) "授予权限" else "搜索眼镜",
                    onClick = ::scan,
                    enabled = !scanning && current !is GlassesState.Connecting,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "显示附近全部蓝牙设备",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Palette.InkSoft,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(
                        checked = showAll,
                        onCheckedChange = { showAll = it },
                        colors = SwitchDefaults.colors(checkedTrackColor = Palette.Bronze),
                    )
                }
                Spacer(Modifier.height(16.dp))
                Hairline()
            }
            items(results, key = { it.mac }) { d ->
                DeviceRow(d, connecting = (state as? GlassesState.Connecting)?.name == d.name) {
                    scope.launch {
                        error = null
                        try {
                            app.glasses.connect(d)
                            app.settings.rememberGlasses(d.mac, d.name)
                        } catch (e: Exception) {
                            error = e.message ?: "连接失败，请靠近眼镜后重试"
                        }
                    }
                }
                Hairline()
            }
            if (results.isEmpty() && !scanning) {
                item {
                    Text(
                        "没有找到眼镜时：确认眼镜已开机、蓝牙已打开；Android 10/11 还需要打开系统定位开关。",
                        modifier = Modifier.padding(vertical = 20.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = Palette.InkFaint,
                    )
                }
            }
        }
    }
}

@Composable
private fun DeviceRow(d: FoundDevice, connecting: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(enabled = !connecting, onClick = onClick)
            .padding(vertical = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(d.name, style = MaterialTheme.typography.titleMedium, color = Palette.Ink)
            Text("信号 ${d.rssi} dBm", style = MaterialTheme.typography.bodySmall, color = Palette.InkFaint)
        }
        Text(if (connecting) "连接中…" else "连接", style = MaterialTheme.typography.labelLarge, color = Palette.Bronze)
    }
}
