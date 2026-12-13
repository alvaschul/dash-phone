package cloud.alvaschul.dashphone

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.RuntimeShader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.chrisbanes.haze.HazeState
import dev.chrisbanes.haze.HazeStyle
import dev.chrisbanes.haze.haze
import dev.chrisbanes.haze.hazeChild
import kotlinx.coroutines.delay
import java.security.SecureRandom
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Dash Phone v1.1 UI — Jetpack Compose + Material3 liquid glass.
 *
 * Design references (design_reference_library): liquid-glass-ui (real
 * refraction feel, springs that stop at rest, reduced-motion respected) and
 * 60fps-design (one or two delightful details per surface, springy press
 * feedback). Adapted to native Compose: AGSL aurora shader (API 33+),
 * Haze backdrop blur through the panels, specular rims that lean with
 * device tilt, spring entry choreography, living PAUSE glow, connection
 * orb. All control logic (accessibility / WS / relay) is untouched Java.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        PhoneService.start(this)
        ConnectionManager.get().start(this)
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 43)
        }
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF8AB4FF),
                    background = Color(0xFF070B20),
                    surface = Color(0xFF101736),
                    onBackground = Color.White,
                    onSurface = Color.White,
                )
            ) {
                DashPhoneScreen()
            }
        }
    }
}

private data class UiState(
    val paused: Boolean = false,
    val connected: Boolean = false,
    val pairing: Boolean = false,
    val url: String = "",
    val accessibility: Boolean = false,
    val notifications: Boolean = false,
    val screenshotReady: Boolean = false,
    val batteryExempt: Boolean = false,
    val tokenStored: Boolean = false,
    val logLines: List<String> = emptyList(),
)

private fun readState(ctx: Context): UiState {
    val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
    return UiState(
        paused = Prefs.paused(ctx),
        connected = ConnectionManager.get().isConnected,
        pairing = ConnectionManager.get().isPairing,
        url = Prefs.url(ctx),
        accessibility = DashAccessibilityService.instance != null,
        notifications = DashNotificationListener.instance != null,
        screenshotReady = ScreenshotManager.get().isReady,
        batteryExempt = pm?.isIgnoringBatteryOptimizations(ctx.packageName) == true,
        tokenStored = Prefs.token(ctx).isNotEmpty(),
        logLines = LogStore.dump().lines().filter { it.isNotBlank() }.reversed(),
    )
}

@Composable
private fun DashPhoneScreen() {
    val ctx = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val motion = remember {
        Settings.Global.getFloat(
            ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f
        ) != 0f
    }

    var state by remember { mutableStateOf(readState(ctx)) }
    var active by remember { mutableStateOf(true) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, event ->
            active = event == Lifecycle.Event.ON_RESUME ||
                event == Lifecycle.Event.ON_START
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    // Poll only while foregrounded — animations and polling both rest
    // when the app is backgrounded (battery + 60fps budget).
    LaunchedEffect(active) {
        while (active) {
            state = readState(ctx)
            delay(1000)
        }
    }
    fun refresh() { state = readState(ctx) }

    val hazeState = remember { HazeState() }
    val tilt = rememberTilt(motion)

    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }

    Box(Modifier.fillMaxSize().background(Color(0xFF070B20))) {
        AuroraBackdrop(motion = motion, active = active,
            modifier = Modifier.fillMaxSize().haze(hazeState))

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 18.dp, end = 18.dp, top = 12.dp, bottom = 36.dp
            ),
        ) {
            item(key = "header") {
                Column(
                    Modifier.statusBarsPadding().entry(0, entered, motion)
                        .padding(top = 16.dp, bottom = 18.dp)
                ) {
                    Text(
                        "Dash Phone",
                        fontSize = 38.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        letterSpacing = (-0.5).sp,
                    )
                    Text(
                        "Your phone, controlled by Dash through your relay.",
                        fontSize = 15.sp,
                        color = Color(0xD9CDDAFF),
                        modifier = Modifier.padding(top = 2.dp),
                    )
                }
            }

            item(key = "status") {
                GlassPanel(hazeState, tilt, Modifier.entry(1, entered, motion)) {
                    SectionLabel("STATUS")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ConnectionOrb(
                            connected = state.connected,
                            pairing = state.pairing,
                            paused = state.paused,
                            motion = motion && active,
                        )
                        Spacer(Modifier.size(14.dp))
                        Column {
                            AnimatedContent(
                                targetState = when {
                                    state.paused -> "PAUSED — commands refused"
                                    state.connected -> "Connected to relay"
                                    state.pairing -> "Pairing… waiting for relay"
                                    else -> "Disconnected"
                                },
                                transitionSpec = {
                                    (slideInVertically { it / 2 } + fadeIn()) togetherWith
                                        (slideOutVertically { -it / 2 } + fadeOut())
                                },
                                label = "statusText",
                            ) { label ->
                                Text(
                                    label,
                                    fontSize = 18.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = when {
                                        state.paused -> Color(0xFFFFAAAA)
                                        state.connected -> Color(0xFFA7F3D0)
                                        else -> Color.White
                                    },
                                )
                            }
                            Text(
                                state.url,
                                fontSize = 13.sp,
                                color = Color(0xB3CDDAFF),
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                    }
                }
            }

            item(key = "kill") {
                GlassPanel(hazeState, tilt, Modifier.entry(2, entered, motion)) {
                    SectionLabel("KILL SWITCH")
                    PauseSlab(paused = state.paused, motion = motion && active) {
                        val now = !Prefs.paused(ctx)
                        Prefs.setPaused(ctx, now)
                        LogStore.add(
                            if (now) "PAUSED by user — all commands refused"
                            else "Resumed by user"
                        )
                        ConnectionManager.get().sendStatus()
                        PhoneService.refreshNotification()
                        refresh()
                    }
                    Text(
                        "Paused = Dash is refused every command except status. " +
                            "Instant, and it survives reboot.",
                        fontSize = 13.sp,
                        color = Color(0xD9EEF4FF),
                        modifier = Modifier.padding(top = 10.dp),
                    )
                }
            }

            item(key = "relay") {
                RelayPanel(hazeState, tilt, motion, state,
                    Modifier.entry(3, entered, motion), ::refresh)
            }

            item(key = "permissions") {
                PermissionsPanel(hazeState, tilt, motion, state,
                    Modifier.entry(4, entered, motion), ::refresh)
            }

            item(key = "log-header") {
                GlassPanel(
                    hazeState, tilt,
                    Modifier.entry(5, entered, motion),
                    bottomPadding = 6.dp,
                ) {
                    SectionLabel("LOG — LAST 50, NEWEST FIRST")
                    if (state.logLines.isEmpty()) {
                        Text("(nothing yet)", color = Color(0xB3CDDAFF), fontSize = 13.sp)
                    }
                }
            }

            // Log lines slide in with spring placement as commands land.
            items(
                items = state.logLines.mapIndexed { i, line ->
                    val occurrence = state.logLines.subList(0, i).count { it == line }
                    "$line#$occurrence" to line
                },
                key = { it.first },
            ) { (_, line) ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp)
                        .animateItem(
                            fadeInSpec = if (motion) tween(350) else null,
                            placementSpec = if (motion) spring(
                                dampingRatio = Spring.DampingRatioLowBouncy,
                                stiffness = Spring.StiffnessMediumLow,
                            ) else null,
                            fadeOutSpec = if (motion) tween(200) else null,
                        )
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.White.copy(alpha = 0.05f))
                        .border(
                            1.dp, Color.White.copy(alpha = 0.10f),
                            RoundedCornerShape(14.dp)
                        )
                        .padding(horizontal = 14.dp, vertical = 9.dp)
                ) {
                    Text(
                        line,
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        color = Color(0xE1DCE6FF),
                    )
                }
                Spacer(Modifier.height(6.dp))
            }

            item(key = "footer") {
                Spacer(Modifier.navigationBarsPadding().height(8.dp))
            }
        }
    }
}

// ---------------------------------------------------------------- panels --

@Composable
private fun RelayPanel(
    hazeState: HazeState,
    tilt: State<Offset>,
    motion: Boolean,
    state: UiState,
    modifier: Modifier,
    refresh: () -> Unit,
) {
    val ctx = LocalContext.current
    var url by rememberSaveable { mutableStateOf(Prefs.url(ctx)) }
    var token by rememberSaveable { mutableStateOf("") }
    var pairCode by rememberSaveable { mutableStateOf<String?>(null) }

    GlassPanel(hazeState, tilt, modifier) {
        SectionLabel("RELAY")
        FieldLabel("Relay URL")
        GlassField(
            value = url, onValueChange = { url = it },
            placeholder = Prefs.DEFAULT_URL,
        )
        GlassButton("Save URL & reconnect", ButtonKind.Normal, motion) {
            Prefs.setUrl(ctx, url)
            LogStore.add("Relay URL saved")
            ConnectionManager.get().reconnectNow()
            refresh()
        }

        Spacer(Modifier.height(18.dp))
        FieldLabel("Pair this phone")
        Text(
            "Tap Pair, then give Dash the 6-digit code. The relay holds the " +
                "pairing open for up to 10 minutes.",
            fontSize = 13.sp, color = Color(0xD9EEF4FF),
        )
        AnimatedVisibility(
            visible = pairCode != null,
            enter = if (motion) scaleIn(
                spring(Spring.DampingRatioMediumBouncy, Spring.StiffnessMedium)
            ) + fadeIn() else fadeIn(),
            exit = fadeOut(),
        ) {
            Text(
                pairCode ?: "",
                fontSize = 46.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace,
                letterSpacing = 10.sp,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
            )
        }
        GlassButton("Pair — show code", ButtonKind.Accent, motion) {
            val code = String.format("%06d", SecureRandom().nextInt(1_000_000))
            pairCode = code
            ConnectionManager.get().startPairing(ctx, code)
            refresh()
        }

        Spacer(Modifier.height(18.dp))
        FieldLabel("Token (paste once, if not pairing)")
        GlassField(
            value = token, onValueChange = { token = it },
            placeholder = if (state.tokenStored) "Token stored ••••••••"
            else "No token stored",
            password = true,
        )
        GlassButton("Save token & reconnect", ButtonKind.Normal, motion) {
            val t = token.trim()
            if (t.isNotEmpty()) {
                Prefs.setToken(ctx, t)
                token = ""
                LogStore.add("Token saved manually")
                ConnectionManager.get().reconnectNow()
            }
            refresh()
        }
    }
}

@Composable
private fun PermissionsPanel(
    hazeState: HazeState,
    tilt: State<Offset>,
    motion: Boolean,
    state: UiState,
    modifier: Modifier,
    refresh: () -> Unit,
) {
    val ctx = LocalContext.current
    val captureLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK && result.data != null) {
            val svc = Intent(ctx, PhoneService::class.java).apply {
                action = PhoneService.ACTION_PROJECTION
                putExtra("resultCode", result.resultCode)
                putExtra("data", result.data)
            }
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(svc)
            else ctx.startService(svc)
        } else {
            LogStore.add("Screen-capture grant declined")
        }
        refresh()
    }

    GlassPanel(hazeState, tilt, modifier) {
        SectionLabel("PERMISSIONS")
        GrantLine("Accessibility", state.accessibility, motion)
        GrantLine("Notification access", state.notifications, motion)
        GrantLine("Screen capture", state.screenshotReady, motion)
        GrantLine("Battery exemption", state.batteryExempt, motion)
        GrantLine("Token stored", state.tokenStored, motion)

        Spacer(Modifier.height(8.dp))
        GlassButton(
            "Accessibility — tap / swipe / type / read screen",
            ButtonKind.Normal, motion,
        ) { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        GlassButton(
            "Notification access — read notifications",
            ButtonKind.Normal, motion,
        ) { ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
        GlassButton(
            "Grant screen capture (screenshots)", ButtonKind.Accent, motion,
        ) {
            val mpm = ctx.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as MediaProjectionManager
            captureLauncher.launch(mpm.createScreenCaptureIntent())
        }
        Text(
            "Android asks once per boot. After a reboot, tap this again — " +
                "status shows screenshot readiness honestly.",
            fontSize = 13.sp, color = Color(0xD9EEF4FF),
            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
        )
        GlassButton(
            "Allow background running (battery exemption)",
            ButtonKind.Normal, motion,
        ) {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            i.data = Uri.parse("package:" + ctx.packageName)
            ctx.startActivity(i)
        }
    }
}

@Composable
private fun GrantLine(name: String, ok: Boolean, motion: Boolean) {
    val color by animateColorAsState(
        if (ok) Color(0xFFA7F3D0) else Color(0xFFFFB4B4),
        animationSpec = if (motion) tween(450) else tween(0),
        label = "grantColor",
    )
    Row(
        Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AnimatedContent(
            targetState = ok,
            transitionSpec = {
                (scaleIn(spring(Spring.DampingRatioMediumBouncy)) + fadeIn())
                    .togetherWith(fadeOut())
            },
            label = "grantMark",
        ) { granted ->
            Text(if (granted) "✓" else "✗", color = color,
                fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.size(10.dp))
        Text(name, color = Color(0xF2EEF4FF), fontSize = 15.sp)
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 2.6.sp,
        color = Color(0xCCAAC8FF),
        modifier = Modifier.padding(bottom = 12.dp),
    )
}

@Composable
private fun FieldLabel(text: String) {
    Text(
        text, fontSize = 15.sp, color = Color(0xF2EEF4FF),
        modifier = Modifier.padding(bottom = 6.dp),
    )
}

@Composable
private fun GlassField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    password: Boolean = false,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, color = Color(0xAABECDF0), fontSize = 14.sp) },
        singleLine = true,
        shape = RoundedCornerShape(20.dp),
        visualTransformation = if (password) PasswordVisualTransformation()
        else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(
            keyboardType = if (password) KeyboardType.Password else KeyboardType.Uri
        ),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedContainerColor = Color(0x2E0A102C),
            unfocusedContainerColor = Color(0x240A102C),
            focusedBorderColor = Color.White.copy(alpha = 0.55f),
            unfocusedBorderColor = Color.White.copy(alpha = 0.22f),
            cursorColor = Color(0xFF8AB4FF),
        ),
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
    )
}

// ------------------------------------------------------------- glass bits --

/**
 * Frosted panel: Haze backdrop blur (real, with tint + grain) + specular
 * rim whose highlight leans with device tilt. Blur budget: panels only.
 */
@Composable
private fun GlassPanel(
    hazeState: HazeState,
    tilt: State<Offset>,
    modifier: Modifier = Modifier,
    bottomPadding: androidx.compose.ui.unit.Dp = 20.dp,
    content: @Composable () -> Unit,
) {
    val shape = RoundedCornerShape(30.dp)
    Box(
        modifier
            .fillMaxWidth()
            .padding(bottom = 16.dp)
            .clip(shape)
            .hazeChild(
                state = hazeState,
                shape = shape,
                style = HazeStyle(
                    tint = Color.White.copy(alpha = 0.09f),
                    blurRadius = 26.dp,
                    noiseFactor = 0.05f,
                ),
            )
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.14f),
                        Color(0xFFBED2FF).copy(alpha = 0.05f),
                    )
                )
            )
            .drawBehind {
                // Specular sheen that slides with tilt (draw-phase read).
                val t = tilt.value
                val cx = size.width * (0.28f + t.x * 0.22f)
                val cy = -size.height * 0.25f + t.y * size.height * 0.12f
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.16f),
                            Color.Transparent,
                        ),
                        center = Offset(cx, cy),
                        radius = size.width * 0.85f,
                    )
                )
            }
            .border(
                width = 1.2.dp,
                brush = Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.65f),
                        Color.White.copy(alpha = 0.16f),
                    )
                ),
                shape = shape,
            )
            .padding(start = 20.dp, end = 20.dp, top = 18.dp, bottom = bottomPadding)
    ) {
        Column { content() }
    }
}

private enum class ButtonKind { Normal, Accent }

@Composable
private fun GlassButton(
    label: String,
    kind: ButtonKind,
    motion: Boolean,
    onClick: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && motion) 0.96f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "buttonScale",
    )
    val shape = RoundedCornerShape(24.dp)
    val colors = when (kind) {
        ButtonKind.Accent -> listOf(
            Color(0xFF6366F1).copy(alpha = 0.62f),
            Color(0xFF3882F6).copy(alpha = 0.55f),
        )
        ButtonKind.Normal -> listOf(
            Color.White.copy(alpha = 0.16f),
            Color(0xFFBED2FF).copy(alpha = 0.09f),
        )
    }
    Box(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(Brush.verticalGradient(colors))
            .border(
                1.2.dp,
                Brush.verticalGradient(
                    listOf(
                        Color.White.copy(alpha = 0.75f),
                        Color.White.copy(alpha = 0.20f),
                    )
                ),
                shape,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .heightIn(min = 56.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label, color = Color.White, fontSize = 16.sp,
            fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
        )
    }
}

/** The kill switch: saturated glass slab with a living glow. */
@Composable
private fun PauseSlab(paused: Boolean, motion: Boolean, onClick: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && motion) 0.955f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "pauseScale",
    )
    val top by animateColorAsState(
        if (paused) Color(0xFF059669) else Color(0xFFE11D48),
        animationSpec = tween(if (motion) 500 else 0), label = "pauseTop",
    )
    val bottom by animateColorAsState(
        if (paused) Color(0xFF045F46) else Color(0xFF9F1239),
        animationSpec = tween(if (motion) 500 else 0), label = "pauseBottom",
    )
    val transition = rememberInfiniteTransition(label = "pauseGlow")
    val glow by transition.animateFloat(
        initialValue = 0.35f, targetValue = 0.85f,
        animationSpec = infiniteRepeatable(
            tween(1600, easing = LinearEasing), RepeatMode.Reverse
        ),
        label = "glowAlpha",
    )
    val shape = RoundedCornerShape(26.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .drawBehind {
                // Living glow spilling past the slab edges (draw-phase).
                val a = if (motion) glow else 0.5f
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            top.copy(alpha = 0.45f * a),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = size.width * 0.72f,
                    )
                )
            }
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    listOf(top.copy(alpha = 0.92f), bottom.copy(alpha = 0.92f))
                )
            )
            .border(
                1.4.dp,
                Brush.verticalGradient(
                    listOf(Color.White.copy(alpha = 0.85f), Color.White.copy(alpha = 0.30f))
                ),
                shape,
            )
            .clickable(
                interactionSource = interaction,
                indication = null,
                role = Role.Button,
            ) {
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                onClick()
            }
            .heightIn(min = 80.dp)
            .padding(horizontal = 16.dp, vertical = 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = paused,
            transitionSpec = {
                (slideInVertically { it } + fadeIn()) togetherWith
                    (slideOutVertically { -it } + fadeOut())
            },
            label = "pauseLabel",
        ) { isPaused ->
            Text(
                if (isPaused) "RESUME — allow Dash" else "PAUSE — stop Dash",
                color = Color.White, fontSize = 23.sp,
                fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            )
        }
    }
}

/** Pulsing connection orb: rings breathe outward when live. */
@Composable
private fun ConnectionOrb(
    connected: Boolean,
    pairing: Boolean,
    paused: Boolean,
    motion: Boolean,
) {
    val color by animateColorAsState(
        when {
            paused -> Color(0xFFF87171)
            connected -> Color(0xFF34D399)
            pairing -> Color(0xFFFBBF24)
            else -> Color(0xFF94A3B8)
        },
        animationSpec = tween(500), label = "orbColor",
    )
    val transition = rememberInfiniteTransition(label = "orb")
    val pulse by transition.animateFloat(
        initialValue = 0f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(2200, easing = LinearEasing)),
        label = "orbPulse",
    )
    Canvas(Modifier.size(54.dp)) {
        val c = center
        val coreR = size.minDimension * 0.20f
        if (motion && (connected || pairing)) {
            for (i in 0..1) {
                val p = (pulse + i * 0.5f) % 1f
                drawCircle(
                    color = color.copy(alpha = (1f - p) * 0.35f),
                    radius = coreR + p * size.minDimension * 0.30f,
                    center = c,
                )
            }
        }
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(Color.White, color, color.copy(alpha = 0.55f)),
                center = Offset(c.x - coreR * 0.35f, c.y - coreR * 0.35f),
                radius = coreR * 1.9f,
            ),
            radius = coreR,
            center = c,
        )
    }
}

// ----------------------------------------------------------------- motion --

private val OvershootEasing = Easing { fraction ->
    // easeOutBack — the liquid-glass spring feel without a physics loop.
    val c1 = 1.70158f
    val c3 = c1 + 1f
    val t = fraction - 1f
    1f + c3 * t * t * t + c1 * t * t
}

/** Staggered spring entry: fade + rise + settle, panel by panel. */
@Composable
private fun Modifier.entry(index: Int, entered: Boolean, motion: Boolean): Modifier {
    val progress by animateFloatAsState(
        targetValue = if (entered || !motion) 1f else 0f,
        animationSpec = if (motion) tween(
            durationMillis = 680,
            delayMillis = index * 75,
            easing = OvershootEasing,
        ) else tween(0),
        label = "entry$index",
    )
    return this.graphicsLayer {
        alpha = progress.coerceIn(0f, 1f)
        translationY = (1f - progress) * 42f
        val s = 0.965f + 0.035f * progress
        scaleX = s
        scaleY = s
    }
}

/** Device tilt as draw-phase state (specular sheen leans with the phone). */
@Composable
private fun rememberTilt(motion: Boolean): State<Offset> {
    val ctx = LocalContext.current
    val tilt = remember { mutableStateOf(Offset.Zero) }
    DisposableEffect(motion) {
        if (!motion) return@DisposableEffect onDispose {}
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sm == null || sensor == null) return@DisposableEffect onDispose {}
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                // Low-pass so the sheen glides instead of jittering.
                val target = Offset(
                    (-event.values[0] / 9.8f).coerceIn(-1f, 1f),
                    (event.values[1] / 9.8f).coerceIn(-1f, 1f),
                )
                val cur = tilt.value
                tilt.value = Offset(
                    cur.x + (target.x - cur.x) * 0.08f,
                    cur.y + (target.y - cur.y) * 0.08f,
                )
            }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_UI)
        onDispose { sm.unregisterListener(listener) }
    }
    return tilt
}

// ----------------------------------------------------------------- aurora --

private const val AURORA_AGSL = """
uniform float2 iResolution;
uniform float iTime;

float hash(float2 p) {
    return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453);
}
float noise(float2 p) {
    float2 i = floor(p);
    float2 f = fract(p);
    float2 u = f * f * (3.0 - 2.0 * f);
    return mix(mix(hash(i), hash(i + float2(1.0, 0.0)), u.x),
               mix(hash(i + float2(0.0, 1.0)), hash(i + float2(1.0, 1.0)), u.x), u.y);
}
float fbm(float2 p) {
    float v = 0.0;
    float a = 0.55;
    for (int i = 0; i < 3; i++) {
        v += a * noise(p);
        p = p * 2.03 + float2(17.3, 9.1);
        a *= 0.5;
    }
    return v;
}
half4 main(float2 fragCoord) {
    float2 uv = fragCoord / iResolution;
    float aspect = iResolution.x / iResolution.y;
    float2 p = float2(uv.x * aspect, uv.y);
    float t = iTime * 0.05;

    float flow = fbm(p * 2.6 + float2(t, -t * 0.7));
    float flow2 = fbm(p * 3.8 - float2(t * 0.8, t * 0.4) + flow * 1.6);

    float3 deep = float3(0.027, 0.043, 0.125);
    float3 navy = float3(0.07, 0.06, 0.33);
    float3 cyan = float3(0.13, 0.83, 0.93);
    float3 violet = float3(0.55, 0.36, 0.96);
    float3 teal = float3(0.18, 0.83, 0.75);
    float3 pink = float3(0.93, 0.28, 0.60);

    float3 col = mix(deep, navy, smoothstep(0.0, 1.0, uv.y + flow * 0.35));
    col = mix(col, cyan, smoothstep(0.55, 0.95, flow) * 0.55);
    col = mix(col, violet, smoothstep(0.50, 0.92, flow2) * 0.60);
    col = mix(col, teal, smoothstep(0.62, 1.0, fbm(p * 2.2 + float2(-t, t))) * 0.45);
    col = mix(col, pink, smoothstep(0.70, 1.05, flow * flow2 * 1.9) * 0.50);

    // Soft moving glows so the glass has something to refract.
    float2 g1 = float2(0.15 + 0.10 * sin(iTime * 0.11), 0.10);
    float2 g2 = float2(0.95, 0.30 + 0.08 * cos(iTime * 0.09));
    float2 g3 = float2(0.90, 0.92 + 0.06 * sin(iTime * 0.07));
    col += cyan * 0.35 * exp(-dot(uv - g1, uv - g1) * 5.0);
    col += violet * 0.35 * exp(-dot(uv - g2, uv - g2) * 5.0);
    col += pink * 0.30 * exp(-dot(uv - g3, uv - g3) * 5.0);

    // Gentle vignette + grain for the frosted feel.
    float vig = smoothstep(1.25, 0.45, length(uv - float2(0.5, 0.45)));
    col *= mix(0.82, 1.0, vig);
    col += (hash(fragCoord + fract(iTime)) - 0.5) * 0.018;
    return half4(col, 1.0);
}
"""

/**
 * Animated aurora backdrop. AGSL shader on API 33+ (Alva's phone);
 * drifting gradient blobs below that. Time is read in the draw phase,
 * and the clock stops when backgrounded or reduced-motion is on.
 */
@Composable
private fun AuroraBackdrop(motion: Boolean, active: Boolean, modifier: Modifier) {
    val running = motion && active
    var timeSec by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(running) {
        if (!running) return@LaunchedEffect
        var last = withFrameNanosCompat()
        while (true) {
            val now = withFrameNanosCompat()
            timeSec += (now - last) / 1_000_000_000f
            last = now
        }
    }
    val shader = remember {
        if (Build.VERSION.SDK_INT >= 33) RuntimeShader(AURORA_AGSL) else null
    }
    Box(
        modifier.drawBehind {
            if (shader != null && Build.VERSION.SDK_INT >= 33) {
                shader.setFloatUniform("iResolution", size.width, size.height)
                shader.setFloatUniform("iTime", timeSec)
                drawRect(brush = ShaderBrush(shader))
            } else {
                // Fallback: drifting radial blobs over deep navy.
                drawRect(
                    brush = Brush.linearGradient(
                        listOf(Color(0xFF070B20), Color(0xFF121036))
                    )
                )
                val drift = if (motion) sin(timeSec * 0.25f) * size.width * 0.04f else 0f
                fun blob(cx: Float, cy: Float, r: Float, color: Color) {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(color, Color.Transparent),
                            center = Offset(cx, cy), radius = r,
                        ),
                        radius = r, center = Offset(cx, cy),
                    )
                }
                blob(size.width * 0.12f + drift, size.height * 0.08f,
                    size.width * 0.85f, Color(0xC822D3EE))
                blob(size.width * 0.95f - drift, size.height * 0.28f,
                    size.width * 0.9f, Color(0xBE8B5CF6))
                blob(size.width * 0.08f, size.height * 0.62f + drift,
                    size.width * 0.8f, Color(0xAA2DD4BF))
                blob(size.width * 0.92f, size.height * 0.88f - drift,
                    size.width * 0.95f, Color(0xB4EC4899))
                blob(size.width * 0.55f, size.height * 0.5f,
                    size.width * 0.7f, Color(0x823B82F6))
            }
        }
    )
}

private suspend fun withFrameNanosCompat(): Long =
    androidx.compose.runtime.withFrameNanos { it }
