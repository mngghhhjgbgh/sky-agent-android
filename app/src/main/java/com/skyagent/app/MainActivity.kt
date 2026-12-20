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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.graphics.Color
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
            primary = Color(0xFF60A5FA),
            onPrimary = Color(0xFF0B1220),
            background = Color(0xFF0B1220),
            surface = Color(0xFF111827),
            onSurface = Color(0xFFE5E7EB),
            onBackground = Color(0xFFE5E7EB)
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Sky Agent", fontSize = 28.sp, fontWeight = FontWeight.Bold, color = Color(0xFFF8FAFC))
        Text(
            "Gemini Live 실시간 화면 공유 · 양방향 음성 · 폰 제어 어시스턴트",
            fontSize = 13.sp,
            color = Color(0xFF94A3B8)
        )

        // ---------------- 상태 카드
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        Modifier
                            .size(10.dp)
                            .background(
                                if (running) Color(0xFF22C55E) else Color(0xFF64748B),
                                CircleShape
                            )
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "상태: $status",
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFFE2E8F0)
                    )
                }
                if (turns.isNotEmpty()) {
                    Text("실시간 자막 / 대화", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color(0xFF0B1220), RoundedCornerShape(10.dp))
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        turns.takeLast(6).forEachIndexed { index, turn ->
                            if (index > 0) {
                                HorizontalDivider(color = Color(0xFF1F2937))
                            }
                            if (turn.userText.isNotBlank()) {
                                Text("🙋 나: ${turn.userText.trim()}", fontSize = 13.sp, color = Color(0xFF93C5FD))
                            }
                            if (turn.agentText.isNotBlank()) {
                                Text("🤖 AI: ${turn.agentText.trim()}", fontSize = 13.sp, color = Color(0xFFE2E8F0))
                            }
                        }
                    }
                }
                if (toolLog.isNotEmpty()) {
                    Text("최근 도구", fontSize = 12.sp, color = Color(0xFF94A3B8))
                    toolLog.forEach { line ->
                        Text("· $line", fontSize = 12.sp, color = Color(0xFFA7F3D0))
                    }
                }
                if (running) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = {
                            val svc = SkyForegroundService.instance
                            if (svc != null) {
                                svc.toggleMute()
                            } else {
                                startServiceAction(context, SkyForegroundService.ACTION_TOGGLE_MUTE)
                            }
                        }) {
                            Text(if (muted) "🔇 음소거 해제" else "🎤 음소거")
                        }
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
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444))
                        ) {
                            Text("⏹ 중지", color = Color.White)
                        }
                    }
                }
            }
        }

        // ---------------- 설정 카드
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "1. Gemini API 키와 모델",
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF1F5F9)
                )
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Gemini API 키") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = modelId,
                    onValueChange = { modelId = it },
                    label = { Text("모델 ID") },
                    singleLine = true,
                    supportingText = { Text("기본 gemini-live-1 (권장) · 대안 gemini-4-live") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = {
                        settings.apiKey = apiKey
                        settings.modelId = modelId
                        apiKey = settings.apiKey
                        modelId = settings.modelId
                        message = "API 키와 모델을 암호화 저장했어요."
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("💾 API 키 · 모델 저장 (EncryptedSharedPreferences)")
                }
            }
        }

        // ---------------- 권한 카드
        Card(
            colors = CardDefaults.cardColors(containerColor = Color(0xFF111827)),
            shape = RoundedCornerShape(16.dp)
        ) {
            Column(
                Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    "2. 권한 켜기 (순서대로)",
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFF1F5F9)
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
                HorizontalDivider(color = Color(0xFF1F2937))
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
                HorizontalDivider(color = Color(0xFF1F2937))
                PermissionRow(
                    title = "접근성 서비스",
                    desc = "탭 · 스와이프 · 입력 · 앱 열기 실행",
                    granted = accessibilityOn,
                    buttonLabel = "설정 열기",
                    onClick = {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                )
                HorizontalDivider(color = Color(0xFF1F2937))
                PermissionRow(
                    title = "화면 공유",
                    desc = "1 FPS JPEG로 화면을 실시간 전송",
                    granted = running,
                    buttonLabel = "시작과 함께 허용",
                    onClick = { startSession() }
                )
            }
        }

        // ---------------- 시작 버튼
        Button(
            onClick = { startSession() },
            enabled = !running,
            modifier = Modifier
                .fillMaxWidth()
                .height(54.dp),
            shape = RoundedCornerShape(14.dp)
        ) {
            Text(
                if (running) "실행 중…" else "▶ 시작 (화면 공유 허용)",
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = if (running) Color(0xFF94A3B8) else Color(0xFF0B1220)
            )
        }

        if (message.isNotBlank()) {
            Text(message, fontSize = 13.sp, color = Color(0xFFFDE68A))
        }

        Text(
            "사용법: API 키 저장 → ① 마이크 허용 → ② 오버레이 켜기 → ③ 접근성 서비스 켜기 → 시작 → 화면 공유 허용. " +
                "실행 중에는 플로팅 자막 박스(기본 화면 아래쪽, 드래그로 이동)에서 내 말과 AI 답변을 실시간으로 볼 수 있고, " +
                "음소거(🎤), 자막 접기(자막▾), 즉시 중지(⏹)를 할 수 있어요. " +
                "AI가 말하는 중에 말을 걸어도 하던 말을 끊지 않고 이어가며, 내 말은 다음 턴에 자연스럽게 이어받아요. " +
                "이어폰을 쓰면 스피커 에코가 줄어 인식이 더 정확해요.",
            fontSize = 12.sp,
            color = Color(0xFF94A3B8)
        )
        Spacer(Modifier.height(24.dp))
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
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.SemiBold, color = Color(0xFFE2E8F0), fontSize = 14.sp)
            Text(desc, color = Color(0xFF94A3B8), fontSize = 12.sp)
        }
        Text(
            if (granted) "✅ 켜짐" else "⬜ 꺼짐",
            color = if (granted) Color(0xFF86EFAC) else Color(0xFFFCA5A5),
            fontSize = 12.sp
        )
        if (!granted) {
            Spacer(Modifier.width(8.dp))
            OutlinedButton(
                onClick = onClick,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(buttonLabel, fontSize = 12.sp)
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
