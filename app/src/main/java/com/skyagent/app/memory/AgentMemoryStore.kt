package com.skyagent.app.memory

import android.content.Context
import android.util.Log
import com.skyagent.app.settings.SecureSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.1.4: 최근에 사용자가 시킨 작업 한 건.
 *  - request: 사용자 요청 요약
 *  - result : 실행 결과 요약 ("완료 · ..." / "실패 · ...")
 */
data class TaskMemory(
    val id: Long,
    val timestamp: Long,
    val request: String,
    val result: String,
    val success: Boolean = true
) {
    /** 목록·프롬프트에 쓰는 한 줄 표시: "[12/21 15:20] 유튜브에서 XXX 검색 -> 완료 · ..." */
    fun displayLine(): String {
        val stamp = SimpleDateFormat("MM/dd HH:mm", Locale.KOREA).format(Date(timestamp))
        val res = result.trim().ifBlank { if (success) "완료" else "실패" }
        return "[$stamp] $request -> $res"
    }
}

/**
 * v1.1.4: 사용자의 취향·자주 쓰는 앱·중요 정보 같은 장기 기억 한 건.
 */
data class FactMemory(
    val id: Long,
    val timestamp: Long,
    val content: String
)

data class MemorySnapshot(
    val tasks: List<TaskMemory> = emptyList(),
    val facts: List<FactMemory> = emptyList()
) {
    val totalCount: Int get() = tasks.size + facts.size
}

/**
 * v1.1.4: 에이전트 영구 메모리 저장소.
 *
 *  - filesDir/agent_memory.json 파일에 JSON으로 영구 저장한다(앱을 껐다 켜도 유지).
 *  - 최근 시킨 작업 이력(TaskMemory) 최대 30건, 장기 기억(FactMemory) 최대 40건을 최신순으로 유지한다.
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
    private val tasks = ArrayList<TaskMemory>()
    private val facts = ArrayList<FactMemory>()

    // ---------------------------------------------------------------- 영속화

    private fun ensureLoadedLocked() {
        if (loaded) return
        loaded = true
        try {
            if (!file.exists()) return
            val root = JSONObject(file.readText())
            nextId = root.optLong("nextId", 1L).coerceAtLeast(1L)
            val tArr = root.optJSONArray("tasks")
            if (tArr != null) {
                for (i in 0 until tArr.length()) {
                    val o = tArr.optJSONObject(i) ?: continue
                    val req = o.optString("request", "").trim()
                    if (req.isEmpty()) continue
                    val id = o.optLong("id", 0L)
                    if (id >= nextId) nextId = id + 1
                    tasks.add(
                        TaskMemory(
                            id = if (id > 0L) id else nextId++,
                            timestamp = o.optLong("ts", System.currentTimeMillis()),
                            request = req.take(MAX_TASK_REQUEST_LEN),
                            result = o.optString("result", "").trim().take(MAX_TASK_RESULT_LEN),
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
            trimLocked()
        } catch (t: Throwable) {
            Log.w(TAG, "memory load failed", t)
        }
    }

    private fun trimLocked() {
        while (tasks.size > MAX_TASKS) tasks.removeAt(tasks.lastIndex)
        while (facts.size > MAX_FACTS) facts.removeAt(facts.lastIndex)
    }

    private fun saveLocked() {
        try {
            val root = JSONObject()
            root.put("version", 1)
            root.put("nextId", nextId)
            val tArr = JSONArray()
            for (t in tasks) {
                tArr.put(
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
            root.put("tasks", tArr)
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

    private fun sameTaskRequest(a: String, b: String): Boolean {
        val na = normalize(a)
        val nb = normalize(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        if (na == nb) return true
        if (na.length >= 4 && nb.length >= 4 && (na.contains(nb) || nb.contains(na))) return true
        return false
    }

    // ---------------------------------------------------------------- 쓰기

    /**
     * 사용자가 시킨 작업 한 건을 최근 작업 이력에 기록한다.
     * 같은 요청이 이미 있으면 새로 쌓지 않고 결과·시각을 최신으로 갱신해 맨 앞으로 올린다.
     */
    fun recordTask(
        request: String,
        result: String,
        success: Boolean = true,
        timestamp: Long = System.currentTimeMillis()
    ): TaskMemory? {
        if (!enabled()) return null
        val req = cleanInline(request, MAX_TASK_REQUEST_LEN)
        if (req.isEmpty()) return null
        val res = cleanInline(result, MAX_TASK_RESULT_LEN).ifBlank { if (success) "완료" else "실패" }
        synchronized(lock) {
            ensureLoadedLocked()
            val idx = tasks.indexOfFirst { sameTaskRequest(it.request, req) }
            val entry = if (idx >= 0) {
                val old = tasks.removeAt(idx)
                TaskMemory(old.id, timestamp, req, res, success)
            } else {
                TaskMemory(nextId++, timestamp, req, res, success)
            }
            tasks.add(0, entry)
            trimLocked()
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

    /** query와 일치하는 장기 기억·최근 작업 이력을 지운다. 지운 건수를 돌려준다. */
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
            val tIt = tasks.iterator()
            while (tIt.hasNext()) {
                val t = tIt.next()
                val n = normalize(t.request + " " + t.result)
                if (n.contains(nq)) {
                    tIt.remove()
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

    fun deleteTask(id: Long): Boolean {
        synchronized(lock) {
            ensureLoadedLocked()
            val ok = tasks.removeAll { it.id == id }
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

    fun clearTasks() {
        synchronized(lock) {
            ensureLoadedLocked()
            if (tasks.isNotEmpty()) {
                tasks.clear()
                saveLocked()
            }
        }
    }

    /** 장기 기억과 최근 작업 이력을 모두 비운다. */
    fun clearAll() {
        synchronized(lock) {
            ensureLoadedLocked()
            val had = tasks.isNotEmpty() || facts.isNotEmpty()
            tasks.clear()
            facts.clear()
            if (had) saveLocked()
        }
    }

    // ---------------------------------------------------------------- 읽기

    fun snapshot(): MemorySnapshot = synchronized(lock) {
        ensureLoadedLocked()
        MemorySnapshot(tasks = tasks.toList(), facts = facts.toList())
    }

    fun totalCount(): Int = synchronized(lock) {
        ensureLoadedLocked()
        tasks.size + facts.size
    }

    /**
     * Gemini Live setup 의 systemInstruction 에 붙일 [기억하고 있는 내용] 섹션.
     * 최근 시킨 일 최대 10건 + 장기 기억 최대 15건. 꺼져 있거나 비어 있으면 빈 문자열.
     */
    fun buildPromptSection(maxTasks: Int = 10, maxFacts: Int = 15): String {
        if (!enabled()) return ""
        val snap = snapshot()
        if (snap.tasks.isEmpty() && snap.facts.isEmpty()) return ""
        val sb = StringBuilder()
        sb.append("[기억하고 있는 내용]\n")
        sb.append("아래는 이전에 사용자가 시킨 일과 알려 준 정보를 저장해 둔 것이다. 대화에 자연스럽게 참고하되 목록을 그대로 읽어 주지 마라.\n")
        if (snap.facts.isNotEmpty()) {
            sb.append("[장기 기억]\n")
            for (f in snap.facts.take(maxFacts)) {
                sb.append("- ").append(f.content.take(140)).append('\n')
            }
        }
        if (snap.tasks.isNotEmpty()) {
            sb.append("[최근 시킨 일]\n")
            for (t in snap.tasks.take(maxTasks)) {
                sb.append("- ").append(t.displayLine().take(180)).append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    /**
     * 로컬 LLM 프롬프트에 넣을 아주 짧은 기억 줄(최대 maxItems개).
     * 현재 요청과 단어가 겹치는 기억을 먼저, 나머지는 최신순으로 고른다.
     */
    fun buildLocalMemoryLines(userText: String, maxItems: Int): List<String> {
        if (maxItems <= 0) return emptyList()
        if (!enabled()) return emptyList()
        val snap = snapshot()
        if (snap.tasks.isEmpty() && snap.facts.isEmpty()) return emptyList()

        val tokens = userText.lowercase(Locale.KOREA)
            .split(Regex("[\\s,.!?~()\\[\\]{}:;\"']+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()

        fun score(text: String): Int {
            if (tokens.isEmpty()) return 0
            val norm = text.lowercase(Locale.KOREA)
            var s = 0
            for (tok in tokens) if (norm.contains(tok)) s++
            return s
        }

        data class Candidate(val text: String, val score: Int, val ts: Long)

        val candidates = ArrayList<Candidate>()
        for (f in snap.facts) {
            val text = "기억: ${f.content.take(70)}"
            candidates.add(Candidate(text, score(f.content) * 2, f.timestamp))
        }
        for (t in snap.tasks) {
            val text = "최근: ${t.request.take(40)} -> ${t.result.take(40)}"
            candidates.add(Candidate(text, score(t.request + " " + t.result), t.timestamp))
        }
        return candidates
            .sortedWith(compareByDescending<Candidate> { it.score }.thenByDescending { it.ts })
            .take(maxItems)
            .map { it.text }
            .distinct()
    }

    companion object {
        private const val TAG = "AgentMemoryStore"
        private const val FILE_NAME = "agent_memory.json"

        const val MAX_TASKS = 30
        const val MAX_FACTS = 40
        private const val MAX_TASK_REQUEST_LEN = 140
        private const val MAX_TASK_RESULT_LEN = 200
        private const val MAX_FACT_LEN = 200

        @Volatile
        private var instance: AgentMemoryStore? = null

        fun get(context: Context): AgentMemoryStore =
            instance ?: synchronized(this) {
                instance ?: AgentMemoryStore(context).also { instance = it }
            }
    }
}
