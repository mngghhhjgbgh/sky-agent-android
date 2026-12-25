package com.skyagent.app.memory

import android.content.Context
import android.util.Log
import com.skyagent.app.i18n.L
import com.skyagent.app.settings.SecureSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.2.9-test (code 69): 최근에 시도한 작업 한 건 — **앱 안에서 보여 주는 활동 로그**다.
 *  - request: 사용자 요청 요약
 *  - result : 실행 결과 요약 ("완료 · ..." / "실패 · ...")
 *
 *  v1.1.4 의 TaskMemory 를 activity log 전용으로 분리했다. 이 목록은 UI 표시·`forget_memory` 검색 전용이며
 *  **시스템 프롬프트(모델 메모리)에는 절대 넣지 않는다** — 요청 원문에 들어 있는 일회성 대상(받는 사람 이름 등)이
 *  다음 요청의 기본값으로 재사용되는 오염을 구조적으로 막기 위해서다(AgentMemoryStore.buildPromptSection 참고).
 */
data class ActivityLogEntry(
    val id: Long,
    val timestamp: Long,
    val request: String,
    val result: String,
    val success: Boolean = true
) {
    /** 목록에 쓰는 한 줄 표시: "[12/21 15:20] 유튜브에서 XXX 검색 -> 완료 · ..." */
    fun displayLine(): String {
        val stamp = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(timestamp))
        val res = result.trim().ifBlank {
            if (success) L.t("완료", "Done") else L.t("실패", "Failed")
        }
        return "[$stamp] $request -> $res"
    }
}

/**
 * v1.1.4: 사용자의 취향·자주 쓰는 앱·중요 정보 같은 장기 기억 한 건.
 * 사용자가 "이거 기억해"라고 명시했거나 직접 추가한 항목만 저장한다.
 */
data class FactMemory(
    val id: Long,
    val timestamp: Long,
    val content: String
)

data class MemorySnapshot(
    val activityLog: List<ActivityLogEntry> = emptyList(),
    val facts: List<FactMemory> = emptyList()
) {
    val totalCount: Int get() = activityLog.size + facts.size
}

/**
 * v1.1.4: 에이전트 영구 메모리 저장소.
 *
 *  - filesDir/agent_memory.json 파일에 JSON으로 영구 저장한다(앱을 껐다 켜도 유지).
 *  - **두 종류를 스키마 수준에서 분리한다 (v1.2.9-test code 69, schema version 2)**:
 *      1) `facts` — 사용자가 명시한 장기 기억(선호·설정·정보). 최대 40건. `buildPromptSection()` 으로
 *         Gemini Live setup 의 systemInstruction 에 붙는다.
 *      2) `activityLog` — 이전 v1 의 `tasks`(최근 시킨 일) 활동 로그. 최대 30건, 7일 보존.
 *         앱 내 "최근 시킨 일" 목록과 `forget_memory` 검색에만 쓰고, **프롬프트 빌더는 이 목록에 접근하지 않는다.**
 *         (v1 은 tasks 를 프롬프트에 함께 주입해 일회성 수신자·대상이 장기 기억처럼 오염됐다.)
 *  - 같은 요청·같은 키("자주 쓰는 지도 앱: ...")·유사 문장은 새로 쌓지 않고 최신 내용으로 덮어써 정리한다.
 *  - SecureSettings.memoryEnabled 가 꺼져 있으면 새로 저장하지 않고, 프롬프트 주입도 비운다.
 */
class AgentMemoryStore private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val file = File(appContext.filesDir, FILE_NAME)
    private val lock = Any()
    private val secureSettings: SecureSettings by lazy { SecureSettings(appContext) }

    private var loaded = false
    private var nextId = 1L
    private val activityLog = ArrayList<ActivityLogEntry>()
    private val facts = ArrayList<FactMemory>()

    // ---------------------------------------------------------------- 영속화

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        var needsSave = false
        try {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            val version = root.optInt("version", 1)
            nextId = root.optLong("nextId", 1L).coerceAtLeast(1L)
            // v2: activityLog / v1: tasks (이전 파일 호환 — 읽기만 하고 다시 저장할 때 activityLog 로 옮겨 쓴다)
            val aArr = root.optJSONArray(KEY_ACTIVITY_LOG) ?: root.optJSONArray(KEY_LEGACY_TASKS)
            if (aArr != null) {
                for (i in 0 until aArr.length()) {
                    val o = aArr.optJSONObject(i) ?: continue
                    val req = o.optString("request", "").trim()
                    if (req.isEmpty()) continue
                    val id = o.optLong("id", 0L)
                    if (id >= nextId) nextId = id + 1
                    activityLog.add(
                        ActivityLogEntry(
                            id = if (id > 0L) id else nextId++,
                            timestamp = o.optLong("ts", System.currentTimeMillis()),
                            request = req.take(MAX_ACTIVITY_REQUEST_LEN),
                            result = o.optString("result", "").trim().take(MAX_ACTIVITY_RESULT_LEN),
                            success = o.optBoolean("success", true)
                        )
                    )
                }
            }
            val fArr = root.optJSONArray("facts")
            if (fArr != null) {
                for (i in 0 until fArr.length()) {
                    val o = fArr.optJSONObject(i) ?: continue
                    val content = o.optString("content", "").trim()
                    if (content.isEmpty()) continue
                    val id = o.optLong("id", 0L)
                    if (id >= nextId) nextId = id + 1
                    facts.add(
                        FactMemory(
                            id = if (id > 0L) id else nextId++,
                            timestamp = o.optLong("ts", System.currentTimeMillis()),
                            content = content.take(MAX_FACT_LEN)
                        )
                    )
                }
            }
            val beforeA = activityLog.size
            val beforeF = facts.size
            trimLocked(System.currentTimeMillis())
            if (version < SCHEMA_VERSION || activityLog.size != beforeA || facts.size != beforeF) needsSave = true
        } catch (t: Throwable) {
            Log.w(TAG, "memory load failed", t)
        }
        if (needsSave) saveLocked()
    }

    private fun trimLocked(nowMs: Long = System.currentTimeMillis()) {
        // 오래된 활동 로그는 자동 정리(보존 기간 7일). facts(장기 기억)는 기간으로 지우지 않는다.
        val kept = pruneStaleActivity(activityLog, nowMs, ACTIVITY_RETENTION_MS)
        if (kept.size != activityLog.size) {
            activityLog.clear()
            activityLog.addAll(kept)
        }
        while (activityLog.size > MAX_ACTIVITY) activityLog.removeAt(activityLog.lastIndex)
        while (facts.size > MAX_FACTS) facts.removeAt(facts.lastIndex)
    }

    private fun saveLocked() {
        try {
            val root = JSONObject()
            root.put("version", SCHEMA_VERSION)
            root.put("nextId", nextId)
            val aArr = JSONArray()
            for (t in activityLog) {
                aArr.put(
                    JSONObject()
                        .put("id", t.id)
                        .put("ts", t.timestamp)
                        .put("request", t.request)
                        .put("result", t.result)
                        .put("success", t.success)
                )
            }
            val fArr = JSONArray()
            for (f in facts) {
                fArr.put(
                    JSONObject()
                        .put("id", f.id)
                        .put("ts", f.timestamp)
                        .put("content", f.content)
                )
            }
            root.put(KEY_ACTIVITY_LOG, aArr)
            root.put("facts", fArr)
            val payload = root.toString()
            val tmp = File(file.parentFile, "$FILE_NAME.tmp")
            tmp.writeText(payload)
            if (!tmp.renameTo(file)) {
                file.writeText(payload)
                try {
                    tmp.delete()
                } catch (_: Throwable) {
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "memory save failed", t)
        }
    }

    // ---------------------------------------------------------------- 정규화 · 유사도

    private fun enabled(): Boolean = try {
        secureSettings.memoryEnabled
    } catch (_: Throwable) {
        true
    }

    private fun cleanInline(raw: String, limit: Int): String =
        raw.replace(Regex("\\s+"), " ").trim().take(limit)

    private fun normalize(s: String): String =
        s.lowercase(Locale.KOREA)
            .replace(Regex("\\s+"), "")
            .trim('.', ',', '!', '?', '~', '…', '"', '\'', '`')

    /** "자주 쓰는 지도 앱: 네이버지도"의 콜론 앞 키(정규화). 키가 없으면 빈 문자열. */
    private fun factKey(s: String): String {
        val idx = s.indexOfFirst { it == ':' || it == '：' || it == '=' }
        if (idx <= 0 || idx > 28) return ""
        return normalize(s.substring(0, idx))
    }

    private fun isSimilarFact(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        // 같은 키("자주 쓰는 지도 앱: ...")면 값을 최신으로 갱신한다.
        val ka = factKey(a)
        val kb = factKey(b)
        if (ka.isNotEmpty() && ka == kb) return true
        // 한쪽이 다른 쪽을 거의 그대로 담고 있으면 같은 기억으로 본다.
        if (na.length >= 4 && nb.length >= 4 && (na.contains(nb) || nb.contains(na))) return true
        return false
    }

    private fun sameActivityRequest(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length >= 4 && nb.length >= 4 && (na.contains(nb) || nb.contains(na))) return true
        return false
    }

    // ---------------------------------------------------------------- 쓰기

    /**
     * 사용자가 시킨 작업 한 건을 **활동 로그**에 기록한다(프롬프트에는 주입되지 않는다).
     * 같은 요청이 이미 있으면 새로 쌓지 않고 결과·시각을 최신으로 갱신해 맨 앞으로 올린다.
     */
    fun recordActivity(
        request: String,
        result: String,
        success: Boolean = true,
        timestamp: Long = System.currentTimeMillis()
    ): ActivityLogEntry? {
        if (!enabled()) return null
        val req = cleanInline(request, MAX_ACTIVITY_REQUEST_LEN)
        if (req.isEmpty()) return null
        val res = cleanInline(result, MAX_ACTIVITY_RESULT_LEN).ifBlank {
            if (success) L.t("완료", "Done") else L.t("실패", "Failed")
        }
        synchronized(lock) {
            ensureLoadedLocked()
            val idx = activityLog.indexOfFirst { sameActivityRequest(it.request, req) }
            val entry = if (idx >= 0) {
                val old = activityLog.removeAt(idx)
                ActivityLogEntry(old.id, timestamp, req, res, success)
            } else {
                ActivityLogEntry(nextId++, timestamp, req, res, success)
            }
            activityLog.add(0, entry)
            trimLocked(timestamp)
            saveLocked()
            return entry
        }
    }

    /**
     * 장기 기억을 저장한다. 같은/비슷한 기억이 있으면 내용을 최신으로 덮어쓰고 맨 앞으로 올린다.
     * 메모리가 꺼져 있으면 null.
     */
    fun rememberFact(content: String, timestamp: Long = System.currentTimeMillis()): FactMemory? {
        if (!enabled()) return null
        val clean = cleanInline(content, MAX_FACT_LEN)
        if (clean.isEmpty()) return null
        synchronized(lock) {
            ensureLoadedLocked()
            val idx = facts.indexOfFirst { isSimilarFact(it.content, clean) }
            val entry = if (idx >= 0) {
                val old = facts.removeAt(idx)
                FactMemory(old.id, timestamp, clean)
            } else {
                FactMemory(nextId++, timestamp, clean)
            }
            facts.add(0, entry)
            trimLocked()
            saveLocked()
            return entry
        }
    }

    /** query와 일치하는 장기 기억·활동 로그를 모두 지운다. 지운 건수를 돌려준다. */
    fun forget(query: String): Int {
        val nq = normalize(query)
        if (nq.isEmpty()) return 0
        synchronized(lock) {
            ensureLoadedLocked()
            var removed = 0
            val fIt = facts.iterator()
            while (fIt.hasNext()) {
                val f = fIt.next()
                val n = normalize(f.content)
                if (n.contains(nq) || nq.contains(n)) {
                    fIt.remove()
                    removed++
                }
            }
            val aIt = activityLog.iterator()
            while (aIt.hasNext()) {
                val t = aIt.next()
                val n = normalize(t.request + " " + t.result)
                if (n.contains(nq)) {
                    aIt.remove()
                    removed++
                }
            }
            if (removed > 0) saveLocked()
            return removed
        }
    }

    fun deleteFact(id: Long): Boolean {
        synchronized(lock) {
            ensureLoadedLocked()
            val ok = facts.removeAll { it.id == id }
            if (ok) saveLocked()
            return ok
        }
    }

    fun deleteActivity(id: Long): Boolean {
        synchronized(lock) {
            ensureLoadedLocked()
            val ok = activityLog.removeAll { it.id == id }
            if (ok) saveLocked()
            return ok
        }
    }

    fun clearFacts() {
        synchronized(lock) {
            ensureLoadedLocked()
            if (facts.isNotEmpty()) {
                facts.clear()
                saveLocked()
            }
        }
    }

    fun clearActivity() {
        synchronized(lock) {
            ensureLoadedLocked()
            if (activityLog.isNotEmpty()) {
                activityLog.clear()
                saveLocked()
            }
        }
    }

    /** 장기 기억과 활동 로그를 모두 비운다. */
    fun clearAll() {
        synchronized(lock) {
            ensureLoadedLocked()
            val had = activityLog.isNotEmpty() || facts.isNotEmpty()
            activityLog.clear()
            facts.clear()
            if (had) saveLocked()
        }
    }

    // ---------------------------------------------------------------- 읽기

    fun snapshot(): MemorySnapshot = synchronized(lock) {
        ensureLoadedLocked()
        MemorySnapshot(activityLog = activityLog.toList(), facts = facts.toList())
    }

    fun totalCount(): Int = synchronized(lock) {
        ensureLoadedLocked()
        activityLog.size + facts.size
    }

    /**
     * v1.2.9-test (code 69): Gemini Live setup 의 systemInstruction 에 붙일 **[장기 기억]** 섹션.
     *  - 사용자가 명시적으로 저장한 facts(최대 15건)만 출력한다.
     *  - activityLog(활동 로그)는 이 함수의 입력에 아예 들어오지 않는다 — 함수 시그니처가 `List<FactMemory>` 뿐이라
     *    이후 코드 수정에서도 활동 로그가 프롬프트로 새어 나갈 수 없다.
     *  - 꺼져 있거나 저장된 facts 가 없으면 빈 문자열.
     */
    fun buildPromptSection(maxFacts: Int = 15): String {
        if (!enabled()) return ""
        val snap = snapshot()
        if (snap.facts.isEmpty()) return ""
        return formatPromptSection(snap.facts, L.isKo, maxFacts)
    }

    companion object {
        private const val TAG = "AgentMemoryStore"
        private const val FILE_NAME = "agent_memory.json"

        /** v2: facts(프롬프트 메모리) / activityLog(UI 전용) 스키마 분리. */
        const val SCHEMA_VERSION = 2
        private const val KEY_ACTIVITY_LOG = "activityLog"
        private const val KEY_LEGACY_TASKS = "tasks"

        const val MAX_ACTIVITY = 30
        const val MAX_FACTS = 40
        private const val MAX_ACTIVITY_REQUEST_LEN = 140
        private const val MAX_ACTIVITY_RESULT_LEN = 200
        private const val MAX_FACT_LEN = 200

        /** 활동 로그 보존 기간 — 7일이 지난 항목은 로드·기록 시 정리한다. (facts 는 기간으로 지우지 않음) */
        const val ACTIVITY_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L

        @Volatile
        private var instance: AgentMemoryStore? = null

        fun get(context: Context): AgentMemoryStore =
            instance ?: synchronized(this) {
                instance ?: AgentMemoryStore(context).also { instance = it }
            }

        /**
         * 순수 함수 — 장기 기억(facts)만 시스템 프롬프트 섹션으로 만든다.
         * 활동 로그(요청 원문·이전 작업 대상)는 인자로도 받지 않는다.
         */
        internal fun formatPromptSection(facts: List<FactMemory>, korean: Boolean, maxFacts: Int = 15): String {
            val list = facts.asSequence()
                .filter { it.content.isNotBlank() }
                .take(maxFacts.coerceAtLeast(0))
                .toList()
            if (list.isEmpty()) return ""
            val sb = StringBuilder()
            if (korean) {
                sb.append("[장기 기억]\n")
                sb.append("사용자가 직접 기억해 달라고 저장한 선호·정보다. 호칭·선호를 해석할 때만 참고하고 목록을 그대로 읽지 마라. 새 요청에 받는 사람·대상이 없을 때 여기 있는 이름을 기본값으로 삼지 마라.\n")
                for (f in list) {
                    sb.append("- ").append(f.content.take(140)).append('\n')
                }
            } else {
                sb.append("[Saved facts]\n")
                sb.append("Preferences or info the user explicitly asked to remember. Use them only to interpret references or preferences — never as the default recipient or target of a new request — and never read them aloud.\n")
                for (f in list) {
                    sb.append("- ").append(f.content.take(140)).append('\n')
                }
            }
            return sb.toString().trimEnd()
        }

        /** 순수 함수 — 보존 기간이 지난 활동 로그를 걸러 낸다(오래된 작업 대상이 목록에 무기한 남지 않게). */
        internal fun pruneStaleActivity(
            entries: List<ActivityLogEntry>,
            nowMs: Long,
            retentionMs: Long = ACTIVITY_RETENTION_MS
        ): List<ActivityLogEntry> =
            entries.filter { it.timestamp <= 0L || nowMs - it.timestamp <= retentionMs }
    }
}
