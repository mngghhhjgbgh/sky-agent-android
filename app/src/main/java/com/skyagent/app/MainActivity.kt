package com.skyagent.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.settings.SecureSettings
import kotlinx.coroutines.delay

// ---- SkyDive 스타일 팔레트 (다크 네이비 + 스카이블루/민트 포인트)
private val SkyBlue = Color(0xFF38BDF8)
private val SkyBlueSoft = Color(0xFF7DD3FC)
private val Mint = Color(0xFF34D399)
private val Amber = Color(0xFFFBBF24)
private val Coral = Color(0xFFFB7185)
private val BgTop = Color(0xFF07101F)
private val BgMid = Color(0xFF0C1B34)
private val BgBottom = Color(0xFF071223)
private val CardBg = Color(0xCC0F1E38)
private val CardBorder = Color(0x4038BDF8)
private val InnerBg = Color(0x99061020)
private val TextPrimary = Color(0xFFEAF6FF)
private val TextSecondary = Color(0xFF93A9C8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SkyAgentTheme {
                MainScreen()
            }
        }
    }
}

@Composable
fun SkyAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = SkyBlue,
            onPrimary = Color(0xFF061226),
            secondary = Mint,
            onSecondary = Color(0xFF061226),
            background = BgTop,
            surface = Color(0xFF0F1E38),
            onSurface = TextPrimary,
            onBackground = TextPrimary
        ),
        content = content
    )
}

@Composable
fun MainScreen() {
    val context = LocalContext.current
    val settings = remember { SecureSettings(context) }

    var apiKey by remember { mutableStateOf(settings.apiKey) }
    var modelId by remember { mutableStateOf(settings.modelId) }
    var message by remember { mutableStateOf("") }

    var micGranted by remember { mutableStateOf(false) }
    var overlayGranted by remember { mutableStateOf(false) }
    var accessibilityOn by remember { mutableStateOf(false) }

    val running by AgentState.running.collectAsState()
    val muted by AgentState.muted.collectAsState()
    val status by AgentState.status.collectAsState()
    val turns by AgentState.turns.collectAsState()
    val toolLog by AgentState.toolLog.collectAsState()

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 권한 상태는 아래 폴링으로 갱신된다 */ }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val intent = Intent(context, SkyForegroundService::class.java)
                .setAction(SkyForegroundService.ACTION_START)
                .putExtra(SkyForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SkyForegroundService.EXTRA_PROJECTION_DATA, result.data)
            try {
                ContextCompat.startForegroundService(context, intent)
                message = "화면 공유를 시작했어요. 이제 다른 앱으로 가서 말로 시켜 보세요."
            } catch (t: Throwable) {
                message = "시작 실패: ${t.message ?: ""}"
            }
        } else {
            message = "화면 공유 권한이 거부되어 시작하지 않았어요."
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            micGranted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
            overlayGranted = Settings.canDrawOverlays(context)
            accessibilityOn = isAccessibilityServiceEnabled(context) ||
                AgentState.accessibilityConnected.value
            delay(600)
        }
    }

    val startSession: () -> Unit = {
        when {
            apiKey.isBlank() -> message = "Gemini API 키를 입력하고 저장해 주세요."
            !micGranted -> message = "마이크 권한을 먼저 허용해 주세요."
            !overlayGranted -> message = "다른 앱 위에 표시(오버레이) 권한을 먼저 켜 주세요."
            !accessibilityOn -> message = "접근성 서비스(Sky Agent 화면 제어)를 먼저 켜 주세요."
            else -> {
                settings.apiKey = apiKey
                settings.modelId = modelId
                message = ""
                try {
                    val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                        as MediaProjectionManager
                    // v1.0.1(재빌드): Android 14+에서 '단일 앱 공유'를 고르면 캡처 영역이 화면 전체와 달라져
                    // 접근성 좌표(getBoundsInScreen)와 어긋난다. 항상 기본 디스플레이 전체 화면을 캡처하도록 요청한다.
                    val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                    } else {
                        mpm.createScreenCaptureIntent()
                    }
                    projectionLauncher.launch(captureIntent)
                } catch (t: Throwable) {
                    message = "화면 공유 요청 실패: ${t.message ?: ""}"
                }
            }
        }
    }

    // 상태 글씨가 바뀔 때마다 통통 튀는 스프링 바운스
    val statusBump = remember { Animatable(1f) }
    LaunchedEffect(status) {
        statusBump.snapTo(0.90f)
        statusBump.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = Spring.DampingRatioMediumBouncy,
                stiffness = Spring.StiffnessLow
            )
        )
    }
    val statusColor by animateColorAsState(
        targetValue = when {
            running -> Mint
            status.contains("실패") || status.contains("오류") -> Coral
            else -> Color(0xFF64748B)
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "statusColor"
    )

    // 실행 중이 아니면 시작 버튼이 살짝 살아 움직이는 펄스
    val idleTransition = rememberInfiniteTransition(label = "idlePulse")
    val idlePulse by idleTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.028f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1200, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "idleScale"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(BgTop, BgMid, BgBottom)))
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // ---------------- 헤더
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Sky Agent",
                        fontSize = 30.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = TextPrimary
                    )
                    Text(
                        "Gemini Live 실시간 화면 공유 · 양방향 음성 · 폰 제어 어시스턴트",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
                val liveScale by animateFloatAsState(
                    targetValue = if (running) 1.06f else 0.96f,
                    animationSpec = spring(
                        dampingRatio = Spring.DampingRatioMediumBouncy,
                        stiffness = Spring.StiffnessLow
                    ),
                    label = "liveBadgeScale"
                )
                Box(
                    modifier = Modifier
                        .graphicsLayer { scaleX = liveScale; scaleY = liveScale }
                        .clip(RoundedCornerShape(50))
                        .background(if (running) Color(0x3334D399) else Color(0x2638BDF8))
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        if (running) "● LIVE" else "READY",
                        color = if (running) Mint else SkyBlue,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            // ---------------- 상태 카드
            GlassCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    PulseStatusDot(running = running, color = statusColor)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "상태: $status",
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary,
                        fontSize = 15.sp,
                        modifier = Modifier.graphicsLayer {
                            scaleX = statusBump.value
                            scaleY = statusBump.value
                            transformOrigin = TransformOrigin(0f, 0.5f)
                        }
                    )
                }

                if (turns.isNotEmpty()) {
                    Text("실시간 자막 / 대화", fontSize = 12.sp, color = TextSecondary, fontWeight = FontWeight.SemiBold)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(InnerBg)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        turns.takeLast(6).forEachIndexed { index, turn ->
                            if (index > 0) {
                                HorizontalDivider(color = Color(0x1F38BDF8))
                            }
                            if (turn.userText.isNotBlank()) {
                                Text(
                                    "🙋 나: ${turn.userText.trim()}",
                                    fontSize = 13.sp,
                                    color = SkyBlueSoft,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                            if (turn.agentText.isNotBlank()) {
                                Text("🤖 AI: ${turn.agentText.trim()}", fontSize = 13.sp, color = TextPrimary)
                            }
                        }
                    }
                }

                if (toolLog.isNotEmpty()) {
                    Text("최근 도구", fontSize = 12.sp, color = TextSecondary, fontWeight = FontWeight.SemiBold)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(InnerBg)
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        toolLog.forEach { line ->
                            Text("· $line", fontSize = 12.sp, color = Color(0xFFA7F3D0))
                        }
                    }
                }

                if (running) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        BouncyPress(modifier = Modifier.weight(1f)) { interactionSource ->
                            OutlinedButton(
                                onClick = {
                                    val svc = SkyForegroundService.instance
                                    if (svc != null) {
                                        svc.toggleMute()
                                    } else {
                                        startServiceAction(context, SkyForegroundService.ACTION_TOGGLE_MUTE)
                                    }
                                },
                                interactionSource = interactionSource,
                                shape = RoundedCornerShape(16.dp),
                                border = BorderStroke(1.dp, SkyBlue.copy(alpha = 0.55f)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = SkyBlueSoft),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(if (muted) "🔇 음소거 해제" else "🎤 음소거", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        BouncyPress(modifier = Modifier.weight(1f)) { interactionSource ->
                            Button(
                                onClick = {
                                    val svc = SkyForegroundService.instance
                                    if (svc != null) {
                                        svc.stopAgent()
                                    } else {
                                        startServiceAction(context, SkyForegroundService.ACTION_STOP)
                                    }
                                    message = "중지했어요."
                                },
                                interactionSource = interactionSource,
                                shape = RoundedCornerShape(16.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Coral,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("⏹ 중지", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // ---------------- 설정 카드
            GlassCard {
                Text(
                    "1. Gemini API 키와 모델",
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                    fontSize = 15.sp
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Gemini API 키") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(16.dp),
                    colors = skyTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = { Text("모델 ID") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                    colors = skyTextFieldColors(),
                    supportingText = { Text("기본 gemini-live-1 (권장) · 대안 gemini-4-live", color = TextSecondary) },
                    modifier = Modifier.fillMaxWidth()
                )
                BouncyPress(modifier = Modifier.fillMaxWidth()) { interactionSource ->
                    Button(
                        onClick = {
                            settings.apiKey = apiKey
                            settings.modelId = modelId
                            apiKey = settings.apiKey
                            modelId = settings.modelId
                            message = "API 키와 모델을 암호화 저장했어요."
                        },
                        interactionSource = interactionSource,
                        shape = RoundedCornerShape(18.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SkyBlue,
                            contentColor = Color(0xFF061226)
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("💾 API 키 · 모델 저장", fontWeight = FontWeight.Bold)
                    }
                }
            }

            // ---------------- 권한 카드
            GlassCard {
                Text(
                    "2. 권한 켜기 (순서대로)",
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary,
                    fontSize = 15.sp
                )

                PermissionRow(
                    title = "마이크 · 알림",
                    desc = "16kHz 음성 듣기, 실행 알림 표시",
                    granted = micGranted,
                    buttonLabel = "허용",
                    onClick = {
                        val perms = if (Build.VERSION.SDK_INT >= 33) {
                            arrayOf(
                                Manifest.permission.RECORD_AUDIO,
                                Manifest.permission.POST_NOTIFICATIONS
                            )
                        } else {
                            arrayOf(Manifest.permission.RECORD_AUDIO)
                        }
                        micLauncher.launch(perms)
                    }
                )
                HorizontalDivider(color = Color(0x1F38BDF8))
                PermissionRow(
                    title = "다른 앱 위에 표시 (오버레이)",
                    desc = "플로팅 상태바 · 음소거 · 즉시 중지 버튼",
                    granted = overlayGranted,
                    buttonLabel = "켜기",
                    onClick = {
                        try {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        } catch (_: Throwable) {
                            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                        }
                    }
                )
                HorizontalDivider(color = Color(0x1F38BDF8))
                PermissionRow(
                    title = "접근성 서비스",
                    desc = "탭 · 스와이프 · 입력 · 앱 열기 실행",
                    granted = accessibilityOn,
                    buttonLabel = "설정 열기",
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
                HorizontalDivider(color = Color(0x1F38BDF8))
                PermissionRow(
                    title = "화면 공유",
                    desc = "1 FPS JPEG로 화면을 실시간 전송",
                    granted = running,
                    buttonLabel = "시작과 함께 허용",
                    onClick = { startSession() }
                )
            }

            // ---------------- 시작 버튼
            BouncyPress(modifier = Modifier.fillMaxWidth()) { interactionSource ->
                Button(
                    onClick = { startSession() },
                    enabled = !running,
                    interactionSource = interactionSource,
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = SkyBlue,
                        contentColor = Color(0xFF061226),
                        disabledContainerColor = Color(0xFF22364F),
                        disabledContentColor = TextSecondary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .graphicsLayer {
                            val s = if (running) 1f else idlePulse
                            scaleX = s
                            scaleY = s
                        }
                ) {
                    Text(
                        if (running) "실행 중…" else "▶ 시작 (화면 공유 허용)",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }

            if (message.isNotBlank()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0x26FBBF24))
                        .padding(horizontal = 12.dp, vertical = 9.dp)
                ) {
                    Text(message, fontSize = 13.sp, color = Amber, fontWeight = FontWeight.Medium)
                }
            }

            Text(
                "사용법: API 키 저장 → ① 마이크 허용 → ② 오버레이 켜기 → ③ 접근성 서비스 켜기 → 시작 → 화면 공유 허용. " +
                    "실행 중에는 플로팅 자막 박스(기본 화면 아래쪽, 드래그로 이동)에서 내 말과 AI 답변을 실시간으로 볼 수 있고, " +
                    "음소거(🎤), 자막 접기(자막▾), 즉시 중지(⏹)를 할 수 있어요. " +
                    "AI가 말하는 중에 말을 걸어도 하던 말을 끊지 않고 이어가며, 내 말은 다음 턴에 자연스럽게 이어받아요. " +
                    "탭·스와이프할 때는 화면에 마우스 포인터와 리플 이펙트가 표시돼요. 이어폰을 쓰면 스피커 에코가 줄어 인식이 더 정확해요.",
                fontSize = 12.sp,
                color = TextSecondary
            )
            Spacer(Modifier.height(24.dp))
        }
    }
}

// ---------------------------------------------------------------- SkyDive 스타일 공통 컴포넌트

@Composable
private fun GlassCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessLow
                )
            ),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        border = BorderStroke(1.dp, CardBorder)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content
        )
    }
}

@Composable
private fun skyTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    focusedContainerColor = Color(0x66061020),
    unfocusedContainerColor = Color(0x4D061020),
    cursorColor = SkyBlue,
    focusedBorderColor = SkyBlue,
    unfocusedBorderColor = Color(0x5538BDF8),
    focusedLabelColor = SkyBlue,
    unfocusedLabelColor = TextSecondary
)

/** 누르는 순간 살짝 눌렸다가 손을 떼면 스프링처럼 통통 튀며 되돌아오는 래퍼. */
@Composable
private fun BouncyPress(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable (MutableInteractionSource) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.93f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMedium
        ),
        label = "bouncyPressScale"
    )
    Box(
        modifier = modifier.graphicsLayer {
            scaleX = scale
            scaleY = scale
        }
    ) {
        content(interactionSource)
    }
}

/** 실행 중일 때 펄스 링이 퍼져 나가고, 상태가 바뀌면 스프링처럼 통통 튀는 상태 점. */
@Composable
private fun PulseStatusDot(running: Boolean, color: Color) {
    val transition = rememberInfiniteTransition(label = "statusPulse")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseProgress"
    )
    val dotScale by animateFloatAsState(
        targetValue = if (running) 1f else 0.86f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "dotScale"
    )
    Box(modifier = Modifier.size(26.dp), contentAlignment = Alignment.Center) {
        if (running) {
            Box(
                modifier = Modifier
                    .size(11.dp)
                    .graphicsLayer {
                        val s = 1f + pulse * 1.8f
                        scaleX = s
                        scaleY = s
                        alpha = ((1f - pulse) * 0.55f).coerceIn(0f, 1f)
                    }
                    .background(color, CircleShape)
            )
        }
        Box(
            modifier = Modifier
                .size(11.dp)
                .graphicsLayer {
                    scaleX = dotScale
                    scaleY = dotScale
                }
                .background(color, CircleShape)
        )
    }
}

@Composable
private fun PermissionRow(
    title: String,
    desc: String,
    granted: Boolean,
    buttonLabel: String,
    onClick: () -> Unit
) {
    val chipColor by animateColorAsState(
        targetValue = if (granted) Mint else TextSecondary,
        label = "permChipColor"
    )
    val chipBg by animateColorAsState(
        targetValue = if (granted) Color(0x2E34D399) else Color(0x1FFFFFFF),
        label = "permChipBg"
    )
    val chipScale by animateFloatAsState(
        targetValue = if (granted) 1.04f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessLow
        ),
        label = "permChipScale"
    )
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(title, fontWeight = FontWeight.SemiBold, color = TextPrimary, fontSize = 14.sp)
            Text(desc, color = TextSecondary, fontSize = 12.sp)
        }
        Box(
            modifier = Modifier
                .graphicsLayer {
                    scaleX = chipScale
                    scaleY = chipScale
                }
                .clip(RoundedCornerShape(50))
                .background(chipBg)
                .padding(horizontal = 10.dp, vertical = 5.dp)
        ) {
            Text(
                if (granted) "✓ 켜짐" else "⬜ 꺼짐",
                color = chipColor,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold
            )
        }
        if (!granted) {
            Spacer(Modifier.width(8.dp))
            BouncyPress { interactionSource ->
                OutlinedButton(
                    onClick = onClick,
                    interactionSource = interactionSource,
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, SkyBlue.copy(alpha = 0.5f)),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = SkyBlue),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                ) {
                    Text(buttonLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

private fun isAccessibilityServiceEnabled(context: Context): Boolean {
    return try {
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        enabled.split(':').any {
            it.contains(context.packageName) &&
                it.contains(SkyAccessibilityService::class.java.simpleName)
        }
    } catch (_: Throwable) {
        false
    }
}

private fun startServiceAction(context: Context, action: String) {
    try {
        context.startService(
            Intent(context, SkyForegroundService::class.java).setAction(action)
        )
    } catch (_: Throwable) {
    }
}
