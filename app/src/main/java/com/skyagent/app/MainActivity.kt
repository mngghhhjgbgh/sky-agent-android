package com.skyagent.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skyagent.app.accessibility.SkyAccessibilityService
import com.skyagent.app.i18n.AppLanguage
import com.skyagent.app.i18n.L
import com.skyagent.app.memory.AgentMemoryStore
import com.skyagent.app.overlay.OverlayPermissionPolicy
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.settings.ModelPresets
import com.skyagent.app.settings.SecureSettings
import com.skyagent.app.tools.DiagnosticJournal
import com.skyagent.app.tools.QuickShortcuts
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- v1.0.2 UI 리디자인: Neutral Obsidian 다크 + 절제된 단일 액센트(무채색/뮤티드 블루)
// (제미나이 디자인 상담 반영: 네온 네이비·이모지·과한 오버슈트 모션 제거)
internal val Background = Color(0xFF09090B)
internal val Surface1 = Color(0xFF121215)   // 카드
internal val Surface2 = Color(0xFF1A1A1F)   // 내부 박스·입력필드
internal val Surface3 = Color(0xFF27272A)   // 세컨더리 버튼·액션 칩
internal val BorderSubtle = Color(0x14FFFFFF) // 8% white
internal val BorderFocus = Color(0x4DFFFFFF)  // 30% white
internal val DividerHairline = Color(0x0FFFFFFF) // 6% white
internal val TextPrimary = Color(0xFFF4F4F5)
internal val TextSecondary = Color(0xFFA1A1AA)
internal val TextTertiary = Color(0xFF71717A)
internal val TextBody = Color(0xFFD4D4D8)
internal val AccentLive = Color(0xFF3B82F6)   // 뮤티드 블루 — LIVE/사용자 라벨에만 절제해서 사용
internal val Success = Color(0xFF10B981)
internal val Danger = Color(0xFFEF4444)
internal val DangerTint = Color(0x1AEF4444)   // 10% red
internal val Warning = Color(0xFFF59E0B)
internal val WarningTint = Color(0x1AF59E0B)  // 10% amber

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            SkyAgentTheme {
                MainScreen()
            }
        }
    }

    // v1.0.5: 권한 설정 화면(접근성 서비스)에서 돌아오면 MainScreen이 권한 상태를 즉시 다시 읽는다.
    override fun onResume() {
        super.onResume()
        AgentState.resumeTick.value = AgentState.resumeTick.value + 1
    }
}

@Composable
fun SkyAgentTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = TextPrimary,
            onPrimary = Background,
            secondary = AccentLive,
            onSecondary = Color.White,
            background = Background,
            surface = Surface1,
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
    // v1.0.9: 접힌 1줄 모델 선택 박스 — 탭하면 인라인으로 부드럽게 펼쳐진다.
    var modelMenuExpanded by remember { mutableStateOf(false) }
    var customModel by remember { mutableStateOf(settings.modelId !in ModelPresets.IDS) }
    var customModelText by remember {
        mutableStateOf(if (settings.modelId !in ModelPresets.IDS) settings.modelId else "")
    }
    var message by remember { mutableStateOf("") }
    // v1.0.6: 말을 못 하는 상황을 대비해 채팅으로도 명령을 보낼 수 있는 입력창
    var chatText by remember { mutableStateOf("") }
    var showGuide by remember { mutableStateOf(false) }

    // v1.1.3: 상단 ⚙ 설정 창
    var showSettings by remember { mutableStateOf(false) }
    // v1.1.11: 표시 언어 설정 (SYSTEM / KO / EN) — 바꾸면 UI가 즉시 새 언어로 다시 그려진다.
    var appLanguage by remember { mutableStateOf(L.setting) }
    // v1.1.4: 영구 메모리 (켜기/끄기 · 저장된 기억 관리 창)
    val memoryStore = remember { AgentMemoryStore.get(context) }
    var memoryEnabled by remember { mutableStateOf(settings.memoryEnabled) }
    var memoryCount by remember { mutableStateOf(memoryStore.totalCount()) }
    var showMemoryDialog by remember { mutableStateOf(false) }
    // v1.2.8-test (code 61): 자막 표시 설정 · 1회성 웰컴 팁 카드 표시 여부.
    var captionsEnabled by remember { mutableStateOf(settings.captionsEnabled) }
    var showWelcomeGuide by remember { mutableStateOf(!settings.hasSeenOverlayGuide) }
    // v1.1.11: 할당량 초과로 서비스가 모델을 자동 전환하면 UI에도 즉시 반영한다.
    val activeModel by AgentState.activeModel.collectAsState()
    LaunchedEffect(activeModel) {
        if (activeModel.isNotBlank() && activeModel != modelId) {
            modelId = activeModel
            customModel = modelId !in ModelPresets.IDS
            customModelText = if (customModel) modelId else ""
            modelMenuExpanded = false
        }
    }
    var micGranted by remember { mutableStateOf(false) }
    var notifGranted by remember { mutableStateOf(false) }
    var accessibilityOn by remember { mutableStateOf(false) }
    // v1.0.5: 첫 권한 상태 읽기가 끝나기 전에는 자동 유도를 시작하지 않는다(이미 허용된 권한을 다시 요청하지 않게).
    var permissionsChecked by remember { mutableStateOf(false) }

    // v1.0.5: 첫 실행 자동 권한 유도는 앱 진입 1회당 한 번만 트리거한다(무한 루프 방지).
    var autoPrompted by remember { mutableStateOf(false) }
    var autoOpenedAccessibility by remember { mutableStateOf(false) }

    val running by AgentState.running.collectAsState()
    val muted by AgentState.muted.collectAsState()
    val status by AgentState.status.collectAsState()
    val lastCrash by AgentState.lastCrash.collectAsState()
    // v1.2.7 (code 45): 실기기 진단 — 화면 프레임 전송·캡처·도구 상태를 한눈에 보여 준다.
    val diagnostics by AgentState.diagnostics.collectAsState()
    // v1.2.7-test (code 50): "최근 로그 10건 복사" 버튼이 복사할 텍스트와 방금 복사했는지 표시.
    val tapLogText by AgentState.tapLogText.collectAsState()
    var tapLogCopied by remember { mutableStateOf(false) }
    // v1.2.10-test (code 77): 현재 목표·맥락 카드 + 진단 리포트 내보내기 + 빠른 실행 칩 상태.
    val goalText by AgentState.goalText.collectAsState()
    val goalStatus by AgentState.goalStatus.collectAsState()
    var goalCardExpanded by remember { mutableStateOf(false) }
    var reportCopied by remember { mutableStateOf(false) }
    val uiPrefs = remember { context.getSharedPreferences("sky_agent_ui", Context.MODE_PRIVATE) }
    var shortcuts by remember {
        mutableStateOf(
            QuickShortcuts.decode(uiPrefs.getString("quick_shortcuts", null))
                .ifEmpty { QuickShortcuts.defaults(L.isKo) }
        )
    }
    var chipsEditing by remember { mutableStateOf(false) }
    fun updateShortcuts(next: List<String>) {
        val clean = QuickShortcuts.sanitize(next)
        shortcuts = clean
        uiPrefs.edit().putString("quick_shortcuts", QuickShortcuts.encode(clean)).apply()
    }
    val resumeTick by AgentState.resumeTick.collectAsState()
    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        // 결과를 즉시 반영하고, 나머지 상태는 아래 폴링/ON_RESUME 갱신이 이어서 맞춘다.
        micGranted = recordAudioGranted(context)
        notifGranted = notificationPermissionGranted(context)
    }
    // v1.2.7-test (code 52): Android 12+ 블루투스 이어폰 마이크 자동 라우팅용 권한.
    //  거부해도 세션 시작을 막지 않고 폰 마이크로 진행한다(진단 카드에 BT mic: permission denied 표시).
    val btConnectLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* 결과는 BluetoothMicRouter 가 세션 시작 시 다시 확인한다 */ }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            val intent = Intent(context, SkyForegroundService::class.java)
                .setAction(SkyForegroundService.ACTION_START)
                .putExtra(SkyForegroundService.EXTRA_RESULT_CODE, result.resultCode)
                .putExtra(SkyForegroundService.EXTRA_PROJECTION_DATA, data)
            try {
                ContextCompat.startForegroundService(context, intent)
                message = L.t(
                    "화면 공유를 시작했어요. 이제 다른 앱으로 가서 말로 시켜 보세요.",
                    "Screen sharing started. Switch to another app and just talk."
                )
            } catch (t: Throwable) {
                message = L.t("시작 실패: ${t.message ?: ""}", "Start failed: ${t.message ?: ""}")
            }
        } else {
            message = L.t("화면 공유 권한이 거부되어 시작하지 않았어요.", "Screen sharing permission was denied, so nothing started.")
        }
    }

    // v1.1.3: 화면 공유(MediaProjection) 동의 창을 띄운다. 항상 기본 디스플레이 전체 화면을 캡처하도록 요청한다.
    val requestProjectionConsent: () -> Unit = {
        try {
            val mpm = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
                as MediaProjectionManager
            val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                mpm.createScreenCaptureIntent()
            }
            projectionLauncher.launch(captureIntent)
        } catch (t: Throwable) {
            message = L.t("화면 공유 요청 실패: ${t.message ?: ""}", "Screen share request failed: ${t.message ?: ""}")
        }
    }

    LaunchedEffect(Unit) {
        while (true) {
            micGranted = recordAudioGranted(context)
            notifGranted = notificationPermissionGranted(context)
            accessibilityOn = isAccessibilityServiceEnabled(context) ||
                AgentState.accessibilityConnected.value
            permissionsChecked = true
            delay(600)
        }
    }

    // v1.0.5: ON_RESUME(설정 화면에서 돌아온 순간)마다 권한 상태를 즉시 다시 읽는다.
    LaunchedEffect(resumeTick) {
        micGranted = recordAudioGranted(context)
        notifGranted = notificationPermissionGranted(context)
        accessibilityOn = isAccessibilityServiceEnabled(context) ||
            AgentState.accessibilityConnected.value
        permissionsChecked = true
        // v1.2.8-test (code 61): 세션을 한 번 마치고 돌아오면 웰컴 팁 카드를 자동으로 닫는다.
        showWelcomeGuide = !settings.hasSeenOverlayGuide
    }

    val runtimePermissionsGranted = micGranted && notifGranted
    // v1.2.8-test (code 57): 오버레이 권한 행을 UI에서 완전히 삭제했다.
    //  OverlayController 는 접근성 서비스가 연결돼 있으면 TYPE_ACCESSIBILITY_OVERLAY(신뢰 창)로 그리므로
    //  시작 조건은 런타임 권한(마이크·알림) + 접근성 서비스뿐이다.
    val allPermissionsGranted = OverlayPermissionPolicy.allPermissionsGranted(runtimePermissionsGranted, accessibilityOn)
    val showPermissionsCard = !allPermissionsGranted

    // v1.2.8-test (code 57): 첫 실행 자동 권한 유도 — 런타임 권한 → 접근성 서비스 설정.
    //  1) 런타임 권한(마이크 + Android 13+ 알림)이 없으면 시스템 권한 팝업을 바로 띄운다.
    //  2) 런타임 권한이 모두 허용되면 접근성 서비스 설정 화면을 연다.
    //  사용자가 뒤로 가기로 닫아도 같은 진입에서는 다시 자동으로 열지 않는다.
    LaunchedEffect(permissionsChecked, runtimePermissionsGranted, accessibilityOn) {
        if (!permissionsChecked) return@LaunchedEffect
        if (allPermissionsGranted) return@LaunchedEffect
        if (!runtimePermissionsGranted) {
            if (!autoPrompted) {
                autoPrompted = true
                micLauncher.launch(runtimePermissionArray())
            }
            return@LaunchedEffect
        }
        if (OverlayPermissionPolicy.shouldAutoOpenAccessibilitySettings(runtimePermissionsGranted, accessibilityOn)) {
            if (!autoOpenedAccessibility) {
                autoOpenedAccessibility = true
                openAccessibilitySettings(context)
            }
        }
    }

    val startSession: () -> Unit = {
        when {
            apiKey.isBlank() -> message = L.t("Gemini API 키를 입력하고 저장해 주세요.", "Enter and save your Gemini API key.")
            !micGranted -> message = L.t("마이크 권한을 먼저 허용해 주세요.", "Please allow microphone permission first.")
            !notifGranted -> message = L.t("알림 권한을 먼저 허용해 주세요.", "Please allow notification permission first.")
            // v1.2.8-test (code 57): 접근성 서비스가 켜져 있으면 TYPE_ACCESSIBILITY_OVERLAY 로 오버레이가 정상 동작한다.
            !accessibilityOn -> message = L.t("접근성 서비스(Sky Agent 화면 제어)를 먼저 켜 주세요.", "Please turn on the accessibility service (Sky Agent screen control) first.")
            else -> {
                settings.apiKey = apiKey
                settings.modelId = modelId
                message = ""
                // v1.2.7-test (code 52): 블루투스 이어폰 연결 시 자동으로 헤드셋 마이크를 쓰기 위한 권한을
                //  세션 시작 시 한 번 요청한다. 거부해도 세션은 그대로 시작하고 폰 마이크로 동작한다.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !bluetoothConnectGranted(context)) {
                    try {
                        btConnectLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
                    } catch (_: Throwable) {
                    }
                }
                requestProjectionConsent()
            }
        }
    }

    val statusColor = when {
        running -> AccentLive
        L.isErrorStatus(status) -> Danger
        else -> TextTertiary
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Background)
            // 아주 옅은 상단 블루 글로우로 깊이감만 준다 (네이비 그라데이션 아님)
            .drawBehind {
                drawRect(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0x1A3B82F6), Color.Transparent),
                        center = Offset(size.width * 0.85f, size.height * 0.02f),
                        radius = size.width * 1.05f
                    )
                )
            }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // ---------------- 헤더
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Sky Agent",
                        fontSize = 24.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = (-0.5).sp,
                        color = TextPrimary
                    )
                    Text(
                        L.t("실시간 화면 공유 · 음성 제어", "Live screen sharing · voice control"),
                        fontSize = 13.sp,
                        color = TextSecondary
                    )
                }
                StatusBadge(running = running)
                Spacer(Modifier.width(8.dp))
                // v1.1.3: 상단 우측 ⚙ 설정 버튼 (영구 메모리 · 언어)
                SettingsButton(onClick = {
                    memoryCount = memoryStore.totalCount()
                    showSettings = true
                })
            }

            // ---------------- 상태 카드 (v1.0.5: 모든 권한이 허용되면 대기 중에는 숨기고, 실행 중에만 표시)
            if (!allPermissionsGranted || running) {
            SurfaceCard {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    StatusDot(running = running, color = statusColor)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        status,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary,
                        fontSize = 15.sp
                    )
                }

                if (running) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PressScale(modifier = Modifier.weight(1f)) { interactionSource ->
                            Button(
                                onClick = {
                                    val svc = SkyForegroundService.instance
                                    if (svc != null) {
                                        svc.toggleMute()
                                    } else {
                                        startServiceAction(context, SkyForegroundService.ACTION_TOGGLE_MUTE)
                                    }
                                },
                                interactionSource = interactionSource,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Surface2,
                                    contentColor = TextPrimary
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                            ) {
                                GlyphIcon(
                                    glyph = if (muted) Glyph.MIC_OFF else Glyph.MIC,
                                    tint = TextPrimary,
                                    size = 17.dp
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    if (muted) L.t("음소거 해제", "Unmute") else L.t("음소거", "Mute"),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        }
                        PressScale(modifier = Modifier.weight(1f)) { interactionSource ->
                            Button(
                                onClick = {
                                    val svc = SkyForegroundService.instance
                                    if (svc != null) {
                                        svc.stopAgent()
                                    } else {
                                        startServiceAction(context, SkyForegroundService.ACTION_STOP)
                                    }
                                    message = L.t("중지했어요.", "Stopped.")
                                },
                                interactionSource = interactionSource,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = DangerTint,
                                    contentColor = Danger
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(44.dp)
                            ) {
                                GlyphIcon(glyph = Glyph.STOP, tint = Danger, size = 15.dp)
                                Spacer(Modifier.width(6.dp))
                                Text(L.t("중지", "Stop"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    // v1.2.10-test (code 77): 지금 기억하는 목표·맥락 카드 — 1탭 맥락 초기화·최근 실행 이력 펼침.
                    if (running || goalText.isNotBlank()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Surface2)
                                .border(1.dp, BorderSubtle, RoundedCornerShape(14.dp))
                                .animateContentSize()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    L.t("지금 기억하는 목표", "Current goal"),
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextSecondary
                                )
                                if (goalStatus.isNotBlank()) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(goalStatus, fontSize = 11.sp, color = AccentLive, fontWeight = FontWeight.Medium)
                                }
                                Spacer(Modifier.weight(1f))
                                TextButton(
                                    onClick = { goalCardExpanded = !goalCardExpanded },
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) {
                                    Text(
                                        if (goalCardExpanded) L.t("접기", "Less") else L.t("자세히", "Details"),
                                        fontSize = 11.sp,
                                        color = TextSecondary
                                    )
                                }
                            }
                            Text(
                                goalText.ifBlank {
                                    L.t("기억 중인 목표 없음 — 새로 말하면 여기에 표시돼요.", "No remembered goal — it will show here.")
                                },
                                fontSize = 13.sp,
                                color = if (goalText.isBlank()) TextTertiary else TextPrimary,
                                maxLines = if (goalCardExpanded) 6 else 2,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (goalCardExpanded) {
                                Text(
                                    L.t("최근 실행 이력", "Recent actions"),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = TextSecondary
                                )
                                Text(
                                    tapLogText.ifBlank { L.t("아직 실행 이력이 없어요.", "No actions yet.") }
                                        .lines().take(8).joinToString("\n"),
                                    fontSize = 11.sp,
                                    lineHeight = 15.sp,
                                    color = TextSecondary
                                )
                            }
                            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(
                                    onClick = {
                                        val svc = SkyForegroundService.instance
                                        val ok = svc?.resetContext() ?: false
                                        message = if (ok) {
                                            L.t("기억한 맥락을 초기화했어요.", "Context cleared.")
                                        } else {
                                            L.t("실행 중일 때 맥락을 초기화할 수 있어요.", "Clear context while the agent is running.")
                                        }
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp)
                                ) {
                                    Text(L.t("맥락 초기화", "Clear context"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    // v1.2.10-test (code 77): 자주 쓰는 요청 빠른 실행 칩 — 탭 1번으로 독립 새 요청 전송.
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(L.t("빠른 실행", "Quick"), fontSize = 11.sp, color = TextTertiary)
                        shortcuts.forEach { label ->
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(50))
                                    .background(if (chipsEditing) DangerTint else Surface3)
                                    .clickable {
                                        if (chipsEditing) {
                                            updateShortcuts(QuickShortcuts.remove(shortcuts, label))
                                        } else {
                                            val svc = SkyForegroundService.instance
                                            val ok = svc?.sendUserText(label, independent = true) ?: false
                                            message = if (ok) "" else L.t("먼저 에이전트를 시작해 주세요.", "Start the agent first.")
                                        }
                                    }
                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                            ) {
                                Text(
                                    (if (chipsEditing) "\u2715 " else "") + label,
                                    fontSize = 12.sp,
                                    color = if (chipsEditing) Danger else TextBody,
                                    maxLines = 1
                                )
                            }
                        }
                        TextButton(
                            onClick = { chipsEditing = !chipsEditing },
                            contentPadding = PaddingValues(horizontal = 6.dp)
                        ) {
                            Text(if (chipsEditing) L.t("완료", "Done") else L.t("편집", "Edit"), fontSize = 11.sp)
                        }
                        if (chipsEditing) {
                            TextButton(
                                onClick = {
                                    val t = chatText.trim()
                                    if (t.isNotBlank()) {
                                        updateShortcuts(QuickShortcuts.add(shortcuts, t))
                                        chatText = ""
                                    } else {
                                        message = L.t("입력칸에 추가할 문구를 적고 눌러 주세요.", "Type the phrase in the box, then tap to add.")
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 6.dp)
                            ) {
                                Text(L.t("+ 입력칸 추가", "+ Add typed"), fontSize = 11.sp)
                            }
                        }
                    }

                    // v1.0.6: 채팅 입력창 + 전송 — 말을 못 하거나 마이크를 끈 상태에서도 글자로 AI에게 시킬 수 있다.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = chatText,
                            onValueChange = { chatText = it },
                            placeholder = {
                                Text(L.t("메시지 입력…", "Type a message…"), color = TextTertiary, fontSize = 13.sp)
                            },
                            singleLine = true,
                            shape = RoundedCornerShape(12.dp),
                            colors = skyTextFieldColors(),
                            modifier = Modifier.weight(1f)
                        )
                        PressScale { interactionSource ->
                            Button(
                                onClick = {
                                    val t = chatText.trim()
                                    if (t.isNotEmpty()) {
                                        val svc = SkyForegroundService.instance
                                        val ok = if (svc != null) {
                                            svc.sendUserText(t)
                                        } else {
                                            try {
                                                context.startService(
                                                    Intent(context, SkyForegroundService::class.java)
                                                        .setAction(SkyForegroundService.ACTION_SEND_TEXT)
                                                        .putExtra(SkyForegroundService.EXTRA_TEXT, t)
                                                )
                                                true
                                            } catch (_: Throwable) {
                                                false
                                            }
                                        }
                                        if (ok) {
                                            chatText = ""
                                            message = ""
                                        } else {
                                            message = L.t("메시지를 보내지 못했어요. 연결 상태를 확인해 주세요.", "Couldn't send the message. Check the connection.")
                                        }
                                    }
                                },
                                interactionSource = interactionSource,
                                shape = RoundedCornerShape(12.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AccentLive,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.height(52.dp)
                            ) {
                                Text(L.t("보내기", "Send"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }
            }
            }

            // ---------------- v1.2.7 (code 45): 실시간 진단 카드 (실행 중에만)
            if (running && diagnostics.isNotBlank()) {
                SurfaceCard {
                    Text(
                        L.t("진단 · 화면 전송 상태", "Diagnostics · screen frames"),
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary,
                        fontSize = 13.sp
                    )
                    Text(
                        diagnostics,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = TextSecondary
                    )
                    // v1.2.7-test (code 50): 최근 탭/도구 로그 10건을 클립보드로 복사 — 실기기 오클릭 원인 추적용.
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (tapLogCopied) {
                            Text(
                                L.t("복사됨 · 채팅에 붙여 넣어 주세요", "Copied · paste it into chat"),
                                color = AccentLive,
                                fontSize = 11.sp
                            )
                        }
                        TextButton(
                            onClick = {
                                try {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    val text = tapLogText.ifBlank { diagnostics }
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Sky Agent tap log", text))
                                    tapLogCopied = true
                                } catch (t: Throwable) {
                                    tapLogCopied = false
                                }
                            }
                        ) {
                            Text(
                                L.t("최근 로그 10건 복사", "Copy last 10 logs"),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        // v1.2.10-test (code 77): 최근 8턴 진단 리포트(전사·목표·도구·탭 대상·검증·stale 이유, 민감정보 마스킹) 복사/공유.
                        TextButton(
                            onClick = {
                                try {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Sky Agent diagnostic report", DiagnosticJournal.render()))
                                    reportCopied = true
                                } catch (t: Throwable) {
                                    reportCopied = false
                                }
                            }
                        ) {
                            Text(
                                if (reportCopied) L.t("리포트 복사됨", "Report copied") else L.t("진단 리포트 복사", "Copy report"),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        TextButton(
                            onClick = {
                                try {
                                    val send = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, DiagnosticJournal.render())
                                    }
                                    context.startActivity(Intent.createChooser(send, L.t("진단 리포트 공유", "Share diagnostic report")))
                                } catch (_: Throwable) {
                                }
                            }
                        ) {
                            Text(L.t("공유", "Share"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // ---------------- 최근 오류 (v1.0.4: 크래시 원인을 화면에서 바로 확인)
            if (lastCrash.isNotBlank()) {
                SurfaceCard {
                    Text(
                        L.t("최근 오류", "Recent error"),
                        fontWeight = FontWeight.SemiBold,
                        color = Danger,
                        fontSize = 13.sp
                    )
                    Text(
                        lastCrash,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = TextSecondary
                    )
                }
            }

            // ---------------- 설정 카드 (Gemini Live)
            SurfaceCard {
                Text(
                    L.t("API 키와 모델", "API key & model"),
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    fontSize = 14.sp
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text(L.t("Gemini API 키", "Gemini API key")) },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    shape = RoundedCornerShape(12.dp),
                    colors = skyTextFieldColors(),
                    modifier = Modifier.fillMaxWidth()
                )
                // v1.0.9: 펼침형 모델 선택창 — 평소에는 현재 모델 1줄 박스만 보이고,
                // 탭하면 AnimatedVisibility로 부드럽게 펼쳐지는 인라인 선택 목록.
                Text(
                    L.t("모델", "Model"),
                    fontWeight = FontWeight.Medium,
                    color = TextSecondary,
                    fontSize = 12.sp
                )
                val dropdownShape = RoundedCornerShape(12.dp)
                val selectedModelLabel = if (customModel) {
                    customModelText.trim().ifBlank { L.t("직접 입력", "Custom") }
                } else {
                    modelId.trim().ifBlank { SecureSettings.DEFAULT_MODEL }
                }
                val chevronRotation by animateFloatAsState(
                    targetValue = if (modelMenuExpanded) 180f else 0f,
                    animationSpec = tween(220),
                    label = "modelChevron"
                )
                // v1.0.12: 펼침형 모델 목록을 스크롤·플링할 때 남은 이동량을 여기서 모두 소비해
                // 목록 끝에 닿아도 부모 전체 화면(바깥 verticalScroll)이 함께 내려가지 않게 막는다.
                val blockParentScroll = remember {
                    object : NestedScrollConnection {
                        override fun onPostScroll(
                            consumed: Offset,
                            available: Offset,
                            source: NestedScrollSource
                        ): Offset = available

                        override suspend fun onPostFling(
                            consumed: Velocity,
                            available: Velocity
                        ): Velocity = available
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(dropdownShape)
                        .background(Surface2)
                        .border(
                            1.dp,
                            if (modelMenuExpanded) BorderFocus else BorderSubtle,
                            dropdownShape
                        )
                        .animateContentSize(
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            )
                        )
                ) {
                    // 1줄 선택 박스: 현재 선택된 모델 이름 + ∨/∧ 셰브론
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { modelMenuExpanded = !modelMenuExpanded }
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .background(AccentLive, CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            selectedModelLabel,
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        GlyphIcon(
                            glyph = Glyph.CHEVRON,
                            tint = TextSecondary,
                            size = 16.dp,
                            modifier = Modifier.graphicsLayer { rotationZ = chevronRotation }
                        )
                    }
                    AnimatedVisibility(
                        visible = modelMenuExpanded,
                        enter = expandVertically(
                            animationSpec = tween(220, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(180)),
                        exit = shrinkVertically(
                            animationSpec = tween(200, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(150))
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(0.5.dp)
                                    .background(DividerHairline)
                            )
                            // v1.0.11: 모델이 늘어도 화면을 너무 밀지 않도록 최대 높이 안에서 스크롤.
                            // v1.0.12: nestedScroll를 verticalScroll 바깥에 붙여 목록 스크롤이 부모 창으로 전파되지 않게 분리.
                            val listScrollState = rememberScrollState()
                            Column(
                                modifier = Modifier
                                    .padding(6.dp)
                                    .heightIn(max = 320.dp)
                                    .nestedScroll(blockParentScroll)
                                    .verticalScroll(listScrollState),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                ModelPresets.ALL.forEachIndexed { index, preset ->
                                    ModelOptionRow(
                                        label = preset.id,
                                        description = preset.desc(),
                                        highlightDescription = index == 0,
                                        selected = !customModel && modelId == preset.id
                                    ) {
                                        customModel = false
                                        modelId = preset.id
                                        settings.modelId = modelId
                                        modelMenuExpanded = false
                                    }
                                }
                                ModelOptionRow(
                                    label = L.t("직접 입력", "Custom"),
                                    description = L.t("원하는 모델 ID", "Enter any model ID"),
                                    selected = customModel
                                ) {
                                    customModel = true
                                    modelId = customModelText.trim()
                                    if (modelId.isNotBlank()) settings.modelId = modelId
                                    modelMenuExpanded = false
                                }
                            }
                        }
                    }
                }
                if (customModel) {
                    OutlinedTextField(
                        value = customModelText,
                        onValueChange = {
                            customModelText = it
                            modelId = it.trim()
                            if (modelId.isNotBlank()) settings.modelId = modelId
                        },
                        label = { Text(L.t("모델 ID 직접 입력", "Enter model ID")) },
                        placeholder = { Text(L.t("예: gemini-4-live", "e.g. gemini-4-live")) },
                        singleLine = true,
                        shape = RoundedCornerShape(12.dp),
                        colors = skyTextFieldColors(),
                        supportingText = {
                            Text(
                                L.t("원하는 Gemini Live 모델 ID를 그대로 입력하세요", "Type any Gemini Live model ID"),
                                color = TextTertiary
                            )
                        },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                Text(
                    L.t("선택한 모델: ${modelId.trim().ifBlank { SecureSettings.DEFAULT_MODEL }}", "Selected model: ${modelId.trim().ifBlank { SecureSettings.DEFAULT_MODEL }}"),
                    color = TextTertiary,
                    fontSize = 11.sp
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    PressScale { interactionSource ->
                        Button(
                            onClick = {
                                val chosen = modelId.trim()
                                if (customModel && chosen.isEmpty()) {
                                    message = L.t("직접 입력할 모델 ID를 입력하거나 프리셋을 선택해 주세요.", "Enter a custom model ID or pick a preset.")
                                } else {
                                    settings.apiKey = apiKey
                                    settings.modelId = chosen
                                    apiKey = settings.apiKey
                                    modelId = settings.modelId
                                    customModel = modelId !in ModelPresets.IDS
                                    customModelText = if (customModel) modelId else ""
                                    message = if (settings.isSecureStorage) {
                                        L.t("API 키와 모델을 암호화 저장했어요.", "API key and model saved securely.")
                                    } else {
                                        // v1.2.8-test (code 59): 암호화 저장소를 열지 못하면 평문으로 저장하지 않고 이번 실행에만 쓴다.
                                        L.t(
                                            "암호화 저장소를 열지 못해 이번 실행에만 사용해요. 앱을 다시 켜면 다시 입력해야 해요.",
                                            "Secure storage is unavailable; the key is kept for this run only and must be re-entered after restart."
                                        )
                                    }
                                }
                            },
                            interactionSource = interactionSource,
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 18.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Surface3,
                                contentColor = TextPrimary
                            ),
                            modifier = Modifier.height(42.dp)
                        ) {
                            Text(L.t("저장", "Save"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            // ---------------- v1.2.8-test (code 61): 첫 사용 1회성 비차단 웰컴 팁 카드 (강제 모달 아님)
            if (allPermissionsGranted && showWelcomeGuide) {
                SurfaceCard {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            L.t("처음 쓰는 분을 위한 3가지 신호", "3 quick visual cues"),
                            fontWeight = FontWeight.SemiBold,
                            color = TextPrimary,
                            fontSize = 14.sp,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = {
                                settings.hasSeenOverlayGuide = true
                                showWelcomeGuide = false
                            }
                        ) {
                            Text(
                                L.t("알겠어요", "Got it"),
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = AccentLive
                            )
                        }
                    }
                    WelcomeTipRow(
                        color = AccentLive,
                        text = L.t(
                            "테두리 빛 — AI가 듣거나 화면을 조작할 때 켜져요",
                            "Edge glow — Lit while listening or acting"
                        )
                    )
                    WelcomeTipRow(
                        color = Color(0xFF60A5FA),
                        text = L.t(
                            "하단 배지 — 현재 상태를 보여줘요. 누르면 채팅, 실행 중엔 정지 버튼으로 바로 멈춰요",
                            "Bottom badge — Shows status. Tap for chat, or Stop to cancel"
                        )
                    )
                    WelcomeTipRow(
                        color = TextTertiary,
                        text = L.t(
                            "실시간 자막 — 흐린 기울임은 듣는 중, 선명해지면 인식 완료예요",
                            "Live captions — Dim italic while hearing, bright when confirmed"
                        )
                    )
                }
            }

            // ---------------- 권한 카드 (v1.2.8-test code 57: 마이크·알림과 접근성 서비스가 모두 허용되면
            //  권한 카드 자체를 완전히 숨긴다. 오버레이 권한 행은 UI에서 삭제했다.)
            if (showPermissionsCard) {
            SurfaceCard {
                Text(
                    L.t("권한", "Permissions"),
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    fontSize = 14.sp
                )

                PermissionRow(
                    title = L.t("마이크 · 알림", "Microphone · Notifications"),
                    desc = L.t("16kHz 음성 듣기, 실행 알림", "16 kHz voice input, run notification"),
                    granted = micGranted && notifGranted,
                    actionLabel = L.t("허용", "Allow"),
                    onAction = { micLauncher.launch(runtimePermissionArray()) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = DividerHairline)
                PermissionRow(
                    title = L.t("접근성 서비스", "Accessibility service"),
                    desc = L.t("탭 · 스와이프 · 입력 · 앱 열기", "Tap · swipe · type · open apps"),
                    granted = accessibilityOn,
                    actionLabel = L.t("설정", "Settings"),
                    onAction = { openAccessibilitySettings(context) }
                )
                HorizontalDivider(thickness = 0.5.dp, color = DividerHairline)
                PermissionRow(
                    title = L.t("화면 공유", "Screen sharing"),
                    desc = L.t("1 FPS JPEG 실시간 화면 전송", "Live 1 FPS JPEG screen stream"),
                    granted = running,
                    actionLabel = L.t("시작", "Start"),
                    onAction = { startSession() }
                )
            }
            }

            // ---------------- 시작 버튼 (고대비 화이트 CTA, 정적)
            PressScale(modifier = Modifier.fillMaxWidth(), enabled = !running) { interactionSource ->
                Button(
                    onClick = { startSession() },
                    enabled = !running,
                    interactionSource = interactionSource,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TextPrimary,
                        contentColor = Background,
                        disabledContainerColor = Surface2,
                        disabledContentColor = TextTertiary
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                ) {
                    if (running) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(14.dp),
                            color = TextTertiary,
                            strokeWidth = 1.5.dp,
                            trackColor = Color.Transparent
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(L.t("실행 중", "Running"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    } else {
                        GlyphIcon(glyph = Glyph.PLAY, tint = Background, size = 16.dp)
                        Spacer(Modifier.width(8.dp))
                        Text(L.t("시작하기", "Start"), fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            if (message.isNotBlank()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(WarningTint)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .background(Warning, CircleShape)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        message,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = Warning,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            // ---------------- 사용 방법 (접이식 — v1.0.5: 모든 권한이 허용되면 숨김)
            if (!allPermissionsGranted) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { showGuide = !showGuide }
                    .padding(vertical = 4.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        L.t("사용 방법", "How to use"),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = TextSecondary,
                        modifier = Modifier.weight(1f)
                    )
                    GlyphIcon(
                        glyph = Glyph.CHEVRON,
                        tint = TextTertiary,
                        size = 16.dp,
                        modifier = Modifier.graphicsLayer { rotationZ = if (showGuide) 180f else 0f }
                    )
                }
                if (showGuide) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        L.t(
                            "처음 실행하면 마이크·알림 권한 팝업 → 접근성 서비스 설정 화면이 차례로 열리고, " +
                                "마이크·알림과 접근성 서비스를 허용하면 이 안내가 사라지고 시작할 수 있습니다.\n" +
                                "시작하면 화면 공유를 허용하세요. 실행 중에는 화면 가장자리가 상태에 따라 은은하게 빛나고(대기·듣는 중엔 부드럽게, " +
                                "AI가 말하거나 클릭·툴을 실행 중일 때는 더 선명하고 빠르게 펄스), " +
                                "말할 때만 화면 아래쪽에 자막이 떠서 말이 끝나면 약 2초 뒤 부드럽게 사라집니다. " +
                                "화면 하단에는 현재 사용 중인 AI(Gemini) 배지가 항상 표시되고, 배지를 누르면 오버레이 채팅 입력창이 열려 글로도 메시지를 보낼 수 있어요. " +
                                "AI 사용 중에도 화면 터치는 그대로 동작합니다. " +
                                "마이크 끄기/켜기와 AI 중지는 상단 알림창의 버튼이나 이 앱 화면에서 제어할 수 있어요. " +
                                "말을 못 하는 상황에서는 실행 중인 이 화면의 채팅 입력창(‘메시지 입력…’)에 글자를 써서 보내거나 알림창의 답장으로도 AI에게 말할 수 있어요. " +
                                "화면 중앙의 마우스 커서가 탭·스와이프 위치로 미끄러져 이동한 뒤 클릭/드래그를 보여 줍니다. " +
                                "AI가 말하는 중에 말을 걸어도 하던 말을 끊지 않고, 내 말은 다음 턴에 이어받아요. " +
                                "이어폰을 쓰면 스피커 에코가 줄어 인식이 더 정확해요.",
                            "On first launch, the microphone & notification prompt → Accessibility settings open in order. " +
                                "Once microphone, notifications and the accessibility service are allowed, this guide disappears and you can start.\n" +
                                "When you start, allow screen sharing. While running, the screen edges glow softly based on the state (gently while idle or listening, " +
                                "brighter and faster while the AI speaks or runs taps and tools), and captions appear at the bottom only while someone is speaking, " +
                                "fading out about 2 seconds after speech ends. " +
                                "The active AI (Gemini) badge is always shown at the bottom; tap it to open an overlay chat input and send messages by text. " +
                                "Touch on the screen keeps working while the AI is active. " +
                                "Mute/unmute and stop are available from the notification buttons or this app screen. " +
                                "If you can't speak, type in the chat box on this screen (‘Type a message…’) or reply from the notification. " +
                                "A cursor glides to tap and swipe positions and shows the click/drag. " +
                                "You can interrupt the AI while it speaks, and your words are handled on the next turn. " +
                                "Earphones reduce speaker echo and improve recognition."
                        ),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = TextTertiary
                    )
                }
            }
            }
            Spacer(Modifier.height(12.dp))
        }

        // v1.1.3: 상단 우측 ⚙ 설정 창
        if (showSettings) {
            SettingsDialog(
                memoryEnabled = memoryEnabled,
                memoryCount = memoryCount,
                captionsEnabled = captionsEnabled,
                onCaptionsEnabledChange = { enabled ->
                    captionsEnabled = enabled
                    settings.captionsEnabled = enabled
                    try {
                        SkyForegroundService.instance?.onCaptionsSettingChanged(enabled)
                    } catch (_: Throwable) {
                    }
                },
                appLanguage = appLanguage,
                onLanguageChange = { lang ->
                    appLanguage = lang
                    L.apply(context, lang)
                    // 실행 중이면 오버레이 배지·알림 문구도 즉시 새 언어로 갱신한다.
                    try {
                        SkyForegroundService.instance?.onLanguageChanged()
                    } catch (_: Throwable) {
                    }
                },
                onMemoryEnabledChange = { enabled ->
                    memoryEnabled = enabled
                    settings.memoryEnabled = enabled
                    memoryCount = memoryStore.totalCount()
                },
                onOpenMemory = {
                    memoryCount = memoryStore.totalCount()
                    showSettings = false
                    showMemoryDialog = true
                },
                onDismiss = { showSettings = false }
            )
        }

        // v1.1.4: 저장된 기억 관리 창 (장기 기억 · 최근 시킨 일 · 개별 삭제 · 전체 비우기 · 직접 추가)
        if (showMemoryDialog) {
            MemoryDialog(
                store = memoryStore,
                memoryEnabled = memoryEnabled,
                onDismiss = {
                    memoryCount = memoryStore.totalCount()
                    showMemoryDialog = false
                }
            )
        }
    }
}

// ---------------------------------------------------------------- v1.1.3 설정 버튼 · 설정 창

@Composable
private fun SettingsButton(onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    PressScale { _ ->
        Box(
            modifier = Modifier
                .size(38.dp)
                .clip(shape)
                .background(Surface2)
                .border(1.dp, BorderSubtle, shape)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center
        ) {
            GlyphIcon(glyph = Glyph.SETTINGS, tint = TextSecondary, size = 18.dp)
        }
    }
}

@Composable
private fun SettingsDialog(
    memoryEnabled: Boolean,
    memoryCount: Int,
    captionsEnabled: Boolean,
    onCaptionsEnabledChange: (Boolean) -> Unit,
    appLanguage: AppLanguage,
    onLanguageChange: (AppLanguage) -> Unit,
    onMemoryEnabledChange: (Boolean) -> Unit,
    onOpenMemory: () -> Unit,
    onDismiss: () -> Unit
) {
    // v1.1.12: 펼침형 언어 선택창 상태 — 설정 창을 열면 접힌 상태로 시작한다.
    var languageMenuExpanded by remember { mutableStateOf(false) }
    val languageChevronRotation by animateFloatAsState(
        targetValue = if (languageMenuExpanded) 180f else 0f,
        animationSpec = tween(220),
        label = "languageChevron"
    )
    // v1.1.12(덮어쓰기): 설정 창 내부 스크롤 상태.
    // 언어 목록이 펼쳐지는 동안 AnimatedVisibility(expandVertically)가 내용 높이를 매 프레임 키우면 그만큼 maxValue가 커진다.
    // animateScrollTo로 뒤따라가면 매 프레임 취소·재시작되어 박자가 어긋나므로, maxValue가 커질 때마다
    // scrollTo(max)로 즉시 같은 픽셀만큼 내려 펼침 곡선과 스크롤이 1:1로 정확히 함께 움직이게 한다.
    // 펼침이 끝나 maxValue가 더 이상 커지지 않으면 아무 동작도 하지 않고, 사용자가 수동으로 스크롤할 때도 간섭하지 않는다.
    val settingsScrollState = rememberScrollState()
    LaunchedEffect(languageMenuExpanded) {
        if (!languageMenuExpanded) return@LaunchedEffect
        var previousMax = settingsScrollState.maxValue
        snapshotFlow { settingsScrollState.maxValue }.collect { max ->
            if (max > previousMax && max > settingsScrollState.value && !settingsScrollState.isScrollInProgress) {
                settingsScrollState.scrollTo(max)
            }
            previousMax = max
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface1,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(20.dp),
        title = {
            Text(
                L.t("설정", "Settings"),
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextPrimary
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(settingsScrollState),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // v1.1.4: 영구 메모리 섹션
                Text(
                    L.t("영구 메모리", "Persistent memory"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            L.t("기억 켜기", "Turn on memory"),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = TextPrimary
                        )
                        Text(
                            L.t("시킨 일과 취향·중요 정보를 저장해 두고, 앱을 껐다 켜도 다음 대화에서 이어서 기억해요.", "Saves your requests, preferences and important details, and remembers them in the next conversation even after restarting the app."),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = TextSecondary
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = memoryEnabled,
                        onCheckedChange = onMemoryEnabledChange,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AccentLive,
                            checkedBorderColor = AccentLive,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = Surface3,
                            uncheckedBorderColor = BorderSubtle
                        )
                    )
                }
                MemoryManageButton(
                    label = L.t("저장된 기억 보기 (${memoryCount}개)", "View saved memories (${memoryCount})"),
                    onClick = onOpenMemory
                )

                HorizontalDivider(color = DividerHairline)

                // v1.2.8-test (code 61): 자막 표시 설정 — 꺼져 있으면 플로팅 자막만 숨긴다.
                Text(
                    L.t("자막", "Captions"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            L.t("자막 표시", "Show captions"),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = TextPrimary
                        )
                        Text(
                            L.t(
                                "음성 대화와 실행 상태를 화면 아래에 자막으로 보여줘요.",
                                "Shows spoken words and activity as captions at the bottom."
                            ),
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            color = TextSecondary
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Switch(
                        checked = captionsEnabled,
                        onCheckedChange = onCaptionsEnabledChange,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.White,
                            checkedTrackColor = AccentLive,
                            checkedBorderColor = AccentLive,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = Surface3,
                            uncheckedBorderColor = BorderSubtle
                        )
                    )
                }

                HorizontalDivider(color = DividerHairline)

                // v1.1.12: 펼침형 언어 선택창 — 평소에는 현재 언어 1줄 박스만 보이고,
                // 탭하면 셰브론이 180° 회전하며 AnimatedVisibility로 부드럽게 펼쳐진다.
                Text(
                    L.t("언어", "Language"),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary
                )
                val languageShape = RoundedCornerShape(12.dp)
                // v1.1.12(덮어쓰기): animateContentSize를 겹치지 않는다.
                // AnimatedVisibility(expandVertically)가 이미 220ms 곡선으로 높이를 그리므로,
                // 컨테이너에 spring animateContentSize를 또 걸면 이중 이징으로 늦게 따라와 어색해진다.
                // 컨테이너 높이는 AnimatedVisibility 높이를 그대로 따라 매 프레임 1:1로 늘어난다.
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(languageShape)
                        .background(Surface2)
                        .border(
                            1.dp,
                            if (languageMenuExpanded) BorderFocus else BorderSubtle,
                            languageShape
                        )
                ) {
                    // 1줄 선택 박스: 현재 선택된 언어 이름 + ∨/∧ 셰브론
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { languageMenuExpanded = !languageMenuExpanded }
                            .padding(horizontal = 14.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            Modifier
                                .size(6.dp)
                                .background(AccentLive, CircleShape)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            L.languageLabel(appLanguage),
                            color = TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        GlyphIcon(
                            glyph = Glyph.CHEVRON,
                            tint = TextSecondary,
                            size = 16.dp,
                            modifier = Modifier.graphicsLayer { rotationZ = languageChevronRotation }
                        )
                    }
                    AnimatedVisibility(
                        visible = languageMenuExpanded,
                        enter = expandVertically(
                            animationSpec = tween(220, easing = FastOutSlowInEasing)
                        ) + fadeIn(tween(180)),
                        exit = shrinkVertically(
                            animationSpec = tween(200, easing = FastOutSlowInEasing)
                        ) + fadeOut(tween(150))
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(0.5.dp)
                                    .background(DividerHairline)
                            )
                            Column(
                                modifier = Modifier.padding(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                AppLanguage.entries.forEach { option ->
                                    val description = when (option) {
                                        AppLanguage.SYSTEM -> L.t("기기 언어 설정을 따릅니다", "Follows your device language")
                                        AppLanguage.KO -> L.t("앱을 한국어로 표시합니다", "Shows the app in Korean")
                                        AppLanguage.EN -> L.t("앱을 영어로 표시합니다", "Shows the app in English")
                                    }
                                    LanguageOptionRow(
                                        label = L.languageLabel(option),
                                        description = description,
                                        selected = appLanguage == option
                                    ) {
                                        onLanguageChange(option)
                                        languageMenuExpanded = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            PressScale { _ ->
                Button(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 18.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Surface3,
                        contentColor = TextPrimary
                    ),
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(L.t("닫기", "Close"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

@Composable
private fun MemoryManageButton(label: String, onClick: () -> Unit) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Surface2)
            .border(1.dp, BorderSubtle, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            modifier = Modifier.weight(1f)
        )
        Text("›", fontSize = 18.sp, color = TextSecondary)
    }
}

/** v1.1.4: 저장된 장기 기억·최근 시킨 일을 보고 개별 삭제 · 전체 비우기 · 직접 추가하는 다크 다이얼로그 */
@Composable
private fun MemoryDialog(
    store: AgentMemoryStore,
    memoryEnabled: Boolean,
    onDismiss: () -> Unit
) {
    var snapshot by remember { mutableStateOf(store.snapshot()) }
    var showAdd by remember { mutableStateOf(false) }
    var newContent by remember { mutableStateOf("") }
    var addMessage by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Surface1,
        tonalElevation = 0.dp,
        shape = RoundedCornerShape(20.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    L.t("저장된 기억", "Saved memories"),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    L.t("${snapshot.totalCount}개", "${snapshot.totalCount} items"),
                    fontSize = 12.sp,
                    color = TextSecondary
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (!memoryEnabled) {
                    Text(
                        L.t("영구 메모리가 꺼져 있어요. 새 기억은 저장되지 않고 다음 대화에도 불러오지 않아요. (설정에서 켤 수 있어요)", "Persistent memory is off. New memories aren't saved or loaded in the next conversation. (You can turn it on in Settings.)"),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = Warning
                    )
                }
                if (memoryEnabled) {
                    if (showAdd) {
                        OutlinedTextField(
                            value = newContent,
                            onValueChange = {
                                newContent = it
                                addMessage = ""
                            },
                            placeholder = {
                                Text(L.t("예: 자주 쓰는 지도 앱: 네이버지도", "e.g. Favorite map app: Naver Map"), color = TextTertiary, fontSize = 13.sp)
                            },
                            shape = RoundedCornerShape(12.dp),
                            colors = skyTextFieldColors(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Button(
                                onClick = {
                                    if (newContent.isBlank()) {
                                        addMessage = L.t("기억할 내용을 입력해 주세요.", "Enter something to remember.")
                                    } else {
                                        val saved = store.rememberFact(newContent)
                                        if (saved != null) {
                                            newContent = ""
                                            showAdd = false
                                            addMessage = ""
                                            snapshot = store.snapshot()
                                            confirmClear = false
                                        } else {
                                            addMessage = L.t("저장하지 못했어요. 잠시 후 다시 시도해 주세요.", "Couldn't save. Please try again in a moment.")
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AccentLive,
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(L.t("추가", "Add"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            Button(
                                onClick = {
                                    showAdd = false
                                    newContent = ""
                                    addMessage = ""
                                },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 14.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Surface3,
                                    contentColor = TextPrimary
                                ),
                                modifier = Modifier.height(36.dp)
                            ) {
                                Text(L.t("취소", "Cancel"), fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                        if (addMessage.isNotEmpty()) {
                            Text(addMessage, fontSize = 11.sp, color = Warning)
                        }
                    } else {
                        MemoryManageButton(
                            label = L.t("+ 직접 추가", "+ Add manually"),
                            onClick = { showAdd = true }
                        )
                    }
                }

                if (snapshot.facts.isNotEmpty()) {
                    Text(
                        L.t("장기 기억 (${snapshot.facts.size})", "Long-term facts (${snapshot.facts.size})"),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextSecondary
                    )
                    for (fact in snapshot.facts) {
                        MemoryItemRow(
                            text = fact.content,
                            onDelete = {
                                store.deleteFact(fact.id)
                                snapshot = store.snapshot()
                                confirmClear = false
                            }
                        )
                    }
                }

                if (snapshot.activityLog.isNotEmpty()) {
                    Text(
                        L.t("최근 시킨 일 (${snapshot.activityLog.size})", "Recent requests (${snapshot.activityLog.size})"),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextSecondary
                    )
                    for (entry in snapshot.activityLog) {
                        val stamp = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(entry.timestamp))
                        MemoryItemRow(
                            text = entry.request,
                            subText = "$stamp · ${entry.result}",
                            error = !entry.success,
                            onDelete = {
                                store.deleteActivity(entry.id)
                                snapshot = store.snapshot()
                                confirmClear = false
                            }
                        )
                    }
                }

                if (snapshot.totalCount == 0) {
                    Text(
                        L.t("아직 저장된 기억이 없어요.\n무언가 시키면 여기에 자동으로 기록되고, \"이거 기억해 둬\"라고 하면 장기 기억에 저장돼요.", "No saved memories yet.\nRequests are recorded here automatically, and saying \"Remember this\" saves it as a long-term fact."),
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = TextTertiary
                    )
                }
            }
        },
        confirmButton = {
            PressScale { _ ->
                Button(
                    onClick = {
                        if (!confirmClear) {
                            if (snapshot.totalCount > 0) confirmClear = true
                        } else {
                            store.clearAll()
                            snapshot = store.snapshot()
                            confirmClear = false
                        }
                    },
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (confirmClear) Danger else Surface3,
                        contentColor = if (confirmClear) Color.White else Danger
                    ),
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(
                        if (confirmClear) L.t("한 번 더 누르면 전체 삭제", "Tap again to clear all") else L.t("전체 비우기", "Clear all"),
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        },
        dismissButton = {
            PressScale { _ ->
                Button(
                    onClick = onDismiss,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Surface2,
                        contentColor = TextPrimary
                    ),
                    modifier = Modifier.height(40.dp)
                ) {
                    Text(L.t("닫기", "Close"), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    )
}

@Composable
private fun MemoryItemRow(
    text: String,
    subText: String? = null,
    error: Boolean = false,
    onDelete: () -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Surface2)
            .border(1.dp, BorderSubtle, shape)
            .padding(start = 12.dp, top = 9.dp, bottom = 9.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                color = TextPrimary
            )
            if (!subText.isNullOrBlank()) {
                Text(
                    subText,
                    fontSize = 11.sp,
                    lineHeight = 15.sp,
                    color = if (error) Danger else TextSecondary
                )
            }
        }
        Spacer(Modifier.width(6.dp))
        Box(
            modifier = Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onDelete),
            contentAlignment = Alignment.Center
        ) {
            Text(
                "×",
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                color = TextSecondary
            )
        }
    }
}

// ---------------------------------------------------------------- 리디자인 공통 컴포넌트

@Composable
internal fun SurfaceCard(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    val shape = RoundedCornerShape(20.dp)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Surface1)
            .border(1.dp, BorderSubtle, shape)
            .animateContentSize(
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMediumLow
                )
            )
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
internal fun skyTextFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = TextPrimary,
    unfocusedTextColor = TextPrimary,
    focusedContainerColor = Surface2,
    unfocusedContainerColor = Surface2,
    cursorColor = AccentLive,
    focusedBorderColor = BorderFocus,
    unfocusedBorderColor = BorderSubtle,
    focusedLabelColor = TextSecondary,
    unfocusedLabelColor = TextTertiary,
    focusedSupportingTextColor = TextTertiary,
    unfocusedSupportingTextColor = TextTertiary
)

/** 누르면 0.97로 아주 살짝 눌렸다가 튀지 않고 매끄럽게 복귀한다. (No-Bouncy) */
@Composable
internal fun PressScale(
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable (MutableInteractionSource) -> Unit
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) 0.97f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessHigh
        ),
        label = "pressScale"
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

/** 상단 우측 READY / LIVE 캡슐 배지 (6dp 점 + 라벨) */
@Composable
private fun StatusBadge(running: Boolean) {
    val bg = if (running) Color(0x1A3B82F6) else Surface2
    val dot = if (running) AccentLive else TextSecondary
    val labelColor = if (running) AccentLive else TextSecondary
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(100))
            .background(bg)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (running) {
            PulsingDot(color = dot, size = 6.dp)
        } else {
            Box(Modifier.size(6.dp).background(dot, CircleShape))
        }
        Spacer(Modifier.width(6.dp))
        Text(
            if (running) "LIVE" else "READY",
            color = labelColor,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.4.sp
        )
    }
}

/** 상태 카드 왼쪽 점: 실행 중에는 1.8초 주기로 은은한 펄스 링 */
@Composable
private fun StatusDot(running: Boolean, color: Color) {
    val transition = rememberInfiniteTransition(label = "statusPulse")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulseProgress"
    )
    Box(modifier = Modifier.size(16.dp), contentAlignment = Alignment.Center) {
        if (running) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .graphicsLayer {
                        val s = 1f + pulse * 1.2f
                        scaleX = s
                        scaleY = s
                        alpha = ((1f - pulse) * 0.4f).coerceIn(0f, 1f)
                    }
                    .background(color, CircleShape)
            )
        }
        Box(
            modifier = Modifier
                .size(6.dp)
                .background(color, CircleShape)
        )
    }
}

@Composable
private fun PulsingDot(color: Color, size: Dp) {
    val transition = rememberInfiniteTransition(label = "badgePulse")
    val pulse by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1800, easing = LinearOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "badgePulseProgress"
    )
    Box(modifier = Modifier.size(size), contentAlignment = Alignment.Center) {
        Box(
            modifier = Modifier
                .size(size)
                .graphicsLayer {
                    val s = 1f + pulse * 1.2f
                    scaleX = s
                    scaleY = s
                    alpha = ((1f - pulse) * 0.4f).coerceIn(0f, 1f)
                }
                .background(color, CircleShape)
        )
        Box(modifier = Modifier.size(size).background(color, CircleShape))
    }
}

/** v1.0.9: 펼침형 모델 선택창의 옵션 행 — 선택된 항목은 뮤티드 블루와 체크로 표시된다. */
@Composable
private fun ModelOptionRow(
    label: String,
    description: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    highlightDescription: Boolean = false,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Color(0x1F3B82F6) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            // 긴 모델 ID도 잘리지 않게 30자 이상은 11sp로 줄인다.
            Text(
                label,
                color = if (selected) TextPrimary else TextBody,
                fontSize = if (label.length >= 30) 11.sp else 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                description,
                color = when {
                    highlightDescription -> AccentLive
                    selected -> TextSecondary
                    else -> TextTertiary
                },
                fontSize = 10.sp,
                fontWeight = if (highlightDescription) FontWeight.Medium else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            GlyphIcon(glyph = Glyph.CHECK_CIRCLE, tint = AccentLive, size = 16.dp)
        }
    }
}

/** v1.1.12: 펼침형 언어 선택창의 옵션 행 — 선택된 항목은 뮤티드 블루와 체크로 표시된다. */
@Composable
private fun LanguageOptionRow(
    label: String,
    description: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (selected) Color(0x1F3B82F6) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                label,
                color = if (selected) TextPrimary else TextBody,
                fontSize = 13.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                description,
                color = if (selected) TextSecondary else TextTertiary,
                fontSize = 10.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        if (selected) {
            Spacer(Modifier.width(8.dp))
            GlyphIcon(glyph = Glyph.CHECK_CIRCLE, tint = AccentLive, size = 16.dp)
        }
    }
}

@Composable
private fun PermissionRow(
    title: String,
    desc: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                title,
                fontWeight = FontWeight.Medium,
                color = TextPrimary,
                fontSize = 14.sp
            )
            Text(desc, color = TextTertiary, fontSize = 12.sp)
        }
        if (granted) {
            GlyphIcon(glyph = Glyph.CHECK_CIRCLE, tint = Success, size = 18.dp)
        } else {
            PressScale { interactionSource ->
                Button(
                    onClick = onAction,
                    interactionSource = interactionSource,
                    shape = RoundedCornerShape(8.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Surface3,
                        contentColor = TextPrimary
                    ),
                    modifier = Modifier.height(34.dp)
                ) {
                    Text(actionLabel, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

// ---------------------------------------------------------------- 미니멀 벡터 글리프 (이모지 대체)

internal enum class Glyph { PLAY, STOP, MIC, MIC_OFF, CHECK_CIRCLE, CHEVRON, SETTINGS }

/** v1.2.8-test (code 61): 웰컴 팁 카드의 한 줄(작은 색 점 + 설명). */
@Composable
private fun WelcomeTipRow(color: Color, text: String) {
    Row(verticalAlignment = Alignment.Top, modifier = Modifier.fillMaxWidth()) {
        Box(
            modifier = Modifier
                .padding(top = 5.dp)
                .size(6.dp)
                .background(color, CircleShape)
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            color = TextSecondary,
            modifier = Modifier.weight(1f)
        )
    }
}

@Composable
internal fun GlyphIcon(
    glyph: Glyph,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 18.dp
) {
    Canvas(modifier = modifier.size(size)) {
        val w = this.size.width
        val h = this.size.height
        val strokeWidth = w * 0.10f
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (glyph) {
            Glyph.PLAY -> {
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.20f)
                    lineTo(w * 0.80f, h * 0.50f)
                    lineTo(w * 0.30f, h * 0.80f)
                    close()
                }
                drawPath(p, tint)
            }
            Glyph.STOP -> {
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.27f, h * 0.27f),
                    size = Size(w * 0.46f, h * 0.46f),
                    cornerRadius = CornerRadius(w * 0.10f, w * 0.10f)
                )
            }
            Glyph.MIC, Glyph.MIC_OFF -> {
                val slash = glyph == Glyph.MIC_OFF
                // 캡슐 (마이크 몸통)
                drawRoundRect(
                    color = tint,
                    topLeft = Offset(w * 0.36f, h * 0.12f),
                    size = Size(w * 0.28f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.14f, w * 0.14f)
                )
                // 수음 아치
                drawArc(
                    color = tint,
                    startAngle = 0f,
                    sweepAngle = 180f,
                    useCenter = false,
                    topLeft = Offset(w * 0.26f, h * 0.28f),
                    size = Size(w * 0.48f, h * 0.36f),
                    style = stroke
                )
                // 줄기 + 받침
                drawLine(
                    color = tint,
                    start = Offset(w * 0.50f, h * 0.64f),
                    end = Offset(w * 0.50f, h * 0.84f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
                drawLine(
                    color = tint,
                    start = Offset(w * 0.36f, h * 0.86f),
                    end = Offset(w * 0.64f, h * 0.86f),
                    strokeWidth = strokeWidth,
                    cap = StrokeCap.Round
                )
                if (slash) {
                    drawLine(
                        color = tint,
                        start = Offset(w * 0.18f, h * 0.18f),
                        end = Offset(w * 0.82f, h * 0.82f),
                        strokeWidth = strokeWidth * 1.15f,
                        cap = StrokeCap.Round
                    )
                }
            }
            Glyph.CHECK_CIRCLE -> {
                drawCircle(
                    color = tint,
                    radius = w * 0.42f,
                    center = Offset(w * 0.5f, h * 0.5f),
                    style = stroke
                )
                val p = Path().apply {
                    moveTo(w * 0.30f, h * 0.52f)
                    lineTo(w * 0.45f, h * 0.66f)
                    lineTo(w * 0.72f, h * 0.36f)
                }
                drawPath(p, tint, style = stroke)
            }
            Glyph.CHEVRON -> {
                val p = Path().apply {
                    moveTo(w * 0.28f, h * 0.40f)
                    lineTo(w * 0.50f, h * 0.62f)
                    lineTo(w * 0.72f, h * 0.40f)
                }
                drawPath(p, tint, style = stroke)
            }
            Glyph.SETTINGS -> {
                // v1.1.3: 톱니바퀴(⚙) — 바깥 링 + 8개 이빨 + 가운데 구명
                val cx = w * 0.5f
                val cy = h * 0.5f
                val ring = w * 0.27f
                val toothOuter = w * 0.43f
                for (i in 0 until 8) {
                    val angle = Math.toRadians((i * 45).toDouble())
                    val cos = kotlin.math.cos(angle).toFloat()
                    val sin = kotlin.math.sin(angle).toFloat()
                    drawLine(
                        color = tint,
                        start = Offset(cx + cos * ring, cy + sin * ring),
                        end = Offset(cx + cos * toothOuter, cy + sin * toothOuter),
                        strokeWidth = strokeWidth * 1.35f,
                        cap = StrokeCap.Round
                    )
                }
                drawCircle(
                    color = tint,
                    radius = ring,
                    center = Offset(cx, cy),
                    style = stroke
                )
                drawCircle(
                    color = tint,
                    radius = w * 0.085f,
                    center = Offset(cx, cy),
                    style = stroke
                )
            }
        }
    }
}

private fun recordAudioGranted(context: Context): Boolean =
    ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED

/** Android 13+(API 33+)부터 알림 권한(POST_NOTIFICATIONS)이 필수다. 그 미만에서는 항상 허용으로 본다. */
private fun notificationPermissionGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

/** v1.2.7-test (code 52): Android 12+(API 31+) 블루투스 권한. 그 미만에서는 항상 허용으로 본다. */
private fun bluetoothConnectGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.BLUETOOTH_CONNECT
        ) == PackageManager.PERMISSION_GRANTED

/** 첫 실행/권한 버튼에서 바로 요청할 런타임 권한 배열(마이크 + API 33+ 알림 + API 31+ 블루투스). */
private fun runtimePermissionArray(): Array<String> {
    val out = ArrayList<String>(3)
    out.add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= 33) out.add(Manifest.permission.POST_NOTIFICATIONS)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) out.add(Manifest.permission.BLUETOOTH_CONNECT)
    return out.toTypedArray()
}

private fun openAccessibilitySettings(context: Context) {
    try {
        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    } catch (_: Throwable) {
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
