@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package org.rockupdater

import android.os.Build
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.WavyProgressIndicatorDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.util.Locale

sealed interface WatchState {
    data object Searching : WatchState
    data object NoPermission : WatchState
    data object BluetoothOff : WatchState
    /** DfuTarg is there: what it ran before isn't known */
    data object UpdateMode : WatchState
    data class Connected(val info: WatchInfo) : WatchState
}

/** The file being chosen; a good one goes to the saved ones. */
sealed interface FileState {
    data object None : FileState
    data object Checking : FileState
    data class Downloading(val name: String, val fraction: Float) : FileState
    data class Bad(val message: String) : FileState

    val busy get() = this == Checking || this is Downloading
}

/** What the releases repository has, and this app's own version. */
data class Online(val offers: Map<Os?, Offers> = emptyMap(), val app: String = "0", val looking: Boolean = false, val failed: Boolean = false)

private const val MIN_BATTERY = 20

@Composable
fun AppTheme(dark: Boolean = isSystemInDarkTheme(), dynamic: Boolean = true, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val colors = when {
        dynamic && Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialExpressiveTheme(colorScheme = colors) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface, content = content)
    }
}

@Composable
fun App(
    watch: WatchState, saved: Map<Os, Bundle>, file: FileState, update: UpdateState, resendAssets: Boolean, knownAssets: Long?, copies: Map<Os, String?>, lastSpeed: Float?,
    onPermission: () -> Unit, onTurnOn: () -> Unit, onPick: () -> Unit, onResendAssets: (Boolean) -> Unit,
    onStart: (Os, Boolean) -> Unit, onStop: () -> Unit, onClose: () -> Unit,
    online: Online = Online(), onLook: () -> Unit = {}, onDownload: (Release) -> Unit = {}, betas: Boolean = true, onBetas: (Boolean) -> Unit = {},
) {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
        AnimatedContent(update, Modifier.widthIn(max = 560.dp), contentKey = { it::class }, label = "screen") { state ->
            when (state) {
                UpdateState.Idle -> Home(watch, saved, file, resendAssets, knownAssets, copies, lastSpeed, onPermission, onTurnOn, onPick, onResendAssets, onStart, online, onLook, onDownload, betas, onBetas)
                is UpdateState.Running -> Updating(state.progress, onStop)
                is UpdateState.Done -> Finished(state, onClose)
                is UpdateState.Failed -> Failed(state.message, onClose)
            }
        }
    }
}

/* ---- Home ---- */

@Composable
private fun Home(
    watch: WatchState, saved: Map<Os, Bundle>, file: FileState, resendAssets: Boolean, knownAssets: Long?, copies: Map<Os, String?>, lastSpeed: Float?,
    onPermission: () -> Unit, onTurnOn: () -> Unit, onPick: () -> Unit, onResendAssets: (Boolean) -> Unit, onStart: (Os, Boolean) -> Unit,
    online: Online, onLook: () -> Unit, onDownload: (Release) -> Unit, betas: Boolean, onBetas: (Boolean) -> Unit,
) {
    val info = (watch as? WatchState.Connected)?.info
    val lowBattery = info?.battery != null && info.battery < MIN_BATTERY
    val ready = (info != null || watch == WatchState.UpdateMode) && !lowBattery && !file.busy
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Rock Updater", Modifier.padding(top = 24.dp, bottom = 4.dp), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
        WatchCard(watch, onPermission, onTurnOn)
        AnimatedVisibility(file != FileState.None) { FileCard(file) }
        val app = online.offers[null]?.shown(betas).orEmpty().filter { newer(it.version, online.app) }
        if (app.isNotEmpty()) Panel(MaterialTheme.colorScheme.tertiaryContainer) {
            Text("New Rock Updater", style = MaterialTheme.typography.titleLarge)
            Text("You have ${online.app}. Android asks before it installs.", Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodyMedium)
            app.forEach { OfferButton(it, online.app, !file.busy, onDownload) }
        }
        // The one on the watch first
        for (os in Os.entries.sortedByDescending { it == info?.os }) {
            val bundle = saved[os]
            // In update mode, with Espruino or an older firmware, the watch can't tell: then what this phone last installed counts
            val onWatch = info?.assetsCrc ?: knownAssets.takeIf { info?.os != Os.PEBBLE }
            val same = bundle != null && bundle.assetsCrc == onWatch
            SystemCard(os, bundle, info, ready, same, onWatch != null, resendAssets, copies[os], lastSpeed, !file.busy, onPick, onResendAssets, online.offers[os] ?: Offers(), betas, onDownload) {
                onStart(os, bundle?.assetsCrc != null && (!same || resendAssets))
            }
        }
        Text(
            if (lowBattery) "Charge the watch to at least $MIN_BATTERY % first." else "Apps and settings of both systems stay on the watch.",
            Modifier.fillMaxWidth().padding(top = 4.dp), textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Panel {
            Text("Versions", style = MaterialTheme.typography.titleLarge)
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                listOf("Latest", "Beta").forEachIndexed { i, name ->
                    SegmentedButton(betas == (i == 1), { onBetas(i == 1) }, SegmentedButtonDefaults.itemShape(i, 2)) { Text(name) }
                }
            }
            Text(
                if (betas) "Shows the newest builds too, before anyone has tried them on a watch." else "Shows only versions that were tried on a watch.",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            TextButton(onLook, Modifier.align(Alignment.CenterHorizontally), enabled = !online.looking) {
                Text(when { online.looking -> "Looking for new versions"; online.failed -> "No answer from GitHub. Try again"; else -> "Look for new versions" })
            }
        }
        var licences by rememberSaveable { mutableStateOf(false) }
        TextButton({ licences = true }, Modifier.align(Alignment.CenterHorizontally).padding(bottom = 12.dp)) { Text("About and licences") }
        if (licences) Licences { licences = false }
    }
}

@Composable
private fun Licences(onClose: () -> Unit) {
    val assets = LocalContext.current.assets
    val text = remember { assets.open("licences.txt").bufferedReader().readText() }
    AlertDialog(
        onClose, confirmButton = { TextButton(onClose) { Text("Close") } }, title = { Text("About and licences") },
        text = { Text(text, Modifier.verticalScroll(rememberScrollState()), style = MaterialTheme.typography.bodySmall) },
    )
}

private fun label(build: String, offers: Offers) = version(build) + if (build == offers.beta?.version) "  ·  Beta" else ""

/** A version to download. [have]: what the app has now */
@Composable
private fun OfferButton(release: Release, have: String?, enabled: Boolean, onDownload: (Release) -> Unit) {
    val verb = if (have != null && !newer(release.version, have)) "Go back to" else "Download"
    val text: @Composable RowScope.() -> Unit = { Text("$verb ${if (release.beta) "beta " else ""}${version(release.version)}  ·  ${size(release.size)}") }
    val modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)
    if (release.beta) {
        OutlinedButton({ onDownload(release) }, modifier, enabled, content = text)
        Text("Beta: passed all checks, but nobody has tried it on a watch yet.", Modifier.padding(start = 4.dp, bottom = 10.dp), style = MaterialTheme.typography.bodySmall)
    } else FilledTonalButton({ onDownload(release) }, modifier.padding(bottom = 10.dp), enabled, content = text)
}

/** One system: its saved file, and the button that puts it on the watch. */
@Composable
private fun SystemCard(
    os: Os, bundle: Bundle?, info: WatchInfo?, ready: Boolean, same: Boolean, known: Boolean, resend: Boolean, copy: String?, speed: Float?,
    canPick: Boolean, onPick: () -> Unit, onResend: (Boolean) -> Unit, offers: Offers, betas: Boolean, onDownload: (Release) -> Unit, onStart: () -> Unit,
) = Panel {
    val colors = MaterialTheme.colorScheme
    val here = info?.os == os
    Row(verticalAlignment = Alignment.CenterVertically) {
        Badge(if (here) R.drawable.ic_check else R.drawable.ic_folder, if (here) colors.primary else colors.secondaryContainer, if (here) colors.onPrimary else colors.onSecondaryContainer)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(os.title, style = MaterialTheme.typography.titleLarge)
            Text(
                when {
                    bundle == null && offers.shown(betas).isNotEmpty() -> "Not in this app yet."
                    bundle == null && offers.beta != null -> "Only a beta so far. Choose Beta below to see it."
                    bundle == null -> "No file yet. Choose ${os.example}."
                    here && info.firmware == bundle.build -> label(bundle.build, offers) + "\nThe watch already runs this version."
                    else -> label(bundle.build, offers) + "\nSaved in this app  ·  ${bundle.created}"
                },
                style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
            )
        }
        if (bundle != null) TextButton(onPick, enabled = canPick) { Text("Choose file") }
    }
    Spacer(Modifier.height(14.dp))
    offers.shown(betas).filter { it.version != bundle?.build }.forEach { OfferButton(it, bundle?.build, canPick, onDownload) }
    if (bundle == null) {
        FilledTonalButton(onPick, Modifier.fillMaxWidth().heightIn(min = 52.dp), enabled = canPick) { Text("Choose file", style = MaterialTheme.typography.titleMedium) }
        return@Panel
    }
    if (bundle.assetsCrc != null) {
        Row(Modifier.padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                when {
                    same && resend -> "Assets will be sent again"
                    same -> "Assets are already on the watch"
                    known -> "New assets will be sent too"
                    else -> "Assets will be sent too"
                } + "  ·  ${size(bundle.assetsSize)}",
                Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
            )
            if (same) TextButton({ onResend(!resend) }) { Text(if (resend) "Skip" else "Send again") }
        }
    }
    val way = wayFor(bundle, copy)
    if (way != Way.PLAIN) Text(
        if (way == Way.COPY) "This version is stored on the watch: no long transfer" else "The watch will keep a copy, so switching is quick later",
        Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.bodyMedium,
    )
    val time = speed?.let { progressAt(bundle, stepsFor(bundle.assetsCrc != null && (!same || resend), way), Step.RESTART, null, it).secondsLeft }
    Button(onStart, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = ready, shape = RoundedCornerShape(20.dp)) {
        val verb = when {
            info == null -> "Install"
            !here -> "Switch to"
            info.firmware == bundle.build -> "Reinstall"
            info.firmware != null && newer(info.firmware, bundle.build) -> "Go back to this"
            else -> "Update"
        }
        Text("$verb ${os.title}" + (time?.let { "  ·  ${duration(it)}" } ?: ""), style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun BigButton(text: String, enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth().heightIn(min = 64.dp), enabled = enabled, shape = RoundedCornerShape(24.dp)) {
        Text(text, style = MaterialTheme.typography.titleLarge)
    }

@Composable
private fun Panel(color: Color = MaterialTheme.colorScheme.surfaceContainerHigh, content: @Composable ColumnScope.() -> Unit) =
    Surface(Modifier.fillMaxWidth(), color = color, shape = RoundedCornerShape(28.dp)) { Column(Modifier.padding(20.dp), content = content) }

@Composable
private fun WatchCard(watch: WatchState, onPermission: () -> Unit, onTurnOn: () -> Unit) {
    val there = watch is WatchState.Connected || watch == WatchState.UpdateMode
    val colors = MaterialTheme.colorScheme
    Panel(if (there) colors.primaryContainer else colors.surfaceContainerHigh) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            WatchPicture(Modifier.size(84.dp, 120.dp), there)
            Spacer(Modifier.width(20.dp))
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                val (title, text) = when (watch) {
                    WatchState.Searching -> "Looking for your watch" to "Keep it nearby. With PebbleOS, connect it to the Pebble app."
                    WatchState.NoPermission -> "Allow Bluetooth" to "The app needs it to find and update your watch."
                    WatchState.BluetoothOff -> "Bluetooth is off" to "Turn it on to find your watch."
                    WatchState.UpdateMode -> "Ready in update mode" to "The watch is waiting. Choose which system to install."
                    is WatchState.Connected -> watch.info.name to
                        if (watch.info.assetsCrc != null || watch.info.os == Os.ESPRUINO) "Running ${watch.info.os.title}"
                        else "Running PebbleOS. This version can't restart by itself: you'll hold POWER once."
                }
                Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(4.dp))
                Text(text, style = MaterialTheme.typography.bodyMedium)
                if (watch is WatchState.Connected) {
                    val details = listOfNotNull(watch.info.battery?.let { "Battery $it %" }, watch.info.firmware?.let(::version))
                    if (details.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(details.joinToString("  ·  "), style = MaterialTheme.typography.labelLarge)
                    }
                }
                if (watch == WatchState.Searching) {
                    Spacer(Modifier.height(12.dp))
                    LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                }
                if (watch == WatchState.NoPermission || watch == WatchState.BluetoothOff) {
                    Spacer(Modifier.height(12.dp))
                    FilledTonalButton(if (watch == WatchState.NoPermission) onPermission else onTurnOn) {
                        Text(if (watch == WatchState.NoPermission) "Allow" else "Turn on")
                    }
                }
            }
        }
    }
}

@Composable
private fun FileCard(file: FileState) {
    val colors = MaterialTheme.colorScheme
    Panel(if (file is FileState.Bad) colors.errorContainer else colors.surfaceContainerHigh) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (file is FileState.Bad) Badge(R.drawable.ic_warning, colors.error, colors.onError) else LoadingIndicator(Modifier.size(44.dp))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }) {
                Text(if (file is FileState.Bad) "Can't use this file" else (file as? FileState.Downloading)?.let { "Downloading ${it.name}" } ?: "Checking the file", style = MaterialTheme.typography.titleLarge)
                if (file is FileState.Downloading) LinearWavyProgressIndicator({ file.fraction }, Modifier.fillMaxWidth().padding(top = 8.dp))
                else Text((file as? FileState.Bad)?.message ?: "Contents and checksums", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Badge(@DrawableRes icon: Int, color: Color, on: Color, size: Int = 44) =
    Box(Modifier.size(size.dp).background(color, CircleShape), contentAlignment = Alignment.Center) {
        Icon(painterResource(icon), null, Modifier.size((size * 0.55f).dp), tint = on)
    }

@Composable
private fun WatchPicture(modifier: Modifier, awake: Boolean) {
    val body = MaterialTheme.colorScheme.onSurface
    val strap = MaterialTheme.colorScheme.outline
    val light = MaterialTheme.colorScheme.primary
    Canvas(modifier) {
        val w = size.width; val h = size.height
        drawRoundRect(strap, Offset(w * .22f, 0f), Size(w * .56f, h), CornerRadius(w * .12f))
        drawRoundRect(body, Offset(w * .06f, h * .17f), Size(w * .88f, h * .66f), CornerRadius(w * .22f))
        drawRoundRect(Color.Black, Offset(w * .13f, h * .22f), Size(w * .74f, h * .56f), CornerRadius(w * .15f))
        // The Rock's two buttons
        for (y in listOf(.34f, .56f)) drawRoundRect(body, Offset(w * .95f, h * y), Size(w * .05f, h * .1f), CornerRadius(w * .02f))
        if (awake) {
            val c = Offset(w * .5f, h * .5f)
            drawCircle(light, w * .22f, c, style = Stroke(w * .035f))
            drawLine(Color.White, c, Offset(c.x, c.y - w * .14f), w * .035f)
            drawLine(Color.White, c, Offset(c.x + w * .1f, c.y + w * .04f), w * .035f)
        }
    }
}

/* ---- Updating ---- */

@Composable
private fun Updating(p: Progress, onStop: () -> Unit) {
    val overall by animateFloatAsState(p.overall, label = "overall")
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(32.dp))
            Box(contentAlignment = Alignment.Center) {
                val stroke = with(LocalDensity.current) { Stroke(12.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round) }
                CircularWavyProgressIndicator(
                    { overall }, Modifier.size(232.dp), stroke = stroke, trackStroke = stroke,
                    wavelength = 44.dp, gapSize = 8.dp,
                )
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${(overall * 100).toInt()} %", style = MaterialTheme.typography.displayMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (p.byHand != null) "Waiting for you" else p.secondsLeft?.let { "${duration(it)} left" } ?: "Working out the time",
                        style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(24.dp))
            Text(
                p.byHand?.let(::byHand) ?: doing(p), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center,
            )
            Spacer(Modifier.height(6.dp))
            Text(detail(p), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            Panel {
                p.steps.forEachIndexed { i, step ->
                    if (i > 0) Spacer(Modifier.height(14.dp))
                    StepRow(i + 1, step, p)
                }
            }
            Spacer(Modifier.height(12.dp))
        }
        Column(Modifier.fillMaxWidth().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Keep the watch close. You can leave this screen.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onStop) { Text("Stop update") }
        }
    }
}

@Composable
private fun StepRow(number: Int, step: Step, p: Progress) = Row(verticalAlignment = Alignment.CenterVertically) {
    val colors = MaterialTheme.colorScheme
    val current = step == p.step
    val done = p.steps.indexOf(step) < p.steps.indexOf(p.step)
    when {
        done -> Badge(R.drawable.ic_check, colors.primary, colors.onPrimary, 32)
        current && p.stepFraction == null -> LoadingIndicator(Modifier.size(32.dp))
        else -> Box(Modifier.size(32.dp).background(if (current) colors.primaryContainer else colors.surfaceContainerHighest, CircleShape), contentAlignment = Alignment.Center) {
            Text("$number", style = MaterialTheme.typography.labelLarge)
        }
    }
    Spacer(Modifier.width(16.dp))
    Column(Modifier.weight(1f)) {
        Text(
            step.title, style = MaterialTheme.typography.titleMedium, fontWeight = if (current) FontWeight.Bold else FontWeight.Normal,
            color = if (current || done) colors.onSurface else colors.onSurfaceVariant,
        )
        if (current && p.stepFraction != null) {
            Spacer(Modifier.height(6.dp))
            LinearWavyProgressIndicator({ p.stepFraction }, Modifier.fillMaxWidth(), amplitude = WavyProgressIndicatorDefaults.indicatorAmplitude)
        }
    }
    if (current && p.stepFraction != null) {
        Text("${(p.stepFraction * 100).toInt()} %", Modifier.padding(start = 12.dp), style = MaterialTheme.typography.labelLarge)
    }
}

private fun doing(p: Progress) = when (p.step) {
    Step.RESTART -> "Restarting the watch"
    Step.ASSETS -> "Sending assets"
    Step.INSTALL -> "Storing assets"
    Step.FIRMWARE -> "Sending firmware"
    Step.SWITCH -> "Asking for ${p.os.title}"
    Step.COPY -> "Installing ${p.os.title}"
    Step.VERIFY -> "Starting ${p.os.title}"
}

private fun detail(p: Progress) = when {
    p.byHand == Os.PEBBLE -> "Let go when the screen turns dark. The update then starts by itself."
    p.byHand != null -> "The update then starts by itself."
    p.step == Step.RESTART -> "It's going into update mode."
    p.step == Step.INSTALL -> "The watch copies them and checks every byte."
    p.step == Step.COPY -> "The watch does this by itself. Its screen shows a white bar."
    p.step == Step.VERIFY -> if (p.os == Os.PEBBLE) "Checking that it runs with the right assets." else "Waiting until it's running."
    else -> listOfNotNull(
        "${size(p.sent)} of ${size(p.size)}",
        p.speed?.let { String.format(Locale.US, "%.1f KB/s", it / 1024) },
        "try ${p.attempt} of 3".takeIf { p.attempt > 1 },
    ).joinToString("  ·  ")
}

/* ---- Result ---- */

@Composable
private fun Result(@DrawableRes icon: Int, color: Color, on: Color, title: String, text: String, button: String, onClick: () -> Unit) =
    Column(Modifier.fillMaxSize().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Badge(icon, color, on, 144)
            Spacer(Modifier.height(32.dp))
            Text(title, Modifier.semantics { liveRegion = LiveRegionMode.Assertive }, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(12.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge, textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        BigButton(button, onClick = onClick)
    }

@Composable
private fun Finished(state: UpdateState.Done, onClose: () -> Unit) = Result(
    R.drawable.ic_check, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimary,
    if (state.checked) "${state.os.title} is ready" else "Update sent",
    if (state.checked) "It's running. It took ${duration(state.seconds)}."
    else "Everything was sent, but the phone hasn't seen the watch yet, so the result isn't checked. Look at the watch" + if (state.os == Os.PEBBLE) ", then open the Pebble app." else ".",
    "Done", onClose,
)

@Composable
private fun Failed(message: String, onClose: () -> Unit) = Result(
    R.drawable.ic_warning, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer,
    "Update didn't finish", message, "Back", onClose,
)

fun duration(seconds: Int) = when {
    seconds < 60 -> "$seconds sec"
    else -> "${(seconds + 30) / 60} min"
}

/** "v4.48.0-001" is "4.48.0.001". Espruino counts its commits itself: "2v29.655-001" is "2v29.655", and only a fix of ours shows, as "2v29.655.002". Older builds "v4.48.0-1432-g7d2c7880e" and "2v29.655-1234abcd" are "4.48.0 (1432)" and "2v29.655 (1234abcd)" */
fun version(build: String) = Regex("v?([0-9v.]+)-(\\d{3,5})").matchEntire(build)?.groupValues?.let { (_, base, ours) -> if ('v' in base && ours == "001") base else "$base.$ours" }
    ?: Regex("v?([0-9v.]+)-(\\d+(?=-g)|[0-9a-f]{8})(-g[0-9a-f]+.*)?").matchEntire(build)?.let { "${it.groupValues[1]} (${it.groupValues[2]})" } ?: build

fun size(bytes: Long) = "${bytes / 1024} KB"
