package com.skyagent.app.tools

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * v1.1.1: 말이 끝나기 전 부분 음성 인식에서 뽑아낸 "실행 가능한 절" 하나.
 */
data class SpeculativeAction(
    /** 부분 인식 텍스트에서 잘라낸 원래 절(예: "카메라 틀어서"). */
    val clause: String,
    /** 자막·배지에 짧게 보여 줄 이름(예: "카메라 열기"). */
    val label: String,
    /** 실행할 도구 이름 (open_app, press_back, press_home, swipe, tap_text, 또는 셔터 특수 도구). */
    val tool: String,
    /** 도구 인자. */
    val args: Map<String, Any>,
    /** 한 발화 턴 안 중복 실행 방지용 키. */
    val key: String
)

/** 파서가 찾은 절의 위치(텍스트 인덱스 범위 [start, end))와 실행 내용. */
data class SpeculativeMatch(
    val start: Int,
    val end: Int,
    val action: SpeculativeAction
)

/**
 * 선제 실행(Speculative Early Execution) 중복 방지 키.
 * 부분 인식에서 실행한 동작과, 뒤이어 본 AI가 서버/모델에서 호출한 같은 동작을 같은 키로 묶는다.
 */
object SpeculativeActionKeys {

    fun canonicalTool(tool: String): String = when (tool.trim().lowercase()) {
        "open_app", "openapp", "launch_app" -> "open_app"
        "tap_text", "click_text", "taptext" -> "tap_text"
        "input_text", "type_text", "input", "type" -> "input_text"
        "back", "press_back" -> "press_back"
        "home", "press_home" -> "press_home"
        "swipe", "scroll", "drag" -> "swipe"
        "tap", "click" -> "tap"
        "wait", "sleep" -> "wait"
        else -> tool.trim().lowercase()
    }

    fun forMap(tool: String, args: Map<String, Any>): String {
        val t = canonicalTool(tool)
        return when (t) {
            "open_app" -> "open_app:" + normText(args["app_name"] ?: args["package_name"])
            "tap_text" -> "tap_text:" + normText(args["text"])
            "input_text" -> "input_text:" + normText(args["text"])
            "tap" -> "tap:" + bucket(num(args["x"])) + ":" + bucket(num(args["y"]))
            "swipe" -> swipeKey(args["x1"], args["y1"], args["x2"], args["y2"])
            "press_back", "press_home" -> t
            else -> t + ":" + args.entries.joinToString(",") { "${it.key}=${it.value}" }
        }
    }

    fun forJson(tool: String, args: JSONObject): String {
        val t = canonicalTool(tool)
        return when (t) {
            "open_app" -> "open_app:" + normText(
                args.optString("app_name", "").ifBlank { args.optString("package_name", "") }
            )
            "tap_text" -> "tap_text:" + normText(
                args.optString("text", "").ifBlank { args.optString("query", args.optString("label", "")) }
            )
            "input_text" -> "input_text:" + normText(
                args.optString("text", "").ifBlank { args.optString("query", "") }
            )
            "tap" -> "tap:" + bucket(num(args.opt("x"))) + ":" + bucket(num(args.opt("y")))
            "swipe" -> swipeKey(
                firstNum(args, "x1", "start_x", "sx"),
                firstNum(args, "y1", "start_y", "sy"),
                firstNum(args, "x2", "end_x", "ex"),
                firstNum(args, "y2", "end_y", "ey")
            )
            "press_back", "press_home" -> t
            else -> t
        }
    }

    private fun swipeKey(x1: Any?, y1: Any?, x2: Any?, y2: Any?): String {
        val sy1 = num(y1)
        val sy2 = num(y2)
        return if (sy2 < sy1 - 120) "swipe:up"
        else if (sy2 > sy1 + 120) "swipe:down"
        else "swipe:${bucket(num(x1))}:${bucket(sy1)}:${bucket(num(x2))}:${bucket(sy2)}"
    }

    private fun firstNum(o: JSONObject, vararg keys: String): Any? {
        for (k in keys) {
            if (o.has(k)) return o.opt(k)
        }
        return null
    }

    private fun normText(v: Any?): String =
        v?.toString().orEmpty().lowercase().replace(" ", "").removeSuffix("앱").removeSuffix("어플")

    private fun num(v: Any?): Double = when (v) {
        is Number -> v.toDouble()
        else -> v?.toString()?.toDoubleOrNull() ?: 0.0
    }

    private fun bucket(v: Double): Int = (v / 100.0).roundToInt()
}

/**
 * v1.1.1: 실시간 부분 음성 인식(Partial Transcription)의 누적 텍스트에서
 * "카메라 틀어서", "인스타 열어", "뒤로 가", "위로 올려", "검색창 눌러", "사진 찍어" 같은
 * 실행 가능한 절을 찾아내는 규칙 기반 파서.
 * Android/JSON 의존성이 없어 순수 Kotlin 으로 동작한다.
 */
object SpeculativeClauseParser {

    private const val OPEN_VERBS =
        "(?:틀어서|틀어줘|틀어라|틀어|켜줘|켜서|켜라|켜|열어서|열어줘|열어라|열어|열고|들어가서|들어가줘|들어가고|들어가|실행해줘|실행해|실행|시작해줘|시작해|시작|오픈해|오픈)"

    private const val TAP_VERBS =
        "(?:눌러서|눌러줘|눌러라|눌러|누르고|누르면|누르|클릭해줘|클릭하고|클릭해|클릭|터치해줘|터치하고|터치해|터치|탭해줘|탭하고|탭해|탭)"

    private val BACK_REGEX = Regex(
        """(?:뒤로\s?(?:돌아가서|돌아가줘|돌아가|가서|가줘|가기|가)|뒤로\s?버튼|백\s?버튼|백\s?키)"""
    )

    private val HOME_REGEX = Regex(
        """(?:(?:홈|바탕\s?화면)\s?(?:화면)?\s?(?:으로|로)\s?(?:돌아가줘|돌아가|이동해줘|이동|가줘|가기|가|보내줘|보내)?|(?:홈|바탕\s?화면)\s?(?:화면)?\s?(?:가줘|가기|가|버튼\s?눌러|버튼|눌러|키))"""
    )

    private const val SWIPE_ADVERBS = "(?:조금|좀|살짝|많이|더|계속|쭉|확|빨리|바로)?"

    private val SWIPE_UP_REGEX = Regex(
        """(?:(?:위로|위쪽으로|위\s?쪽으로)\s?$SWIPE_ADVERBS\s?(?:올려서|올려줘|올려라|올려|올리|올리고|밀어줘|밀어|밀고|스크롤해줘|스크롤해|스크롤|쓸어줘|쓸어|넘겨줘|넘겨|당겨)|(?:스크롤|화면|페이지)\s?(?:을|를)?\s?$SWIPE_ADVERBS\s?(?:위로|올려|올리)|위로\s?스크롤)"""
    )

    private val SWIPE_DOWN_REGEX = Regex(
        """(?:(?:아래로|아래쪽으로|아래\s?쪽으로)\s?$SWIPE_ADVERBS\s?(?:내려서|내려줘|내려라|내려|내리|내리고|밀어줘|밀어|밀고|스크롤해줘|스크롤해|스크롤|쓸어줘|쓸어|당겨)|(?:스크롤|화면|페이지)\s?(?:을|를)?\s?$SWIPE_ADVERBS\s?(?:아래로|내려|내리)|아래로\s?스크롤)"""
    )

    private val SHUTTER_REGEX = Regex(
        """(?:사진|셀카|사진\s?한\s?장|사진\s?하나|한\s?장의?\s?사진)\s?(?:좀|한\s?장|하나|1장|빨리|바로|하나만|한\s?장만)?\s?(?:찍어줘|찍어서|찍어라|찍어|찍고|찍자|찍을래|촬영해줘|촬영해|촬영)"""
    )

    private val TAP_TEXT_REGEX = Regex(
        """([가-힣A-Za-z0-9]{1,10})\s?(?:창|버튼|아이콘|탭)?\s?(?:을|를|이|가|은|는)?\s?(?:$TAP_VERBS)"""
    )

    private val GENERIC_OPEN_REGEX = Regex(
        """([가-힣A-Za-z0-9]{2,12}(?:\s[가-힣A-Za-z0-9]{2,12})?)\s?(?:앱|어플|애플)?\s?(?:을|를)?\s?(?:$OPEN_VERBS)"""
    )

    /** 앱 이름 별칭 → 실제 앱 이름(런처 라벨 검색용). 긴 이름부터 매칭한다. */
    private val APP_ALIASES: List<Pair<String, String>> = listOf(
        "네이버 지도" to "네이버 지도", "네이버지도" to "네이버 지도",
        "카카오 맵" to "카카오맵", "카카오맵" to "카카오맵",
        "인스타그램" to "인스타그램", "인스타" to "인스타그램",
        "유튜브 뮤직" to "유튜브 뮤직", "유튜브뮤직" to "유튜브 뮤직", "유튜브" to "유튜브", "유튭" to "유튜브",
        "카카오톡" to "카카오톡", "카톡" to "카카오톡",
        "카메라" to "카메라",
        "설정" to "설정",
        "크롬" to "크롬",
        "갤러리" to "갤러리", "사진첩" to "갤러리",
        "메시지" to "메시지", "문자" to "메시지",
        "전화" to "전화",
        "계산기" to "계산기", "시계" to "시계", "알람" to "시계", "캘린더" to "캘린더", "일정" to "캘린더",
        "메모" to "메모", "지메일" to "지메일", "gmail" to "지메일",
        "구글 드라이브" to "드라이브", "드라이브" to "드라이브",
        "넷플릭스" to "넷플릭스", "유튜브 뮤직" to "유튜브 뮤직", "멜론" to "멜론",
        "스포티파이" to "스포티파이", "틱톡" to "틱톡", "페이스북" to "페이스북", "트위터" to "트위터",
        "당근마켓" to "당근마켓", "당근" to "당근마켓",
        "번개장터" to "번개장터", "중고나라" to "중고나라", "쿠팡" to "쿠팡", "쿠팡플레이" to "쿠팡플레이",
        "배달의민족" to "배달의민족", "배민" to "배달의민족",
        "토스" to "토스", "카카오뱅크" to "카카오뱅크", "국민은행" to "KB국민은행", "KB국민은행" to "KB국민은행",
        "하나은행" to "하나은행", "신한은행" to "신한은행", "우리은행" to "우리은행", "농협" to "NH농협은행",
        "네이버" to "네이버", "웨이브" to "웨이브", "티빙" to "티빙", "왓챠" to "왓챠",
        "디즈니플러스" to "디즈니+", "디즈니 플러스" to "디즈니+",
        "디스코드" to "디스코드", "줌" to "Zoom", "텔레그램" to "텔레그램", "슬랙" to "Slack",
        "스포티비" to "스포티비 NOW"
    )

    private val APP_ALIAS_MAP: Map<String, String> = APP_ALIASES.associate { it.first.lowercase() to it.second }

    private val APP_ALIAS_REGEX: Regex = run {
        val alts = APP_ALIASES.map { it.first }.sortedByDescending { it.length }
            .joinToString("|") { Regex.escape(it) }
        Regex(
            "($alts)\\s?(?:앱|어플|애플)?\\s?(?:을|를|이|가|은|는)?\\s?(?:$OPEN_VERBS)",
            RegexOption.IGNORE_CASE
        )
    }

    private val FILLER_WORDS = setOf(
        "일단", "먼저", "지금", "빨리", "좀", "그냥", "잠깐", "바로", "혹시", "제발", "그리고", "이제",
        "그러면", "그럼", "내가", "나", "그", "저기", "어", "음", "아", "자", "네", "응", "야",
        "이거", "그거", "저거", "뭐", "아무거나", "다음", "다음에", "그다음", "해서", "가서", "와서",
        "하고", "찍고", "보내고", "열고", "틀고", "누르고", "눌러서", "올려서", "내려서", "찍어서", "켜고"
    )

    private val APP_BLACKLIST = setOf(
        "그거", "이거", "저거", "그것", "이것", "저것", "뭐", "아무거나", "앱", "어플", "화면", "사진",
        "동영상", "영상", "음악", "소리", "와이파이", "블루투스", "배터리", "알림", "데이터", "모드",
        "마이크", "파일", "문서", "기기", "폰", "핸드폰", "그쪽", "이쪽", "저쪽", "여기", "거기"
    )

    private val PRONOUN_TARGETS = setOf(
        "그거", "이거", "저거", "그것", "이것", "저것", "그걸", "이걸", "저걸", "여기", "거기", "저기",
        "다음", "저", "그", "이", "뭐", "아무거나", "그쪽", "이쪽", "저쪽", "위", "아래", "왼쪽", "오른쪽",
        "가운데", "중간", "그냥", "좀", "이쪽", "저쪽", "요거", "고거"
    )

    private val TRAILING_FILLER = Regex("""\s?(?:앱|어플|애플|좀|빨리|일단|먼저|지금|잠깐|그냥|한번|한\s?번)$""")
    private val TRAILING_PARTICLE = Regex("""(?:을|를|이|가|은|는|에|에서|으로|로)$""")
    private val SPACE_REGEX = Regex("\\s+")

    /** from 이후 위치에서 가장 먼저 완성되는 실행 가능한 절을 찾는다. 없으면 null. */
    fun findNext(text: String, from: Int): SpeculativeMatch? {
        if (from >= text.length) return null
        val candidates = ArrayList<SpeculativeMatch>()
        // 일반(비사전) open_app 추측은 사전·다른 후보와 겹치면 버린다. (예: "있는 카메라 열어" → "카메라 열어")
        val fallbackCandidates = ArrayList<SpeculativeMatch>()

        scan(BACK_REGEX, text, from, candidates) {
            makeAction(it.value, "뒤로 가기", "press_back", emptyMap())
        }
        scan(HOME_REGEX, text, from, candidates) {
            makeAction(it.value, "홈으로", "press_home", emptyMap())
        }
        scan(SWIPE_UP_REGEX, text, from, candidates) {
            makeAction(
                it.value, "위로 스크롤", "swipe",
                mapOf("x1" to 500, "y1" to 760, "x2" to 500, "y2" to 240, "duration_ms" to 300)
            )
        }
        scan(SWIPE_DOWN_REGEX, text, from, candidates) {
            makeAction(
                it.value, "아래로 스크롤", "swipe",
                mapOf("x1" to 500, "y1" to 240, "x2" to 500, "y2" to 760, "duration_ms" to 300)
            )
        }
        scan(SHUTTER_REGEX, text, from, candidates) {
            makeAction(it.value, "사진 찍기", SpeculativeCommandRunner.TOOL_SHUTTER, emptyMap())
        }
        // tap_text: ASR이 띄어쓰기 없이 붙여 준 경우 앞쪽 명령 동사를 떼고 시작 위치도 그만큼 뒤로 옮긴다.
        try {
            for (m in TAP_TEXT_REGEX.findAll(text)) {
                if (m.range.first < from) continue
                val raw = m.groupValues.getOrNull(1).orEmpty()
                val norm = normalizeTapTargetWithOffset(raw) ?: continue
                val target = norm.first
                val start = m.range.first + norm.second
                if (start < from) continue
                val action = when (target) {
                    "홈" -> makeAction(m.value, "홈으로", "press_home", emptyMap())
                    "뒤로", "뒤로가기", "백" -> makeAction(m.value, "뒤로 가기", "press_back", emptyMap())
                    else -> makeAction(m.value, "'$target' 누르기", "tap_text", mapOf("text" to target))
                }
                candidates.add(SpeculativeMatch(start, m.range.last + 1, action))
            }
        } catch (t: Throwable) {
            Log.w("SpeculativeParser", "tap scan failed: ${t.message}")
        }
        scan(APP_ALIAS_REGEX, text, from, candidates) { m ->
            val alias = m.groupValues.getOrNull(1).orEmpty()
            val app = APP_ALIAS_MAP[alias.lowercase()] ?: cleanAppName(alias)
            if (app.isBlank()) null
            else makeAction(m.value, "$app 열기", "open_app", mapOf("app_name" to app))
        }
        scan(GENERIC_OPEN_REGEX, text, from, fallbackCandidates) { m ->
            val app = cleanAppName(m.groupValues.getOrNull(1).orEmpty())
            if (!isPlausibleAppName(app)) null
            else makeAction(m.value, "$app 열기", "open_app", mapOf("app_name" to app))
        }

        for (f in fallbackCandidates) {
            val overlaps = candidates.any { c -> f.start < c.end && c.start < f.end }
            if (!overlaps) candidates.add(f)
        }

        var best: SpeculativeMatch? = null
        for (c in candidates) {
            val b = best
            if (b == null || c.start < b.start || (c.start == b.start && c.end > b.end)) best = c
        }
        return best
    }

    private fun scan(
        regex: Regex,
        text: String,
        from: Int,
        out: MutableList<SpeculativeMatch>,
        build: (MatchResult) -> SpeculativeAction?
    ) {
        try {
            for (m in regex.findAll(text)) {
                if (m.range.first < from) continue
                val action = build(m) ?: continue
                out.add(SpeculativeMatch(m.range.first, m.range.last + 1, action))
            }
        } catch (t: Throwable) {
            Log.w("SpeculativeParser", "scan failed: ${t.message}")
        }
    }

    private fun makeAction(clause: String, label: String, tool: String, args: Map<String, Any>): SpeculativeAction {
        val cleanedClause = clause.trim()
        return SpeculativeAction(
            clause = cleanedClause,
            label = label,
            tool = tool,
            args = args,
            key = SpeculativeActionKeys.forMap(tool, args)
        )
    }

    /** tap_text 대상 문자열 정리. 쓸 수 없는 대명사면 null. */
    internal fun normalizeTapTarget(raw: String): String? = normalizeTapTargetWithOffset(raw)?.first

    /**
     * tap_text 대상 정리 + 앞쪽에서 떼어 낸 동사 접두 길이.
     * 예: "카메라틀어서검색창" → ("검색창", 6)
     */
    internal fun normalizeTapTargetWithOffset(raw: String): Pair<String, Int>? {
        var s = raw.trim().trim(',', '.', '!', '?', '"')
        var strippedPrefix = 0
        // ASR이 띄어쓰기 없이 붙여 준 경우 앞쪽 명령 동사를 떼어 낸다. (예: "카메라틀어서검색창" → "검색창")
        for (v in listOf(
            "틀어서", "틀어", "켜서", "켜", "열어서", "열어", "들어가서", "들어가",
            "찍고", "찍어서", "눌러서", "하고", "가서", "보내고", "올려서", "내려서"
        )) {
            val idx = s.lastIndexOf(v)
            if (idx >= 0 && idx + v.length < s.length) {
                strippedPrefix += idx + v.length
                s = s.substring(idx + v.length)
            }
        }
        s = s.replace(TRAILING_PARTICLE, "").trim()
        for (suf in listOf("아이콘", "버튼", "창", "탭")) {
            if (s.length > suf.length + 1 && s.endsWith(suf)) {
                s = s.removeSuffix(suf).trim()
                break
            }
        }
        s = s.replace(TRAILING_PARTICLE, "").trim()
        if (s.isBlank()) return null
        if (s in PRONOUN_TARGETS) return null
        if (s.length == 1 && s[0].code < 0xAC00) {
            // 한 글자 한글(예: "위", "그")은 잡음일 가능성이 높다. 영문/숫자 한 글자는 허용.
        }
        return s to strippedPrefix
    }

    /** open_app 에 넣을 앱 이름 정리(앞뒤 군더더기·조사·접속 어미 제거). */
    internal fun cleanAppName(raw: String): String {
        var s = raw.trim().trim(',', '.', '!', '?', '"')
        var prev: String
        do {
            prev = s
            s = s.replace(TRAILING_FILLER, "").trim()
        } while (s != prev)
        val tokens = s.split(SPACE_REGEX).filter { it.isNotBlank() }.toMutableList()
        while (tokens.size > 1) {
            val first = tokens.first()
            if (first in FILLER_WORDS || first.endsWith("고") || first.endsWith("서") ||
                first.endsWith("면") || first.endsWith("야") || first.endsWith("요")
            ) {
                tokens.removeAt(0)
            } else {
                break
            }
        }
        var out = tokens.joinToString(" ")
        out = out.replace(TRAILING_PARTICLE, "").trim()
        return out
    }

    private fun isPlausibleAppName(name: String): Boolean {
        if (name.isBlank()) return false
        if (name.length < 2 && name[0].code < 0xAC00) return false
        if (name.lowercase() in APP_BLACKLIST) return false
        if (name in FILLER_WORDS) return false
        return true
    }
}

/**
 * v1.1.1: 실시간 부분 음성 인식(Partial Transcription)을 감시하다가, 말이 끝나기 전에
 * 완성되는 명령 절을 즉시 실행하는 선제 실행 엔진.
 *
 *  - Gemini Live 모드: 서버 inputTranscription 델타를 onPartialDelta() 로 받는다.
 *  - 로컬 LLM 모드 : SpeechRecognizer.onPartialResults 누적 텍스트를 onPartialText() 로 받는다.
 *  - 안전장치(화이트리스트·확인창) 없이 해석되는 액션을 즉시 실행한다. (사용자 요청)
 *  - 한 발화 턴 안에서 같은 절/같은 동작은 한 번만 실행한다(executedClauses / executedActionKeys).
 *  - 실행은 단일 워커 채널로 순서대로 직렬화한다("카메라 틀어서" → "사진 찍고" 순서 보장).
 */
class SpeculativeCommandRunner(
    /** 실제 도구 실행. 결과 메시지 한 줄을 돌려준다. */
    private val execute: suspend (tool: String, args: JSONObject) -> String,
    /** 선제 실행 시작 알림(자막·배지·상태). */
    private val onStarted: (SpeculativeAction) -> Unit = {},
    /** 선제 실행 완료 알림(본 AI 컨텍스트 전달 등). */
    private val onFinished: (SpeculativeAction, String) -> Unit = { _, _ -> }
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<SpeculativeAction>(Channel.UNLIMITED)
    private val lock = Any()

    private var turnActive = false
    private var text = ""
    private var consumed = 0
    private var pendingCount = 0
    private val executedActionKeys = HashSet<String>()
    private val executedClauses = LinkedHashSet<String>()
    private val results = ArrayList<String>()

    @Volatile
    private var closed = false

    private val worker: Job = scope.launch {
        for (action in queue) {
            if (closed) break
            try {
                onStarted(action)
            } catch (_: Throwable) {
            }
            val message = try {
                execute(action.tool, argsToJson(action.args))
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "speculative execute failed: ${action.tool}", t)
                "선제 실행 오류: ${t.message ?: t.javaClass.simpleName}"
            }
            val line = buildString {
                append("[선제 실행 완료: ")
                append(action.tool).append('(').append(compactArgs(action.args)).append(") → ")
                append(message).append(']')
            }
            synchronized(lock) {
                results.add(line)
                if (results.size > 8) results.removeAt(0)
                pendingCount = (pendingCount - 1).coerceAtLeast(0)
            }
            try {
                onFinished(action, message)
            } catch (_: Throwable) {
            }
        }
    }

    /** Gemini Live: 서버 inputTranscription 델타 조각. */
    fun onPartialDelta(delta: String) {
        if (delta.isEmpty() || closed) return
        synchronized(lock) {
            if (!turnActive) startTurnLocked()
            text += delta
            drainLocked()
        }
    }

    /** 로컬 LLM: SpeechRecognizer.onPartialResults 의 누적 인식 텍스트. */
    fun onPartialText(partial: String) {
        val t = partial.trim()
        if (t.isEmpty() || closed) return
        synchronized(lock) {
            if (!turnActive) startTurnLocked()
            if (t.length < consumed) consumed = t.length
            text = t
            drainLocked()
        }
    }

    private fun startTurnLocked() {
        turnActive = true
        text = ""
        consumed = 0
        executedActionKeys.clear()
        executedClauses.clear()
        results.clear()
    }

    private fun drainLocked() {
        var guard = 0
        while (guard++ < 8) {
            val match = SpeculativeClauseParser.findNext(text, consumed) ?: break
            val nextConsumed = maxOf(consumed, match.end)
            if (nextConsumed <= consumed) break
            consumed = nextConsumed
            val action = match.action
            if (action.key in executedActionKeys) continue
            if (action.clause in executedClauses) continue
            executedActionKeys.add(action.key)
            executedClauses.add(action.clause)
            pendingCount++
            val sent = queue.trySend(action).isSuccess
            if (!sent) pendingCount = (pendingCount - 1).coerceAtLeast(0)
        }
    }

    /** 발화 턴 종료(turnComplete / interrupted / onResults). 다음 발화는 새 턴으로 센다. */
    fun onTurnEnd(clearResults: Boolean = false) {
        synchronized(lock) {
            turnActive = false
            if (clearResults) results.clear()
        }
    }

    /** 로컬 모델 프롬프트에 넣을 선제 실행 결과를 꺼내고 비운다. */
    fun takeResultsForPrompt(): List<String> = synchronized(lock) {
        val copy = results.toList()
        results.clear()
        copy
    }

    fun resultsSnapshot(): List<String> = synchronized(lock) { results.toList() }

    /** 대기 중인 선제 실행이 모두 끝날 때까지 기다린다. */
    suspend fun awaitIdle(timeoutMs: Long = 4000L) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val pending = synchronized(lock) { pendingCount }
            if (pending <= 0) return
            delay(40L)
        }
    }

    /** 세션 재연결 등에서 상태를 초기화한다. */
    fun resetAll() {
        synchronized(lock) {
            turnActive = false
            text = ""
            consumed = 0
            executedActionKeys.clear()
            executedClauses.clear()
            results.clear()
        }
    }

    fun shutdown() {
        closed = true
        synchronized(lock) { results.clear() }
        try {
            queue.close()
        } catch (_: Throwable) {
        }
        try {
            worker.cancel()
        } catch (_: Throwable) {
        }
        try {
            scope.cancel()
        } catch (_: Throwable) {
        }
    }

    private fun argsToJson(args: Map<String, Any>): JSONObject {
        val o = JSONObject()
        for ((k, v) in args) o.put(k, v)
        return o
    }

    private fun compactArgs(args: Map<String, Any>): String =
        args.entries.joinToString(",") { "${it.key}=${it.value}" }

    companion object {
        private const val TAG = "SpeculativeRunner"

        /** 사진 셔터(카메라 앱 안에서 촬영 버튼을 누르는) 특수 도구 이름. */
        const val TOOL_SHUTTER = "shutter"
    }
}
