package com.karaokecast.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.edit
import com.karaokecast.player.Karaoke

/**
 * While the mic is live: keeps the screen on and asks for sustained CPU performance (avoids
 * thermal clock swings that cause audio glitches). The first time the mic starts, offers to take
 * the app off battery optimization so Android doesn't throttle or stop it in the background.
 */
@Composable
fun PerformanceSetup() {
    val ctx = LocalContext.current
    val activity = remember(ctx) { ctx.findActivity() }
    val micOn by Karaoke.mic.running.collectAsState()

    DisposableEffect(micOn, activity) {
        val w = activity?.window
        if (micOn && w != null) {
            w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            runCatching { w.setSustainedPerformanceMode(true) }
        }
        onDispose {
            if (w != null) {
                w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                runCatching { w.setSustainedPerformanceMode(false) }
            }
        }
    }

    var ask by remember { mutableStateOf(false) }
    LaunchedEffect(micOn) {
        if (micOn && !isUnrestricted(ctx) && !prefs(ctx).getBoolean(KEY_ASKED, false)) ask = true
    }
    if (ask) {
        AlertDialog(
            onDismissRequest = { ask = false; prefs(ctx).edit { putBoolean(KEY_ASKED, true) } },
            title = { Text("Keep the mic smooth") },
            text = {
                Text(
                    "Android may slow down or pause apps to save battery, which causes crackles or " +
                        "dropouts when the screen is off. Allow KaraokeCast to run without battery " +
                        "restrictions? You can change this later in the voice routing settings."
                )
            },
            confirmButton = {
                TextButton({
                    ask = false
                    prefs(ctx).edit { putBoolean(KEY_ASKED, true) }
                    requestUnrestricted(ctx)
                }) { Text("Allow") }
            },
            dismissButton = {
                TextButton({ ask = false; prefs(ctx).edit { putBoolean(KEY_ASKED, true) } }) { Text("Not now") }
            },
        )
    }
}

fun isUnrestricted(ctx: Context): Boolean =
    (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

/** Opens Android's "allow unrestricted battery use" prompt for this app. */
@SuppressLint("BatteryLife") // a live audio app is a listed acceptable use; not distributed via Play anyway
fun requestUnrestricted(ctx: Context) {
    val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}"))
    val fallback = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
    for (i in listOf(direct, fallback)) {
        if (runCatching { ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

private fun prefs(ctx: Context) = ctx.getSharedPreferences("performance", Context.MODE_PRIVATE)
private const val KEY_ASKED = "battery_asked"

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
