package com.novavpn.app

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CloudDownload
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.Link
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.novavpn.app.model.CountryFilter
import com.novavpn.app.model.ServerNode
import com.novavpn.app.model.ServerRepository
import com.novavpn.app.network.ConfigFetcher
import com.novavpn.app.vpn.NovaVpnService
import com.novavpn.app.vpn.VpnState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var pendingServer: ServerNode? = null

    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            pendingServer?.let { startVpnService(it) }
        }
        pendingServer = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                MaterialTheme(
                    colorScheme = darkColorScheme(
                        primary = Color(0xFF38BDF8),
                        secondary = Color(0xFF34D399),
                        background = Color(0xFF070B14),
                        surface = Color(0xFF111827)
                    )
                ) {
                    NovaVpnScreen(
                        onConnectClick = { server -> requestAndConnect(server) },
                        onDisconnectClick = { stopVpnService() }
                    )
                }
            }
        }
    }

    private fun requestAndConnect(server: ServerNode) {
        val intent = VpnService.prepare(this)
        if (intent != null) {
            pendingServer = server
            vpnPermissionLauncher.launch(intent)
        } else {
            startVpnService(server)
        }
    }

    private fun startVpnService(server: ServerNode) {
        val serviceIntent = Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_CONNECT
            putExtra(NovaVpnService.EXTRA_SERVER_NAME, "${server.flagEmoji} ${server.countryFa}")
            putExtra(NovaVpnService.EXTRA_SERVER_CONFIG, server.rawConfig)
        }
        startForegroundService(serviceIntent)
    }

    private fun stopVpnService() {
        val serviceIntent = Intent(this, NovaVpnService::class.java).apply {
            action = NovaVpnService.ACTION_DISCONNECT
        }
        startService(serviceIntent)
    }
}

@Composable
fun NovaVpnScreen(
    onConnectClick: (ServerNode) -> Unit,
    onDisconnectClick: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val vpnState by NovaVpnService.vpnState.collectAsStateWithLifecycle()
    val lastError by NovaVpnService.lastError.collectAsStateWithLifecycle()

    var servers by remember { mutableStateOf(ServerRepository.loadCachedServers(context)) }
    var selectedFilter by remember { mutableStateOf(CountryFilter.ALL) }
    var selectedServer by remember { mutableStateOf(servers.first()) }
    var isFetching by remember { mutableStateOf(false) }
    var statusBanner by remember { mutableStateOf<String?>(null) }
    var showSourcesDialog by remember { mutableStateOf(false) }
    var connectedStartTime by remember { mutableLongStateOf(0L) }
    var elapsedSeconds by remember { mutableIntStateOf(0) }

    fun refreshFromGitHub() {
        if (isFetching) return
        scope.launch {
            isFetching = true
            statusBanner = "در حال دریافت سرورهای هلند، آلمان و آمریکا از گیت‌هاب..."
            val urls = ServerRepository.getSubscriptionUrls(context)
            val result = ConfigFetcher.fetchFromGitHub(urls)
            if (result.servers.isNotEmpty()) {
                statusBanner = "در حال تست پینگ ${result.servers.size} سرور..."
                val pinged = ConfigFetcher.measurePings(result.servers)
                    .sortedWith(compareBy<ServerNode> { it.pingMs < 0 }.thenBy { it.pingMs })
                servers = pinged
                selectedServer = pinged.first()
                ServerRepository.saveCachedServers(context, pinged)
                val nlCount = pinged.count { it.countryCode == "NL" }
                val deCount = pinged.count { it.countryCode == "DE" }
                val usCount = pinged.count { it.countryCode == "US" }
                statusBanner = "آپدیت شد: هلند ($nlCount) • آلمان ($deCount) • آمریکا ($usCount)"
            } else {
                statusBanner = result.errorMessage ?: "خطا در دریافت سرورها"
            }
            isFetching = false
        }
    }

    LaunchedEffect(Unit) {
        if (servers.all { it.id.startsWith("fallback_") }) {
            refreshFromGitHub()
        }
    }

    LaunchedEffect(lastError) {
        lastError?.let { statusBanner = it }
    }

    // Battery-friendly timer: only ticks while app is STARTED (visible)
    LaunchedEffect(vpnState) {
        if (vpnState == VpnState.CONNECTED) {
            if (connectedStartTime == 0L) connectedStartTime = System.currentTimeMillis()
            lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    elapsedSeconds = ((System.currentTimeMillis() - connectedStartTime) / 1000L).toInt()
                    delay(1000)
                }
            }
        } else {
            connectedStartTime = 0L
            elapsedSeconds = 0
        }
    }

    val filteredServers = remember(servers, selectedFilter) {
        if (selectedFilter == CountryFilter.ALL) servers
        else servers.filter { it.countryCode == selectedFilter.code }
    }

    val accentColor by animateColorAsState(
        targetValue = when (vpnState) {
            VpnState.CONNECTED -> Color(0xFF10B981)
            VpnState.CONNECTING -> Color(0xFFF59E0B)
            VpnState.DISCONNECTED -> Color(0xFF38BDF8)
        },
        animationSpec = tween(400),
        label = "accent"
    )

    // Only animate pulse when actively connecting/connected to save GPU & battery
    val pulseScale = if (vpnState != VpnState.DISCONNECTED) {
        val infiniteTransition = rememberInfiniteTransition(label = "pulse")
        infiniteTransition.animateFloat(
            initialValue = 1f,
            targetValue = 1.14f,
            animationSpec = infiniteRepeatable(
                animation = tween(1800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "pulseScale"
        ).value
    } else {
        1f
    }

    val bgGradient = remember {
        Brush.verticalGradient(
            colors = listOf(Color(0xFF070B14), Color(0xFF0F172A), Color(0xFF070B14))
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(bgGradient)
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            item(key = "header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(40.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(accentColor.copy(alpha = 0.15f))
                                .border(1.dp, accentColor.copy(alpha = 0.4f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Shield,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "NovaVPN",
                                color = Color.White,
                                fontSize = 19.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "هسته Xray بهینه (کم‌مصرف)",
                                color = Color(0xFF94A3B8),
                                fontSize = 11.sp
                            )
                        }
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { showSourcesDialog = true }) {
                            Icon(
                                imageVector = Icons.Rounded.Link,
                                contentDescription = "GitHub Sources",
                                tint = Color(0xFF94A3B8)
                            )
                        }
                        IconButton(
                            onClick = { refreshFromGitHub() },
                            enabled = !isFetching
                        ) {
                            if (isFetching) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    strokeWidth = 2.dp,
                                    color = Color(0xFF38BDF8)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.Rounded.Refresh,
                                    contentDescription = "Update Servers",
                                    tint = Color(0xFF38BDF8)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(22.dp))
            }

            item(key = "power_button") {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.size(192.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(164.dp)
                            .scale(pulseScale)
                            .clip(CircleShape)
                            .background(accentColor.copy(alpha = 0.10f))
                            .border(1.5.dp, accentColor.copy(alpha = 0.25f), CircleShape)
                    )

                    Box(
                        modifier = Modifier
                            .size(132.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.radialGradient(
                                    colors = listOf(
                                        accentColor.copy(alpha = 0.35f),
                                        Color(0xFF0F172A)
                                    )
                                )
                            )
                            .border(2.5.dp, accentColor, CircleShape)
                            .clickable {
                                if (vpnState == VpnState.DISCONNECTED) {
                                    onConnectClick(selectedServer)
                                } else {
                                    onDisconnectClick()
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                imageVector = Icons.Rounded.PowerSettingsNew,
                                contentDescription = "Connect",
                                tint = Color.White,
                                modifier = Modifier.size(44.dp)
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = when (vpnState) {
                                    VpnState.CONNECTED -> "قطع اتصال"
                                    VpnState.CONNECTING -> "در حال اتصال"
                                    VpnState.DISCONNECTED -> "اتصال"
                                },
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Text(
                    text = formatDuration(elapsedSeconds),
                    color = if (vpnState == VpnState.CONNECTED) Color.White else Color(0xFF64748B),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Light,
                    letterSpacing = 2.sp
                )

                Spacer(modifier = Modifier.height(4.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Rounded.Lock,
                        contentDescription = null,
                        tint = Color(0xFF64748B),
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "${selectedServer.flagEmoji} ${selectedServer.countryFa} • ${selectedServer.protocol}",
                        color = Color(0xFFCBD5E1),
                        fontSize = 13.sp
                    )
                }
            }

            if (statusBanner != null) {
                item(key = "banner") {
                    Spacer(modifier = Modifier.height(14.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = Color(0xFF111C30),
                        border = BorderStroke(1.dp, Color(0xFF1E3A5F))
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.CloudDownload,
                                contentDescription = null,
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = statusBanner ?: "",
                                color = Color(0xFFCBD5E1),
                                fontSize = 12.sp
                            )
                        }
                    }
                }
            }

            item(key = "filters") {
                Spacer(modifier = Modifier.height(18.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    CountryFilter.entries.forEach { filter ->
                        val count = if (filter == CountryFilter.ALL) servers.size
                        else servers.count { it.countryCode == filter.code }
                        val active = selectedFilter == filter
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (active) accentColor.copy(alpha = 0.2f) else Color(0xFF0E1525),
                            border = BorderStroke(
                                1.dp,
                                if (active) accentColor else Color(0xFF1E293B)
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(14.dp))
                                .clickable { selectedFilter = filter }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(text = filter.flagEmoji, fontSize = 14.sp)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "${filter.titleFa} ($count)",
                                    color = if (active) Color.White else Color(0xFF94A3B8),
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }

            if (filteredServers.isEmpty()) {
                item(key = "empty") {
                    Text(
                        text = "سروری برای این کشور یافت نشد. دکمه به‌روزرسانی را بزنید.",
                        color = Color(0xFF64748B),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(vertical = 24.dp)
                    )
                }
            } else {
                items(
                    items = filteredServers,
                    key = { it.id }
                ) { server ->
                    val isSelected = server.id == selectedServer.id
                    ServerCard(
                        server = server,
                        isSelected = isSelected,
                        accentColor = accentColor,
                        onClick = {
                            selectedServer = server
                            if (vpnState == VpnState.CONNECTED) {
                                onConnectClick(server)
                            }
                        },
                        onCopyConfig = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("VPN Config", server.rawConfig))
                            Toast.makeText(context, "کانفیگ کپی شد", Toast.LENGTH_SHORT).show()
                        }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                }
            }
        }
    }

    if (showSourcesDialog) {
        var urlsText by remember {
                        mutableStateOf(ServerRepository.getSubscriptionUrls(context).joinToString(separator = System.lineSeparator()))
        }
        AlertDialog(
            onDismissRequest = { showSourcesDialog = false },
            containerColor = Color(0xFF111827),
            title = {
                Text(
                    text = "منابع گیت‌هاب سرورهای رایگان",
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column {
                    Text(
                        text = "هر خط یک لینک Raw از گیت‌هاب وارد کنید (پشتیبانی از متن ساده و Base64):",
                        color = Color(0xFF94A3B8),
                        fontSize = 12.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    OutlinedTextField(
                        value = urlsText,
                        onValueChange = { urlsText = it },
                        singleLine = false,
                        maxLines = 6,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFF38BDF8),
                            unfocusedBorderColor = Color(0xFF334155),
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color(0xFFCBD5E1)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        ServerRepository.saveSubscriptionUrls(context, urlsText)
                        showSourcesDialog = false
                        refreshFromGitHub()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF38BDF8))
                ) {
                    Text("ذخیره و آپدیت", color = Color(0xFF070B14), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSourcesDialog = false }) {
                    Text("انصراف", color = Color(0xFF94A3B8))
                }
            }
        )
    }
}

@Composable
fun ServerCard(
    server: ServerNode,
    isSelected: Boolean,
    accentColor: Color,
    onClick: () -> Unit,
    onCopyConfig: () -> Unit
) {
    val pingText = when {
        server.pingMs > 0 -> "${server.pingMs} ms"
        server.pingMs == -2 -> "تایم‌اوت"
        else -> "--"
    }
    val pingColor = when {
        server.pingMs in 1..250 -> Color(0xFF10B981)
        server.pingMs in 251..600 -> Color(0xFFF59E0B)
        server.pingMs > 600 || server.pingMs == -2 -> Color(0xFFEF4444)
        else -> Color(0xFF64748B)
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .clickable { onClick() },
        shape = RoundedCornerShape(16.dp),
        color = if (isSelected) Color(0xFF162033) else Color(0xFF0E1525),
        border = BorderStroke(
            width = if (isSelected) 1.5.dp else 1.dp,
            color = if (isSelected) accentColor.copy(alpha = 0.75f) else Color(0xFF1E293B)
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xFF1E293B)),
                contentAlignment = Alignment.Center
            ) {
                Text(text = server.flagEmoji, fontSize = 22.sp)
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = server.label,
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "${server.countryFa} • ${server.protocol}",
                        color = Color(0xFF94A3B8),
                        fontSize = 11.sp
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = pingText,
                        color = pingColor,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            IconButton(onClick = onCopyConfig) {
                Icon(
                    imageVector = Icons.Rounded.ContentCopy,
                    contentDescription = "Copy Config",
                    tint = Color(0xFF94A3B8),
                    modifier = Modifier.size(18.dp)
                )
            }

            if (isSelected) {
                Icon(
                    imageVector = Icons.Rounded.CheckCircle,
                    contentDescription = "Selected",
                    tint = accentColor,
                    modifier = Modifier.size(20.dp)
                )
            }
        }
    }
}

private fun formatDuration(totalSeconds: Int): String {
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return String.format("%02d:%02d:%02d", hours, minutes, seconds)
}
