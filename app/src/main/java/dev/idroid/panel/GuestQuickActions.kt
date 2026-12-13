// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.idroid.panel.ui.theme.IdroidGlassBottom
import dev.idroid.panel.ui.theme.IdroidGlassLine
import dev.idroid.panel.ui.theme.IdroidGlassTop
import dev.idroid.panel.ui.theme.IdroidTextPrimary
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Guest quick actions glass sheet shared by the launcher shortcut and Settings entry. */
object GuestQuickActions {
    const val ACTION = "dev.idroid.panel.GUEST_QUICK_ACTIONS"

    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible

    @Volatile
    private var restarting = false

    @JvmStatic
    fun show() {
        if (!restarting) _visible.value = true
    }

    @JvmStatic
    fun close() {
        _visible.value = false
    }

    fun triggerGuestCommand(c: Context, command: Char) {
        if (!Installer.quickAction(c, command.code.toByte())) {
            Toast.makeText(c, R.string.nav_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    fun restartGuest(c: Context, onComplete: () -> Unit) {
        if (restarting) return
        restarting = true
        close()
        val app = c.applicationContext
        Thread({
            Kernel.restartPhone(app)
            restarting = false
            onComplete()
        }, "restart guest").start()
    }

    fun networkStatus(c: Context): String {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val n = cm?.getNetworkCapabilities(cm.activeNetwork)
            ?: return c.getString(R.string.nav_offline)
        var transport = when {
            n.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            n.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> c.getString(R.string.nav_mobile)
            n.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> c.getString(R.string.nav_ethernet)
            else -> c.getString(R.string.nav_network)
        }
        if (n.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transport += " · VPN"
        val quality = c.getString(
            if (n.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) R.string.nav_online
            else R.string.nav_limited
        )
        return "$transport · $quality"
    }
}

@Composable
fun GuestQuickActionsDialog(onRestarted: () -> Unit) {
    val visible by GuestQuickActions.visible.collectAsState()
    if (!visible) return

    val context = LocalContext.current
    var netText by remember { mutableStateOf("Android · ${GuestQuickActions.networkStatus(context)}") }
    var confirmRestart by remember { mutableStateOf(false) }

    LaunchedEffect(visible) {
        while (true) {
            netText = "Android · ${GuestQuickActions.networkStatus(context)}"
            delay(2000L)
        }
    }

    Dialog(onDismissRequest = { GuestQuickActions.close() }) {
        val sheetShape = RoundedCornerShape(24.dp)
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .width(206.dp)
                .clip(sheetShape)
                .background(Brush.verticalGradient(listOf(IdroidGlassTop, IdroidGlassBottom)))
                .border(1.dp, IdroidGlassLine, sheetShape)
                .padding(12.dp)
        ) {
            Text(
                text = netText,
                color = IdroidTextPrimary,
                style = MaterialTheme.typography.labelLarge,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuickActionTile(
                    iconRes = R.drawable.nav_assist,
                    label = stringResource(R.string.nav_enable_assist),
                    testTag = "quick_action_assist",
                    onClick = {
                        GuestQuickActions.close()
                        GuestQuickActions.triggerGuestCommand(context, 'E')
                    }
                )
                QuickActionTile(
                    iconRes = R.drawable.nav_control,
                    label = stringResource(R.string.nav_control_hint),
                    testTag = "quick_action_control",
                    onClick = {
                        GuestQuickActions.close()
                        GuestQuickActions.triggerGuestCommand(context, 'C')
                    },
                    onLongClick = {
                        GuestQuickActions.close()
                        GuestQuickActions.triggerGuestCommand(context, 'N')
                    }
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuickActionTile(
                    iconRes = R.drawable.nav_wifi,
                    label = stringResource(R.string.nav_wifi),
                    testTag = "quick_action_wifi",
                    onClick = {
                        GuestQuickActions.close()
                        GuestQuickActions.triggerGuestCommand(context, 'W')
                    }
                )
                QuickActionTile(
                    iconRes = R.drawable.nav_location,
                    label = stringResource(R.string.nav_location),
                    testTag = "quick_action_location",
                    onClick = {
                        GuestQuickActions.close()
                        GuestQuickActions.triggerGuestCommand(context, 'L')
                    }
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QuickActionTile(
                    iconRes = R.drawable.nav_switch,
                    label = stringResource(R.string.nav_switch),
                    testTag = "quick_action_settings",
                    onClick = {
                        GuestQuickActions.close()
                        context.startActivity(
                            Intent(context, SettingsActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                )
                HoldPowerTile(
                    onTapConfirm = { confirmRestart = true },
                    onHoldFired = {
                        GuestQuickActions.restartGuest(context, onRestarted)
                    }
                )
            }
            Spacer(Modifier.height(10.dp))
            val tileShape = RoundedCornerShape(14.dp)
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(tileShape)
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0x558F99A8), Color(0x50293442))
                        )
                    )
                    .border(1.dp, Color(0x88FFFFFF), tileShape)
                    .clickable {
                        GuestQuickActions.close()
                        context.startActivity(
                            Intent(context, GuestShareActivity::class.java)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                    .padding(horizontal = 10.dp, vertical = 12.dp)
                    .testTag("quick_action_share")
            ) {
                Text(
                    text = stringResource(R.string.share_title),
                    color = IdroidTextPrimary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }

    if (confirmRestart) {
        AlertDialog(
            onDismissRequest = { confirmRestart = false },
            text = { Text(stringResource(R.string.nav_confirm_restart)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmRestart = false
                        GuestQuickActions.restartGuest(context, onRestarted)
                    },
                    modifier = Modifier.testTag("confirm_restart_ok_button")
                ) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmRestart = false },
                    modifier = Modifier.testTag("confirm_restart_cancel_button")
                ) {
                    Text(stringResource(android.R.string.cancel))
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun QuickActionTile(
    iconRes: Int,
    label: String,
    testTag: String,
    onClick: () -> Unit,
    onLongClick: (() -> Unit)? = null
) {
    val shape = RoundedCornerShape(17.dp)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(width = 78.dp, height = 54.dp)
            .clip(shape)
            .background(Brush.linearGradient(listOf(Color(0x558F99A8), Color(0x50293442))))
            .border(1.dp, Color(0x88FFFFFF), shape)
            .combinedClickable(
                onClick = onClick,
                onLongClick = onLongClick
            )
            .testTag(testTag)
    ) {
        Icon(
            painter = painterResource(iconRes),
            contentDescription = label,
            tint = Color.Unspecified
        )
    }
}

@Composable
private fun HoldPowerTile(
    onTapConfirm: () -> Unit,
    onHoldFired: () -> Unit
) {
    val view = LocalView.current
    val shape = RoundedCornerShape(17.dp)
    var progress by remember { mutableFloatStateOf(0f) }

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(width = 78.dp, height = 54.dp)
            .clip(shape)
            .background(Brush.linearGradient(listOf(Color(0x666F4248), Color(0x60382026))))
            .border(1.dp, Color(0x88FFFFFF), shape)
            .clickable { onTapConfirm() }
            .pointerInput(Unit) {
                val holdMs = 1500L
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val start = System.nanoTime()
                    var fired = false
                    while (true) {
                        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
                        if (elapsedMs >= holdMs) {
                            progress = 1f
                            fired = true
                            break
                        }
                        progress = (elapsedMs.toFloat() / holdMs).coerceIn(0f, 1f)
                        val event = withTimeoutOrNull(16L) { awaitPointerEvent() }
                        if (event != null) {
                            val ch = event.changes.firstOrNull()
                            if (ch == null || !ch.pressed ||
                                ch.position.x < 0f || ch.position.y < 0f ||
                                ch.position.x >= size.width || ch.position.y >= size.height
                            ) {
                                break
                            }
                        }
                    }
                    progress = 0f
                    if (fired) {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        onHoldFired()
                    }
                }
            }
            .testTag("quick_action_restart")
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val radius = 19.dp.toPx()
            val stroke = 2.dp.toPx()
            drawCircle(
                color = Color(0x75FFA9A4),
                radius = radius,
                style = Stroke(width = stroke)
            )
            if (progress > 0f) {
                drawArc(
                    color = Color(0xFFFF766E),
                    startAngle = -90f,
                    sweepAngle = 360f * progress,
                    useCenter = false,
                    topLeft = androidx.compose.ui.geometry.Offset(
                        center.x - radius,
                        center.y - radius
                    ),
                    size = androidx.compose.ui.geometry.Size(radius * 2f, radius * 2f),
                    style = Stroke(width = stroke, cap = StrokeCap.Round)
                )
            }
        }
        Icon(
            painter = painterResource(R.drawable.nav_restart),
            contentDescription = stringResource(R.string.nav_restart),
            tint = Color(0xFFFF827C)
        )
    }
}
