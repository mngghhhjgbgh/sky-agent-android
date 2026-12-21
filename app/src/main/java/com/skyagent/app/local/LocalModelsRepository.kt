package com.skyagent.app.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.settings.SecureSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** 로컬 모델 목록의 한 항목. */
data class LocalModelEntry(
    val id: String,
    val name: String,
    val desc: String,
    val url: String,
    val fileName: String,
    val sizeBytes: Long,
    val format: String,
    val recommended: Boolean = false,
    val builtIn: Boolean = true
)

enum class DownloadStatus { NOT_DOWNLOADED, DOWNLOADING, PAUSED, COMPLETED, ERROR, IMPORTING }

data class ModelDownloadState(
    val status: DownloadStatus = DownloadStatus.NOT_DOWNLOADED,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val percent: Int = 0,
    val message: String = ""
)

/**
 * v1.1.0: 온디바이스 LLM 모델 다운로드·가져오기·삭제·선택을 관리하는 저장소.
 *
 *  - 저장 위치: `filesDir/local_models/` (앱 전용 내부 저장소 — 저장소 권한 불필요)
 *  - 다운로드는 OkHttp + Range 이어받기(`.part` 파일)로 진행하며, 일시정지·앱 재시작 후에도
 *    남은 부분부터 이어받는다.
 *  - 내장 목록의 URL 은 모두 인증 없이 HTTP 200/206 으로 내려받을 수 있는 공개 URL 이다.
 *    (Hugging Face 의 gated 저장소 URL 은 넣지 않는다)
 */
class LocalModelsRepository private constructor(context: Context) {

    private val appContext = context.applicationContext
    private val dir: File = File(appContext.filesDir, "local_models").apply {
        try {
            if (!exists()) mkdirs()
        } catch (_: Throwable) {
        }
    }
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val settings = SecureSettings(appContext)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .retryOnConnectionFailure(true)
        .build()

    private val jobs = ConcurrentHashMap<String, Job>()

    /** v1.1.2: 삭제 중인 모델 id — 취소된 다운로드 잡이 뒤늦게 상태를 PAUSED 로 덮어쓰지 않게 한다. */
    private val deletedIds: MutableSet<String> = java.util.Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    private val _entries = MutableStateFlow<List<LocalModelEntry>>(emptyList())
    val entries: StateFlow<List<LocalModelEntry>> = _entries

    private val _states = MutableStateFlow<Map<String, ModelDownloadState>>(emptyMap())
    val states: StateFlow<Map<String, ModelDownloadState>> = _states

    private val _selectedPath = MutableStateFlow(settings.localModelPath)
    val selectedPath: StateFlow<String> = _selectedPath

    private val _importState = MutableStateFlow<ModelDownloadState?>(null)
    val importState: StateFlow<ModelDownloadState?> = _importState

    init {
        _entries.value = BUILTIN_MODELS + loadCustomEntries()
        refreshStates()
    }

    // ---------------------------------------------------------------- 상태 조회

    fun fileFor(entry: LocalModelEntry): File = File(dir, entry.fileName)

    fun isSelected(entry: LocalModelEntry): Boolean {
        val f = fileFor(entry)
        return f.exists() && _selectedPath.value == f.absolutePath
    }

    fun usedBytes(): Long {
        var sum = 0L
        try {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && !f.name.endsWith(".part")) sum += f.length()
            }
        } catch (_: Throwable) {
        }
        return sum
    }

    @Synchronized
    private fun statePut(id: String, state: ModelDownloadState) {
        val next = _states.value.toMutableMap()
        next[id] = state
        _states.value = next
    }

    private fun percentOf(done: Long, total: Long): Int {
        if (total <= 0L) return 0
        return ((done.coerceAtLeast(0L) * 100L) / total).toInt().coerceIn(0, 100)
    }

    private fun refreshStates() {
        val map = HashMap<String, ModelDownloadState>()
        for (entry in _entries.value) {
            val finalFile = File(dir, entry.fileName)
            val partFile = File(dir, entry.fileName + ".part")
            map[entry.id] = when {
                finalFile.exists() && finalFile.length() > 0L -> {
                    val len = finalFile.length()
                    ModelDownloadState(DownloadStatus.COMPLETED, len, len, 100, "다운로드 완료")
                }
                partFile.exists() && partFile.length() > 0L -> {
                    val done = partFile.length()
                    val total = maxOf(entry.sizeBytes, done)
                    ModelDownloadState(DownloadStatus.PAUSED, done, total, percentOf(done, total), "일시정지됨")
                }
                else -> ModelDownloadState(DownloadStatus.NOT_DOWNLOADED)
            }
        }
        _states.value = map
    }

    // ---------------------------------------------------------------- 다운로드

    fun startDownload(id: String) {
        val entry = _entries.value.firstOrNull { it.id == id } ?: return
        if (entry.url.isBlank()) return
        if (jobs[id]?.isActive == true) return
        deletedIds.remove(id)
        val finalFile = File(dir, entry.fileName)
        if (finalFile.exists() && finalFile.length() > 0L) {
            val len = finalFile.length()
            statePut(id, ModelDownloadState(DownloadStatus.COMPLETED, len, len, 100, "다운로드 완료"))
            return
        }
        val job = scope.launch { runDownload(entry, finalFile) }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id, job) }
    }

    fun pauseDownload(id: String) {
        jobs[id]?.cancel()
        val entry = _entries.value.firstOrNull { it.id == id }
        if (entry != null) {
            val part = File(dir, entry.fileName + ".part")
            val done = if (part.exists()) part.length() else 0L
            val total = maxOf(entry.sizeBytes, done)
            if (done > 0L) {
                statePut(id, ModelDownloadState(DownloadStatus.PAUSED, done, total, percentOf(done, total), "일시정지됨"))
            } else {
                statePut(id, ModelDownloadState(DownloadStatus.PAUSED, 0L, entry.sizeBytes, 0, "일시정지됨"))
            }
        }
    }

    private suspend fun runDownload(entry: LocalModelEntry, finalFile: File) {
        val part = File(dir, entry.fileName + ".part")
        var existing = if (part.exists()) part.length() else 0L
        val initialTotal = maxOf(entry.sizeBytes, existing)
        if (entry.id in deletedIds) return
        statePut(
            entry.id,
            ModelDownloadState(
                DownloadStatus.DOWNLOADING, existing, initialTotal,
                percentOf(existing, initialTotal), "다운로드 중…"
            )
        )
        try {
            val reqBuilder = Request.Builder().url(entry.url).header("User-Agent", "SkyAgent/1.1 (Android)")
            if (existing > 0L) reqBuilder.header("Range", "bytes=$existing-")
            val call = client.newCall(reqBuilder.build())
            val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                if (cause != null) {
                    try {
                        call.cancel()
                    } catch (_: Throwable) {
                    }
                }
            }
            try {
                call.execute().use { resp ->
                    if (resp.code == 416) {
                        // 이미 전부 받아 둔 상태
                        if (part.exists() && part.length() > 0L) {
                            if (finalFile.exists()) finalFile.delete()
                            part.renameTo(finalFile)
                        }
                    } else {
                        if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                        val body = resp.body ?: throw IllegalStateException("응답 본문이 비어 있어요")
                        val append = resp.code == 206 && existing > 0L
                        if (!append) {
                            existing = 0L
                            try {
                                part.delete()
                            } catch (_: Throwable) {
                            }
                        }
                        val contentLength = body.contentLength()
                        val total = when {
                            append && contentLength > 0L -> existing + contentLength
                            contentLength > 0L -> contentLength
                            entry.sizeBytes > 0L -> entry.sizeBytes
                            else -> 0L
                        }
                        var downloaded = existing
                        statePut(
                            entry.id,
                            ModelDownloadState(
                                DownloadStatus.DOWNLOADING, downloaded, total,
                                percentOf(downloaded, total), "다운로드 중…"
                            )
                        )
                        RandomAccessFile(part, "rw").use { raf ->
                            raf.seek(existing)
                            body.byteStream().use { input ->
                                val buf = ByteArray(64 * 1024)
                                var lastUpdate = 0L
                                while (true) {
                                    coroutineContext.ensureActive()
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    if (n > 0) {
                                        raf.write(buf, 0, n)
                                        downloaded += n
                                        val now = System.currentTimeMillis()
                                        if (now - lastUpdate >= 150L) {
                                            lastUpdate = now
                                            statePut(
                                                entry.id,
                                                ModelDownloadState(
                                                    DownloadStatus.DOWNLOADING, downloaded, total,
                                                    percentOf(downloaded, total), "다운로드 중…"
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        statePut(
                            entry.id,
                            ModelDownloadState(
                                DownloadStatus.DOWNLOADING, downloaded, total,
                                percentOf(downloaded, total), "마무리 중…"
                            )
                        )
                    }
                }
            } finally {
                cancelHandle?.dispose()
            }

            coroutineContext.ensureActive()
            if (entry.id in deletedIds) return
            if (!finalFile.exists() || finalFile.length() <= 0L) {
                if (part.exists() && part.length() > 0L) {
                    if (finalFile.exists()) finalFile.delete()
                    val renamed = part.renameTo(finalFile)
                    if (!renamed) {
                        part.copyTo(finalFile, overwrite = true)
                        part.delete()
                    }
                }
            }
            if (finalFile.exists() && finalFile.length() > 0L) {
                if (!looksLikeModelFile(finalFile)) {
                    // v1.1.1: 헤더가 모델 파일(PK/.litertlm/TFL3)이 아니면 손상·미완성 다운로드로 보고 알린다.
                    try {
                        finalFile.delete()
                    } catch (_: Throwable) {
                    }
                    throw IllegalStateException("다운로드된 파일이 모델 형식이 아니에요(손상되었거나 연결이 중간에 끊겼어요). 다시 다운로드해 주세요.")
                }
                val len = finalFile.length()
                if (entry.id in deletedIds) return
                statePut(entry.id, ModelDownloadState(DownloadStatus.COMPLETED, len, len, 100, "다운로드 완료"))
            } else {
                throw IllegalStateException("다운로드된 파일이 비어 있어요")
            }
        } catch (ce: CancellationException) {
            if (entry.id !in deletedIds) {
                val done = if (part.exists()) part.length() else 0L
                val total = maxOf(entry.sizeBytes, done)
                statePut(entry.id, ModelDownloadState(DownloadStatus.PAUSED, done, total, percentOf(done, total), "일시정지됨"))
            }
            throw ce
        } catch (t: Throwable) {
            if (entry.id in deletedIds) return
            val done = if (part.exists()) part.length() else 0L
            val total = maxOf(entry.sizeBytes, done)
            if (!coroutineContext.isActive) {
                // 일시정지(작업 취소)로 인해 연결이 끊긴 경우 — 오류가 아니라 이어받기 상태로 둔다.
                statePut(entry.id, ModelDownloadState(DownloadStatus.PAUSED, done, total, percentOf(done, total), "일시정지됨"))
                return
            }
            Log.w(TAG, "download failed ${entry.id}", t)
            statePut(
                entry.id,
                ModelDownloadState(
                    DownloadStatus.ERROR, done, total, percentOf(done, total),
                    t.message ?: t.javaClass.simpleName
                )
            )
        }
    }

    // ---------------------------------------------------------------- 삭제 · 선택

    /**
     * v1.1.2: 모델 삭제. 진행 중 다운로드 취소 → 사용 중인 로컬 세션 중지 → 선택 해제 →
     * 파일(최종·.part·잔여 조각) 삭제 → 메타데이터 제거 → 상태 즉시 갱신까지 한 번에 처리한다.
     * @return 사용자에게 보여 줄 결과 문구
     */
    fun deleteModel(id: String): String {
        val entry = _entries.value.firstOrNull { it.id == id } ?: return "삭제할 모델을 찾을 수 없어요."
        val finalFile = File(dir, entry.fileName)
        val partFile = File(dir, entry.fileName + ".part")
        val wasSelected = settings.localModelPath == finalFile.absolutePath

        // 1) 진행 중인 다운로드 취소 + 뒤늦은 상태 덮어쓰기 차단
        deletedIds.add(id)
        val job = jobs.remove(id)
        try {
            job?.cancel()
        } catch (_: Throwable) {
        }

        // 2) 실행 중인 로컬 세션이 이 모델을 쓰고 있으면 먼저 중지해 네이티브 핸들을 놓는다.
        //    (선택된 모델과 다르더라도 그 모델로 세션이 돌고 있으면 서비스가 activeLocalModelPath 로 판별한다)
        try {
            SkyForegroundService.instance?.onLocalModelDeleted(finalFile.absolutePath)
        } catch (_: Throwable) {
        }

        // 3) 선택 해제 (UI 가 삭제된 파일을 가리키지 않게 먼저 비운다)
        if (wasSelected) {
            settings.localModelPath = ""
            settings.localModelName = ""
            _selectedPath.value = ""
        }
        statePut(id, ModelDownloadState(DownloadStatus.NOT_DOWNLOADED))

        // 4) 관련 파일 전부 삭제 (최종 파일 · .part · 같은 이름의 잔여 조각)
        val failed = ArrayList<File>()
        try {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && (f.name == entry.fileName || f.name == entry.fileName + ".part" ||
                        f.name.startsWith(entry.fileName + "."))
                ) {
                    if (!deleteWithRetry(f)) failed.add(f)
                }
            }
        } catch (_: Throwable) {
        }
        if (finalFile.exists() && !deleteWithRetry(finalFile)) failed.add(finalFile)
        if (partFile.exists() && !deleteWithRetry(partFile)) failed.add(partFile)

        // 5) 사용자 추가/가져오기 항목은 목록과 메타데이터에서도 제거
        if (!entry.builtIn || entry.url.isBlank()) {
            val remaining = loadCustomEntries().filterNot { it.id == id }
            saveCustomEntries(remaining)
            _entries.value = BUILTIN_MODELS + remaining
        }
        // 6) 상태를 다시 한번 확실히 NOT_DOWNLOADED 로 고정
        statePut(id, ModelDownloadState(DownloadStatus.NOT_DOWNLOADED))
        Log.i(TAG, "deleteModel $id (${entry.fileName}) selected=$wasSelected failed=${failed.size}")
        return when {
            failed.isNotEmpty() ->
                "'${entry.name}' 일부 파일을 삭제하지 못했어요: ${failed.joinToString(", ") { it.name }}"
            wasSelected -> "'${entry.name}' 모델 파일을 삭제했어요. 선택도 해제됐어요."
            else -> "'${entry.name}' 모델 파일을 삭제했어요."
        }
    }

    private fun deleteWithRetry(file: File): Boolean {
        try {
            if (file.delete()) return true
        } catch (_: Throwable) {
        }
        try {
            file.setWritable(true)
            if (file.delete()) return true
        } catch (_: Throwable) {
        }
        return !file.exists()
    }

    fun selectModel(entry: LocalModelEntry): Boolean {
        val f = fileFor(entry)
        if (!f.exists() || f.length() <= 0L) return false
        settings.localModelPath = f.absolutePath
        settings.localModelName = entry.name
        if (settings.runMode == SecureSettings.RUN_MODE_GEMINI) {
            settings.runMode = SecureSettings.RUN_MODE_LOCAL_LLM
        }
        _selectedPath.value = f.absolutePath
        return true
    }

    // ---------------------------------------------------------------- 사용자 URL · 로컬 파일 가져오기

    fun addCustomUrl(name: String, url: String): String {
        val u = url.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) {
            return "http:// 또는 https:// 로 시작하는 URL 을 입력해 주세요."
        }
        val rawName = u.substringBefore('?').substringAfterLast('/').ifBlank { "custom_model.task" }
        var fn = sanitizeFileName(rawName)
        if (!hasKnownExtension(fn)) fn += ".task"
        val displayName = name.trim().ifBlank { fn.substringBeforeLast('.').take(40) }
        val id = "custom_" + System.currentTimeMillis().toString(36)
        val entry = LocalModelEntry(
            id = id,
            name = displayName.take(48),
            desc = "사용자 추가 URL",
            url = u,
            fileName = fn,
            sizeBytes = 0L,
            format = formatOf(fn),
            builtIn = false
        )
        val list = loadCustomEntries() + entry
        saveCustomEntries(list)
        _entries.value = BUILTIN_MODELS + list
        statePut(id, ModelDownloadState(DownloadStatus.NOT_DOWNLOADED))
        scope.launch { probeSize(entry) }
        return "모델을 목록에 추가했어요. '다운로드'를 눌러 받으세요."
    }

    private fun probeSize(entry: LocalModelEntry) {
        var size = 0L
        try {
            val head = Request.Builder().url(entry.url).head().header("User-Agent", "SkyAgent/1.1 (Android)").build()
            client.newCall(head).execute().use { resp ->
                val len = resp.header("Content-Length")?.toLongOrNull() ?: 0L
                if (resp.isSuccessful && len > 0L) size = len
            }
        } catch (_: Throwable) {
        }
        if (size <= 0L) {
            try {
                val get = Request.Builder().url(entry.url).header("Range", "bytes=0-0")
                    .header("User-Agent", "SkyAgent/1.1 (Android)").build()
                client.newCall(get).execute().use { resp ->
                    val cr = resp.header("Content-Range").orEmpty()
                    val total = cr.substringAfter('/', "").toLongOrNull() ?: 0L
                    if (total > 0L) size = total
                }
            } catch (_: Throwable) {
            }
        }
        if (size > 0L) {
            val updated = _entries.value.map { if (it.id == entry.id) it.copy(sizeBytes = size) else it }
            _entries.value = updated
            val custom = loadCustomEntries().map { if (it.id == entry.id) it.copy(sizeBytes = size) else it }
            saveCustomEntries(custom)
            val st = _states.value[entry.id]
            if (st != null && st.status == DownloadStatus.NOT_DOWNLOADED) {
                statePut(entry.id, st.copy(totalBytes = size))
            }
        }
    }

    /** SAF 로 고른 .task / .litertlm / .bin 파일을 앱 저장소(local_models)로 복사해 목록에 추가한다. */
    suspend fun importFromUri(uri: Uri): String = withContext(Dispatchers.IO) {
        try {
            var displayName = "imported_model"
            var size = 0L
            try {
                appContext.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0) displayName = c.getString(nameIdx) ?: displayName
                        val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !c.isNull(sizeIdx)) size = c.getLong(sizeIdx)
                    }
                }
            } catch (_: Throwable) {
            }
            var fn = sanitizeFileName(displayName).ifBlank { "imported_model.task" }
            if (!hasKnownExtension(fn)) fn += ".task"
            val part = File(dir, fn + ".part")
            val finalFile = File(dir, fn)
            var copied = 0L
            _importState.value = ModelDownloadState(DownloadStatus.IMPORTING, 0L, size, 0, "파일 복사 중…")
            val input = appContext.contentResolver.openInputStream(uri)
            if (input == null) {
                _importState.value = null
                return@withContext "선택한 파일을 열 수 없어요."
            }
            input.use { ins ->
                part.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    var lastUpdate = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = ins.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            out.write(buf, 0, n)
                            copied += n
                            val now = System.currentTimeMillis()
                            if (now - lastUpdate >= 150L) {
                                lastUpdate = now
                                _importState.value = ModelDownloadState(
                                    DownloadStatus.IMPORTING, copied, size, percentOf(copied, size), "파일 복사 중…"
                                )
                            }
                        }
                    }
                }
            }
            if (finalFile.exists()) finalFile.delete()
            val renamed = part.renameTo(finalFile)
            if (!renamed) {
                part.copyTo(finalFile, overwrite = true)
                part.delete()
            }
            val len = finalFile.length()
            if (len <= 0L) {
                finalFile.delete()
                _importState.value = null
                return@withContext "파일이 비어 있어 등록하지 않았어요."
            }
            if (!looksLikeModelFile(finalFile)) {
                finalFile.delete()
                _importState.value = null
                return@withContext "선택한 파일이 모델 파일 형식(.task / .litertlm)이 아니거나 손상되었어요."
            }
            val id = "import_" + System.currentTimeMillis().toString(36)
            val entry = LocalModelEntry(
                id = id,
                name = fn.substringBeforeLast('.').take(48),
                desc = "직접 선택한 로컬 파일",
                url = "",
                fileName = fn,
                sizeBytes = len,
                format = formatOf(fn),
                builtIn = false
            )
            val list = loadCustomEntries() + entry
            saveCustomEntries(list)
            _entries.value = BUILTIN_MODELS + list
            statePut(id, ModelDownloadState(DownloadStatus.COMPLETED, len, len, 100, "가져오기 완료"))
            _importState.value = null
            "파일을 추가했어요: $fn"
        } catch (ce: CancellationException) {
            _importState.value = null
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "import failed", t)
            _importState.value = null
            "파일을 가져오지 못했어요: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    // ---------------------------------------------------------------- 내부 유틸

    /** v1.1.1: 파일 헤더가 MediaPipe .task(zip, PK) · LiteRT-LM(.litertlm, LITERTLM) · TFLite(TFL3) 인지 검사한다. */
    private fun looksLikeModelFile(file: File): Boolean {
        return try {
            val header = ByteArray(8)
            val n = RandomAccessFile(file, "r").use { it.read(header) }
            if (n < 2) return false
            val isZip = header[0] == 'P'.code.toByte() && header[1] == 'K'.code.toByte()
            val ascii = String(header, 0, n, Charsets.US_ASCII)
            val isLitertLm = ascii.startsWith("LITERTLM")
            val isTflite = n >= 8 && header[4] == 'T'.code.toByte() && header[5] == 'F'.code.toByte() &&
                header[6] == 'L'.code.toByte() && header[7] == '3'.code.toByte()
            isZip || isLitertLm || isTflite
        } catch (_: Throwable) {
            false
        }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('_')
        return if (cleaned.length > 80) cleaned.takeLast(80) else cleaned.ifBlank { "model.task" }
    }

    private fun hasKnownExtension(fn: String): Boolean {
        val lower = fn.lowercase()
        return lower.endsWith(".task") || lower.endsWith(".litertlm") || lower.endsWith(".bin")
    }

    private fun formatOf(fn: String): String = when {
        fn.lowercase().endsWith(".litertlm") -> "LITERTLM"
        fn.lowercase().endsWith(".bin") -> "BIN"
        else -> "TASK"
    }

    private fun loadCustomEntries(): List<LocalModelEntry> {
        val out = ArrayList<LocalModelEntry>()
        try {
            val raw = prefs.getString(KEY_CUSTOM, "") ?: ""
            if (raw.isNotBlank()) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "")
                    val fileName = o.optString("fileName", "")
                    if (id.isBlank() || fileName.isBlank()) continue
                    out.add(
                        LocalModelEntry(
                            id = id,
                            name = o.optString("name", fileName),
                            desc = o.optString("desc", "사용자 추가"),
                            url = o.optString("url", ""),
                            fileName = fileName,
                            sizeBytes = o.optLong("sizeBytes", 0L),
                            format = o.optString("format", formatOf(fileName)),
                            builtIn = false
                        )
                    )
                }
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun saveCustomEntries(list: List<LocalModelEntry>) {
        try {
            val arr = JSONArray()
            for (e in list) {
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("name", e.name)
                        .put("desc", e.desc)
                        .put("url", e.url)
                        .put("fileName", e.fileName)
                        .put("sizeBytes", e.sizeBytes)
                        .put("format", e.format)
                )
            }
            prefs.edit().putString(KEY_CUSTOM, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "LocalModelsRepo"
        private const val PREFS_NAME = "sky_agent_local_models"
        private const val KEY_CUSTOM = "custom_entries"

        @Volatile
        private var INSTANCE: LocalModelsRepository? = null

        fun get(context: Context): LocalModelsRepository {
            val existing = INSTANCE
            if (existing != null) return existing
            synchronized(this) {
                val again = INSTANCE
                if (again != null) return again
                val created = LocalModelsRepository(context)
                INSTANCE = created
                return created
            }
        }

        /**
         * 내장 온디바이스 모델 목록.
         * 모든 URL 은 2026-12-21 `curl -I` / Range 요청으로 인증 없이 HTTP 200·206 응답을 확인했다.
         * (Hugging Face litert-community 공개 저장소 · gated 저장소 제외)
         */
        val BUILTIN_MODELS: List<LocalModelEntry> = listOf(
            LocalModelEntry(
                id = "qwen25_05b_q8",
                name = "Qwen2.5 0.5B Instruct (Q8)",
                desc = "가장 가볍게 시작하는 한국어 대화 모델 · MediaPipe .task · 약 521MB",
                url = "https://huggingface.co/litert-community/Qwen2.5-0.5B-Instruct/resolve/main/Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                fileName = "Qwen2.5-0.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                sizeBytes = 546_660_344L,
                format = "TASK",
                recommended = true
            ),
            LocalModelEntry(
                id = "lfm25_350m",
                name = "LFM2.5 350M (INT4)",
                desc = "도구 호출·구조화 출력에 강한 초경량 모델 · LiteRT-LM .litertlm · 약 237MB",
                url = "https://huggingface.co/litert-community/LFM2.5-350M/resolve/main/LFM2.5-350M_int4.litertlm",
                fileName = "LFM2.5-350M_int4.litertlm",
                sizeBytes = 248_053_760L,
                format = "LITERTLM"
            ),
            LocalModelEntry(
                id = "qwen3_06b_int4",
                name = "Qwen3 0.6B (INT4, no-think)",
                desc = "빠른 응답의 Qwen3 0.6B · LiteRT-LM .litertlm · 약 331MB",
                url = "https://huggingface.co/litert-community/Qwen3-0.6B-int4/resolve/main/qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm",
                fileName = "qwen3_0.6b_nothink_q4_block32_ekv1280.litertlm",
                sizeBytes = 347_251_840L,
                format = "LITERTLM"
            ),
            LocalModelEntry(
                id = "smollm2_360m",
                name = "SmolLM2 360M Instruct",
                desc = "초경량 360M · LiteRT-LM .litertlm · 약 356MB",
                url = "https://huggingface.co/litert-community/SmolLM2-360M-Instruct/resolve/main/SmolLM2_360M_instruct.litertlm",
                fileName = "SmolLM2_360M_instruct.litertlm",
                sizeBytes = 373_719_040L,
                format = "LITERTLM"
            ),
            LocalModelEntry(
                id = "lfm25_12b",
                name = "LFM2.5 1.2B Instruct (INT4)",
                desc = "더 똑똑한 1.2B · LiteRT-LM .litertlm · 약 702MB",
                url = "https://huggingface.co/litert-community/LFM2.5-1.2B-Instruct/resolve/main/LFM2.5-1.2B-Instruct_int4.litertlm",
                fileName = "LFM2.5-1.2B-Instruct_int4.litertlm",
                sizeBytes = 736_015_744L,
                format = "LITERTLM"
            ),
            LocalModelEntry(
                id = "qwen25_15b_q8",
                name = "Qwen2.5 1.5B Instruct (Q8)",
                desc = "고품질 1.5B · MediaPipe .task · 약 1.49GB",
                url = "https://huggingface.co/litert-community/Qwen2.5-1.5B-Instruct/resolve/main/Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                fileName = "Qwen2.5-1.5B-Instruct_multi-prefill-seq_q8_ekv1280.task",
                sizeBytes = 1_597_913_616L,
                format = "TASK"
            )
        )
    }
}
