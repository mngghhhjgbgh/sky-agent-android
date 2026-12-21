package com.skyagent.app

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.skyagent.app.local.DownloadStatus
import com.skyagent.app.local.LocalModelEntry
import com.skyagent.app.local.LocalModelsRepository
import com.skyagent.app.local.ModelDownloadState
import com.skyagent.app.settings.SecureSettings
import kotlinx.coroutines.launch
import java.util.Locale

/** 바이트 크기를 사람이 읽기 쉬운 MB / GB 문자열로 바꾼다. */
internal fun formatModelSize(bytes: Long): String {
    if (bytes <= 0L) return "크기 미상"
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.0f MB", mb)
    }
}

/**
 * v1.1.0: 별도 '로컬 모델' 창.
 *  - 폰에 내려받아 쓸 수 있는 온디바이스 LLM 목록(공개 URL 검증 완료) + 사용자 URL 추가 + 로컬 파일 가져오기
 *  - 모델별 용량·실시간 진행률 바(%)·다운로드/일시정지/이어받기/재시도·완료 시 '사용하기'·삭제(용량 확보)
 */
@Composable
internal fun LocalModelsScreen(
    settings: SecureSettings,
    onUseModel: () -> Unit
) {
    val context = LocalContext.current
    val repo = remember { LocalModelsRepository.get(context) }
    val entries by repo.entries.collectAsState()
    val states by repo.states.collectAsState()
    val selectedPath by repo.selectedPath.collectAsState()
    val importState by repo.importState.collectAsState()
    val scope = rememberCoroutineScope()

    var message by remember { mutableStateOf("") }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }
    var customName by remember { mutableStateOf("") }
    var customUrl by remember { mutableStateOf("") }
    var importing by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importing = true
            message = ""
            scope.launch {
                val result = repo.importFromUri(uri)
                importing = false
                message = result
            }
        }
    }

    val usedBytes = entries.sumOf { e ->
        val st = states[e.id]
        if (st?.status == DownloadStatus.COMPLETED) (st?.downloadedBytes ?: 0L) else 0L
    }

    // ---------------- 저장 공간 안내
    SurfaceCard {
        Text(
            "로컬 모델",
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            fontSize = 14.sp
        )
        Text(
            "폰(앱 내부 저장소 local_models)에 내려받아 API 키 없이 실행할 모델을 관리해요. " +
                "다운로드는 이어받기를 지원하고, 일시정지한 뒤 다시 눌러 이어받을 수 있어요.",
            color = TextTertiary,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )
        Text(
            "저장된 모델 용량: ${formatModelSize(usedBytes)}",
            color = TextSecondary,
            fontSize = 12.sp
        )
    }

    // ---------------- 파일 가져오기 진행률
    if (importing) {
        val imp = importState
        SurfaceCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "로컬 파일 가져오는 중…",
                        color = TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                    if (imp != null) {
                        Text(
                            if (imp.totalBytes > 0L) {
                                "${imp.percent}% · ${formatModelSize(imp.downloadedBytes)} / ${formatModelSize(imp.totalBytes)}"
                            } else {
                                formatModelSize(imp.downloadedBytes)
                            },
                            color = TextSecondary,
                            fontSize = 11.sp
                        )
                    }
                }
            }
            if (imp != null && imp.totalBytes > 0L) {
                LinearProgressIndicator(
                    progress = imp.percent / 100f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = AccentLive,
                    trackColor = Surface3
                )
            }
        }
    }

    // ---------------- 모델 목록
    entries.forEach { entry ->
        val st = states[entry.id] ?: ModelDownloadState()
        val filePath = repo.fileFor(entry).absolutePath
        val canDelete = when (st.status) {
            DownloadStatus.IMPORTING -> false
            DownloadStatus.NOT_DOWNLOADED -> !entry.builtIn && entry.url.isNotBlank()
            else -> true
        }
        ModelEntryCard(
            entry = entry,
            state = st,
            selected = selectedPath.isNotEmpty() && selectedPath == filePath,
            canDelete = canDelete,
            onDownload = {
                repo.startDownload(entry.id)
                message = ""
            },
            onPause = { repo.pauseDownload(entry.id) },
            onAskDelete = {
                confirmDeleteId = entry.id
                message = ""
            },
            onUse = {
                if (repo.selectModel(entry)) {
                    message = "'${entry.name}' 모델을 사용하도록 선택했어요."
                    onUseModel()
                } else {
                    message = "모델 파일이 아직 준비되지 않았어요."
                }
            }
        )
    }

    // ---------------- v1.1.2: 삭제 확인 다이얼로그 (스크롤 안 버튼 대신 모달 다이얼로그로 확실하게 확인)
    val deleteTarget = confirmDeleteId?.let { id -> entries.firstOrNull { it.id == id } }
    LaunchedEffect(confirmDeleteId, deleteTarget) {
        if (confirmDeleteId != null && deleteTarget == null) confirmDeleteId = null
    }
    if (deleteTarget != null) {
        val targetState = states[deleteTarget.id]
        val targetSize = formatModelSize(
            if (targetState != null && targetState.downloadedBytes > 0L) targetState.downloadedBytes
            else deleteTarget.sizeBytes
        )
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            containerColor = Surface1,
            titleContentColor = TextPrimary,
            textContentColor = TextSecondary,
            title = {
                Text("모델 삭제", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            },
            text = {
                Text(
                    "'${deleteTarget.name}' ($targetSize) 모델 파일을 폰에서 삭제할까요?\n" +
                        "삭제하면 다시 쓰려면 다시 다운로드해야 해요.",
                    fontSize = 13.sp,
                    lineHeight = 19.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val result = repo.deleteModel(deleteTarget.id)
                    confirmDeleteId = null
                    message = result
                }) {
                    Text("삭제", color = Danger, fontWeight = FontWeight.SemiBold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteId = null }) {
                    Text("취소", color = TextSecondary)
                }
            }
        )
    }

    // ---------------- 로컬 파일 선택 (SAF OpenDocument)
    SurfaceCard {
        Text(
            "파일에서 추가",
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            fontSize = 14.sp
        )
        Text(
            "폰에 받아 둔 .task · .litertlm · .bin 모델 파일을 골라 목록에 등록해요. " +
                "파일은 앱 내부 저장소(local_models)로 복사된 뒤 사용할 수 있어요.",
            color = TextTertiary,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )
        PressScale { interactionSource ->
            Button(
                onClick = {
                    if (!importing) {
                        try {
                            filePicker.launch(arrayOf("*/*"))
                        } catch (t: Throwable) {
                            message = "파일 선택창을 열지 못했어요: ${t.message ?: t.javaClass.simpleName}"
                        }
                    }
                },
                enabled = !importing,
                interactionSource = interactionSource,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Surface3,
                    contentColor = TextPrimary,
                    disabledContainerColor = Surface2,
                    disabledContentColor = TextTertiary
                ),
                modifier = Modifier.height(42.dp)
            ) {
                Text("로컬 파일 선택", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    // ---------------- 커스텀 다운로드 URL 추가
    SurfaceCard {
        Text(
            "URL로 추가",
            fontWeight = FontWeight.SemiBold,
            color = TextPrimary,
            fontSize = 14.sp
        )
        Text(
            "직접 준비한 공개 다운로드 URL 을 목록에 추가할 수 있어요. (.task / .litertlm / .bin)",
            color = TextTertiary,
            fontSize = 11.sp,
            lineHeight = 16.sp
        )
        OutlinedTextField(
            value = customName,
            onValueChange = { customName = it },
            label = { Text("이름 (선택)") },
            placeholder = { Text("예: 내 모델") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = skyTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        OutlinedTextField(
            value = customUrl,
            onValueChange = { customUrl = it },
            label = { Text("다운로드 URL") },
            placeholder = { Text("https://.../model.task 또는 .litertlm") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            colors = skyTextFieldColors(),
            modifier = Modifier.fillMaxWidth()
        )
        PressScale { interactionSource ->
            Button(
                onClick = {
                    if (customUrl.isBlank()) {
                        message = "다운로드 URL 을 입력해 주세요."
                    } else {
                        message = repo.addCustomUrl(customName, customUrl)
                        customName = ""
                        customUrl = ""
                    }
                },
                interactionSource = interactionSource,
                shape = RoundedCornerShape(10.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = Surface3,
                    contentColor = TextPrimary
                ),
                modifier = Modifier.height(42.dp)
            ) {
                Text("목록에 추가", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
}

@Composable
private fun ModelEntryCard(
    entry: LocalModelEntry,
    state: ModelDownloadState,
    selected: Boolean,
    canDelete: Boolean,
    onDownload: () -> Unit,
    onPause: () -> Unit,
    onAskDelete: () -> Unit,
    onUse: () -> Unit
) {
    SurfaceCard {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        entry.name,
                        color = TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (entry.recommended) {
                        Spacer(Modifier.width(6.dp))
                        TagChip(text = "권장", tint = AccentLive)
                    }
                    Spacer(Modifier.width(6.dp))
                    TagChip(text = entry.format, tint = TextSecondary)
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    entry.desc,
                    color = TextTertiary,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    "용량: ${formatModelSize(if (state.totalBytes > 0L) state.totalBytes else entry.sizeBytes)}",
                    color = TextSecondary,
                    fontSize = 12.sp
                )
            }
            if (selected) {
                Spacer(Modifier.width(8.dp))
                TagChip(text = "사용 중", tint = Success)
            }
        }

        // 진행률 / 상태
        when (state.status) {
            DownloadStatus.DOWNLOADING, DownloadStatus.PAUSED, DownloadStatus.ERROR, DownloadStatus.IMPORTING -> {
                val percent = state.percent.coerceIn(0, 100)
                LinearProgressIndicator(
                    progress = percent / 100f,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp)),
                    color = when (state.status) {
                        DownloadStatus.ERROR -> Danger
                        DownloadStatus.PAUSED -> Warning
                        else -> AccentLive
                    },
                    trackColor = Surface3
                )
                Text(
                    buildString {
                        append(percent).append("%")
                        if (state.totalBytes > 0L) {
                            append(" · ").append(formatModelSize(state.downloadedBytes))
                            append(" / ").append(formatModelSize(state.totalBytes))
                        } else if (state.downloadedBytes > 0L) {
                            append(" · ").append(formatModelSize(state.downloadedBytes))
                        }
                        when (state.status) {
                            DownloadStatus.DOWNLOADING -> append(" · 다운로드 중")
                            DownloadStatus.PAUSED -> append(" · 일시정지됨")
                            DownloadStatus.IMPORTING -> append(" · 복사 중")
                            DownloadStatus.ERROR -> append(" · 오류: ").append(state.message.take(80))
                            else -> {}
                        }
                    },
                    color = when (state.status) {
                        DownloadStatus.ERROR -> Danger
                        DownloadStatus.PAUSED -> Warning
                        else -> TextSecondary
                    },
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
            }
            DownloadStatus.COMPLETED -> {
                Text(
                    "다운로드 완료 · ${formatModelSize(state.downloadedBytes)}",
                    color = Success,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            DownloadStatus.NOT_DOWNLOADED -> {
                if (entry.url.isBlank()) {
                    Text("파일이 없어요", color = TextTertiary, fontSize = 11.sp)
                }
            }
        }

        // 버튼 줄
        Row(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            when (state.status) {
                DownloadStatus.NOT_DOWNLOADED -> {
                    ActionButton(
                        label = if (entry.url.isBlank()) "목록에서 제거" else "다운로드",
                        container = TextPrimary,
                        content = Background,
                        modifier = Modifier.weight(1f),
                        onClick = if (entry.url.isBlank()) onAskDelete else onDownload
                    )
                }
                DownloadStatus.DOWNLOADING -> {
                    ActionButton(
                        label = "일시정지",
                        container = Surface3,
                        content = TextPrimary,
                        modifier = Modifier.weight(1f),
                        onClick = onPause
                    )
                }
                DownloadStatus.PAUSED -> {
                    ActionButton(
                        label = "이어받기",
                        container = AccentLive,
                        content = Color.White,
                        modifier = Modifier.weight(1f),
                        onClick = onDownload
                    )
                }
                DownloadStatus.ERROR -> {
                    ActionButton(
                        label = "다시 시도",
                        container = AccentLive,
                        content = Color.White,
                        modifier = Modifier.weight(1f),
                        onClick = onDownload
                    )
                }
                DownloadStatus.COMPLETED -> {
                    ActionButton(
                        label = if (selected) "사용 중" else "사용하기",
                        container = if (selected) Surface3 else AccentLive,
                        content = if (selected) TextSecondary else Color.White,
                        modifier = Modifier.weight(1f),
                        enabled = !selected,
                        onClick = onUse
                    )
                }
                DownloadStatus.IMPORTING -> {
                }
            }

            if (canDelete) {
                ActionButton(
                    label = "삭제",
                    container = Surface3,
                    content = Danger,
                    modifier = Modifier.weight(1f),
                    onClick = onAskDelete
                )
            }
        }
    }
}

@Composable
private fun TagChip(text: String, tint: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(tint.copy(alpha = 0.16f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text,
            color = tint,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun ActionButton(
    label: String,
    container: Color,
    content: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    PressScale(modifier = modifier, enabled = enabled) { interactionSource ->
        Button(
            onClick = onClick,
            enabled = enabled,
            interactionSource = interactionSource,
            shape = RoundedCornerShape(10.dp),
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = container,
                contentColor = content,
                disabledContainerColor = container,
                disabledContentColor = content
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
        ) {
            Text(label, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        }
    }
}
