package com.skyagent.app.accessibility

import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.os.Build
import android.os.Process

/**
 * v1.2.1: 설치된 앱을 이름으로 유연하게 찾는다.
 *  - 런처 인텐트(ACTION_MAIN + CATEGORY_LAUNCHER) · LauncherApps · getInstalledApplications 를 모두 합쳐
 *    설치된 앱 목록을 만든다.
 *  - 라벨·패키지명의 공백·대소문자·문장부호 차이, 한국어/영어 대표 별칭(카카오톡/KakaoTalk,
 *    유튜브/YouTube, 인스타그램/Instagram, 디스코드/Discord, 크롬/Chrome 등)을 고려한다.
 *
 * v1.2.3: 비슷한 이름의 다른 앱을 잘못 여는 문제 수정 — 자동 실행은 "확실한 일치"만.
 *  - 즉시 실행: 정규화 라벨 정확 일치 / 패키지명 정확 일치 / 대표 별칭 정확 일치(같은 별칭 묶음의
 *    정확한 이름끼리만 — 부분 포함·문자열 포함은 별칭으로 치지 않는다).
 *  - 엄격한 오타 허용: 정규화 길이 5자 이상이고 편집거리 1 이하인 앱이 전체에서 딱 하나일 때만.
 *  - 그 밖의 부분 일치(prefix/contains/토큰/패키지 조각)는 자동 실행하지 않고 [MatchResult.best]=null,
 *    [MatchResult.ambiguous]=true, [MatchResult.candidates] 목록으로 모델에 돌려줘 화면 맥락에 맞는
 *    앱을 다시 고르게 한다. (예: "네이버" → "네이버 지도"/"네이버 페이"를 임의로 열지 않는다)
 */
object AppLaunchMatcher {

    data class AppEntry(
        val packageName: String,
        val label: String,
        val activityName: String? = null
    )

    enum class MatchKind {
        /** 정규화 라벨이 정확히 같다. */
        EXACT_LABEL,
        /** 패키지명이 정확히 같다. */
        EXACT_PACKAGE,
        /** 대표 별칭 묶음이 정확히 같다 (예: 카톡 ↔ 카카오톡, 네이버 ↔ NAVER). */
        EXACT_ALIAS,
        /** 길이 5자 이상·편집거리 1 이하 오타가 전체에서 유일하게 일치. */
        UNIQUE_FUZZY,
        /** 후보가 여러 개로 비슷하거나 확실하지 않아 자동 실행하지 않음. */
        AMBIGUOUS,
        /** 정확 일치는 아니고 비슷한 후보만 있음. */
        PARTIAL,
        NONE
    }

    data class MatchResult(
        /** 자동으로 열어도 확실한 앱. 확실하지 않으면 null. */
        val best: AppEntry?,
        val score: Int,
        /** 관련도 순 후보 목록 (최대 8개). */
        val candidates: List<AppEntry>,
        /** 자동 실행하지 않은 이유가 "후보가 여러 개/불확실"인지. */
        val ambiguous: Boolean = false,
        val kind: MatchKind = MatchKind.NONE
    )

    private const val SCORE_EXACT = 100
    private const val SCORE_EXACT_ALIAS = 92
    private const val SCORE_STRICT_FUZZY = 70
    private const val SCORE_PARTIAL_PREFIX = 60
    private const val SCORE_PARTIAL_SEGMENT = 56
    private const val SCORE_PARTIAL_CONTAINS = 55
    private const val SCORE_PARTIAL_TOKENS = 54
    private const val SCORE_PARTIAL_PACKAGE = 50
    private const val SCORE_PARTIAL_SEGMENT_PART = 45
    private const val SCORE_PARTIAL_FUZZY = 42

    /** v1.2.9-test (code 67): 엄격한 오타 자동 실행 최소 정규화 길이(5 → 3). 전체에서 유일할 때만. */
    private const val STRICT_FUZZY_MIN_LEN = 3

    /** 한국어/영어 대표 앱 별칭 — 같은 묶음의 이름은 서로 같은 앱으로 본다. (정규화된 소문자·공백 없음) */
    private val ALIAS_GROUPS: List<List<String>> = listOf(
        listOf("카카오톡", "카톡", "kakaotalk"),
        listOf("유튜브", "유튭", "youtube"),
        listOf("유튜브뮤직", "유튜브 뮤직", "유튭뮤직", "youtubemusic"),
        listOf("인스타그램", "인스타", "instagram", "insta"),
        listOf("네이버", "naver"),
        listOf("네이버지도", "네이버 지도", "네맵", "navermap"),
        listOf("네이버웹툰", "naverwebtoon"),
        listOf("네이버페이", "naverpay"),
        listOf("디스코드", "디코", "discord"),
        listOf("크롬", "chrome"),
        listOf("구글", "google"),
        listOf("구글지도", "googlemaps", "지도", "maps"),
        listOf("지메일", "gmail"),
        listOf("카카오맵", "카맵", "kakaomap"),
        listOf("카카오내비", "카카오네비", "kakaonavi"),
        listOf("카카오페이", "kakaopay"),
        listOf("카카오티", "카카오t", "kakaot"),
        listOf("배달의민족", "배민", "baemin"),
        listOf("쿠팡", "coupang"),
        listOf("멜론", "melon"),
        listOf("넷플릭스", "넷플", "netflix"),
        listOf("스포티파이", "spotify"),
        listOf("페이스북", "페북", "facebook"),
        listOf("텔레그램", "telegram"),
        listOf("왓츠앱", "whatsapp"),
        listOf("슬랙", "slack"),
        listOf("줌", "zoom"),
        listOf("틱톡", "tiktok"),
        listOf("트위치", "twitch"),
        listOf("챗지피티", "chatgpt", "openai"),
        listOf("설정", "settings"),
        listOf("카메라", "camera"),
        listOf("갤러리", "gallery", "photos", "사진"),
        listOf("시계", "clock"),
        listOf("계산기", "calculator"),
        listOf("캘린더", "calendar"),
        listOf("메시지", "문자", "messages", "sms"),
        listOf("전화", "phone", "dialer"),
        listOf("연락처", "contacts", "주소록"),
        listOf("파일", "내파일", "files", "myfiles"),
        listOf("플레이스토어", "playstore", "googleplay", "play스토어"),
        listOf("삼성인터넷", "samsunginternet"),
        listOf("삼성노트", "samsungnotes"),
        listOf("삼성헬스", "samsunghealth"),
        listOf("스마트싱스", "smartthings"),
        listOf("구글포토", "googlephotos"),
        listOf("구글드라이브", "googledrive", "드라이브"),
        listOf("구글캘린더", "googlecalendar"),
        listOf("디즈니플러스", "disneyplus"),
        listOf("왓챠", "watcha"),
        listOf("웨이브", "wavve"),
        listOf("티빙", "tving"),
        listOf("당근", "당근마켓", "karrot"),
        listOf("번개장터", "bunjang"),
        listOf("중고나라", "joonggonara"),
        listOf("이마트", "emart"),
        listOf("올리브영", "oliveyoung"),
        listOf("무신사", "musinsa"),
        listOf("우버", "uber"),
        listOf("에어비앤비", "airbnb"),
        listOf("캐치테이블", "catchtable"),
        listOf("야놀자", "yanolja"),
        listOf("노션", "notion"),
        listOf("피그마", "figma"),
        listOf("스팀", "steam"),
        listOf("발로란트", "valorant"),
        listOf("마인크래프트", "minecraft"),
        listOf("브롤스타즈", "brawlstars"),
        listOf("로블록스", "roblox"),
        listOf("듀오링고", "duolingo"),
        listOf("체스닷컴", "chesscom"),
        listOf("에브리타임", "everytime"),
        listOf("클래스팅", "classting"),
        listOf("리디", "ridi"),
        listOf("밀리의서재", "millie"),
        listOf("예스24", "yes24"),
        listOf("알라딘", "aladin"),
        listOf("교보문고", "kyobobook"),
        listOf("쿠팡플레이", "쿠플", "coupangplay")
    )

    private data class ScoredApp(
        val app: AppEntry,
        val score: Int,
        val exact: Boolean,
        val strictFuzzy: Boolean,
        val kind: MatchKind
    )

    /** 소문자로 만들고 공백·문장부호를 제거해 비교하기 쉬운 형태로 만든다. */
    fun normalize(raw: String): String {
        val sb = StringBuilder()
        for (ch in raw.trim().lowercase()) {
            if (ch.isLetterOrDigit()) sb.append(ch)
        }
        return sb.toString()
    }

    /** 설치된 모든 런처 가능 앱 목록을 만든다. (런처 인텐트 + LauncherApps + getInstalledApplications) */
    fun collectLaunchable(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val byPkg = LinkedHashMap<String, AppEntry>()

        // 1) 런처 인텐트(ACTION_MAIN + CATEGORY_LAUNCHER) 전체 조회
        try {
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved: List<ResolveInfo> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(
                    intent,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
                )
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
            }
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                val pkg = ai.packageName.orEmpty()
                if (pkg.isEmpty()) continue
                val label = try {
                    ri.loadLabel(pm).toString().trim()
                } catch (_: Throwable) {
                    ""
                }
                if (label.isNotEmpty() && !byPkg.containsKey(pkg)) {
                    byPkg[pkg] = AppEntry(pkg, label, ai.name)
                }
            }
        } catch (_: Throwable) {
        }

        // 2) LauncherApps — 현재 사용자에게 등록된 런처 활동
        try {
            val launcherApps = context.getSystemService(Context.LAUNCHER_APPS_SERVICE) as? LauncherApps
            if (launcherApps != null) {
                val activities = launcherApps.getActivityList(null, Process.myUserHandle())
                for (info in activities) {
                    val pkg = info.componentName.packageName.orEmpty()
                    if (pkg.isEmpty()) continue
                    val label = try {
                        info.label?.toString()?.trim().orEmpty()
                    } catch (_: Throwable) {
                        ""
                    }
                    if (label.isNotEmpty() && !byPkg.containsKey(pkg)) {
                        byPkg[pkg] = AppEntry(pkg, label, info.name)
                    }
                }
            }
        } catch (_: Throwable) {
        }

        // 3) 설치된 앱 전체(getInstalledApplications) + getLaunchIntentForPackage 폴백
        try {
            val apps = pm.getInstalledApplications(PackageManager.GET_META_DATA)
            for (app in apps) {
                val pkg = app.packageName.orEmpty()
                if (pkg.isEmpty() || byPkg.containsKey(pkg)) continue
                val label = try {
                    pm.getApplicationLabel(app).toString().trim()
                } catch (_: Throwable) {
                    ""
                }
                if (label.isEmpty()) continue
                val launchable = try {
                    pm.getLaunchIntentForPackage(pkg) != null
                } catch (_: Throwable) {
                    false
                }
                if (launchable) {
                    byPkg[pkg] = AppEntry(pkg, label, null)
                }
            }
        } catch (_: Throwable) {
        }

        return byPkg.values.toList()
    }

    /** 패키지명이 정확히 같은 앱 한 건을 돌려준다. (대소문자·문장부호 정규화까지 허용) */
    fun findExactByPackage(packageName: String, apps: List<AppEntry>): AppEntry? {
        val raw = packageName.trim()
        if (raw.isEmpty()) return null
        val norm = normalize(raw)
        return apps.firstOrNull { it.packageName.equals(raw, ignoreCase = true) }
            ?: apps.firstOrNull { norm.isNotEmpty() && normalize(it.packageName) == norm }
    }

    /** 패키지명 조각으로 후보 목록만 찾는다. (자동 실행에는 쓰지 않는다) */
    fun findByPackageFragment(packageName: String, apps: List<AppEntry>): List<AppEntry> {
        val raw = packageName.trim().lowercase()
        val norm = normalize(packageName)
        if (raw.isEmpty() || raw.length < 3) return emptyList()
        return apps.filter {
            val p = it.packageName.lowercase()
            p.contains(raw) || (norm.length >= 3 && normalize(it.packageName).contains(norm))
        }
    }

    /**
     * query 와 가장 잘 맞는 앱과 후보 목록을 돌려준다.
     * v1.2.3: best 는 "확실한 일치"(라벨/패키지/대표 별칭 정확 일치, 또는 길이 5자 이상 편집거리 1 이하가 유일)일
     * 때만 채워진다. 애매하면 best=null, ambiguous=true, candidates 목록으로 알려 준다.
     */
    fun findBest(query: String, apps: List<AppEntry>): MatchResult {
        val rawLower = query.trim().lowercase()
        val qNorm = normalize(query)
        if (qNorm.isEmpty() || apps.isEmpty()) {
            return MatchResult(null, 0, emptyList(), false, MatchKind.NONE)
        }
        val qTokens = rawLower.split(Regex("\\s+")).map { normalize(it) }.filter { it.isNotEmpty() }
        val qAliasIds = exactAliasGroupIds(qNorm)

        val scored = ArrayList<ScoredApp>(apps.size)
        for (app in apps) {
            val s = scoreApp(rawLower, qNorm, qTokens, qAliasIds, app)
            if (s.score > 0) scored.add(s)
        }
        if (scored.isEmpty()) {
            return MatchResult(null, 0, emptyList(), false, MatchKind.NONE)
        }

        val sorted = scored.sortedWith(
            compareByDescending<ScoredApp> { it.score }
                .thenBy { kotlin.math.abs(normalize(it.app.label).length - qNorm.length) }
                .thenBy { it.app.label.lowercase() }
        )
        val orderedApps = sorted.map { it.app }.take(8)

        // 1) 정확 일치(라벨·패키지·대표 별칭)만 즉시 실행 후보. 동점이면 하나를 고르지 않는다.
        val exactHits = sorted.filter { it.exact }
        if (exactHits.isNotEmpty()) {
            val topExactScore = exactHits.maxOf { it.score }
            val winners = exactHits.filter { it.score == topExactScore }
            if (winners.size == 1) {
                return MatchResult(winners[0].app, topExactScore, orderedApps, false, winners[0].kind)
            }
            return MatchResult(null, topExactScore, orderedApps, true, MatchKind.AMBIGUOUS)
        }

        // 2) 엄격한 오타 허용(code 67): 정규화 길이 3자 이상·편집거리 1 이하가 전체에서 유일할 때만 실행.
        //    (2자 이하·다수 동률은 기존처럼 ambiguous — 예: "카카오"는 카카오톡/맵/T 가 동률)
        val fuzzyHits = sorted.filter { it.strictFuzzy }
        if (fuzzyHits.size == 1) {
            return MatchResult(fuzzyHits[0].app, fuzzyHits[0].score, orderedApps, false, MatchKind.UNIQUE_FUZZY)
        }
        if (fuzzyHits.size > 1) {
            return MatchResult(null, fuzzyHits[0].score, orderedApps, true, MatchKind.AMBIGUOUS)
        }

        // 3) 그 밖의 부분 일치·짧은 오타는 자동 실행하지 않고 후보 목록만 제시한다.
        return MatchResult(null, sorted[0].score, orderedApps, true, MatchKind.PARTIAL)
    }

    /**
     * v1.2.9-test (code 69): 앱을 열 때는 항상 앱의 시작(런처) 화면으로 새로 시작하는 플래그.
     *  - v1.2.8 까지는 NEW_TASK|RESET_TASK_IF_NEEDED 만 넣어, 백그라운드에 남아 있던 앱의 마지막 화면
     *    (예: 이전에 보던 특정 사람과의 DM 채팅방)이 그대로 복원됐다 — Sky 가 아무것도 누르지 않았는데
     *    그 채팅방이 새 요청의 대상인 척 나타나 엉뚱한 사람의 채팅방으로 "들어갔다"고 보고하게 된다.
     *  - FLAG_ACTIVITY_CLEAR_TASK 를 함께 쓰면 기존 태스크 스택을 비우고 런처 활동을 새 루트로 시작한다.
     *  - 앱이 이미 화면에 떠 있으면 SkyAccessibilityService.launchApp 이 재실행하지 않고 그 화면을 유지한다
     *    ("여기에 보내줘"처럼 열려 있는 화면을 그대로 쓰는 요청 보호).
     */
    const val FLAG_NEW_TASK_BIT = 0x10000000
    const val FLAG_RESET_TASK_IF_NEEDED_BIT = 0x00200000
    const val FLAG_CLEAR_TASK_BIT = 0x00008000

    /** 앱 열기 인텐트에 붙이는 플래그(새 태스크 + 기존 스택 비우고 런처 화면으로). */
    fun freshLaunchFlags(): Int =
        FLAG_NEW_TASK_BIT or FLAG_RESET_TASK_IF_NEEDED_BIT or FLAG_CLEAR_TASK_BIT

    /** 앱 실행 인텐트를 만든다. getLaunchIntentForPackage 가 없으면 런처 활동으로 직접 만든다. */
    fun buildLaunchIntent(pm: PackageManager, entry: AppEntry): Intent? {
        val direct = try {
            pm.getLaunchIntentForPackage(entry.packageName)
        } catch (_: Throwable) {
            null
        }
        if (direct != null) return direct
        val act = entry.activityName ?: return null
        return Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            setClassName(entry.packageName, act)
        }
    }

    /** query 가 어떤 별칭 묶음의 "정확히 같은" 별칭일 때만 그 묶음 번호를 돌려준다. (부분 포함 불인정) */
    private fun exactAliasGroupIds(qNorm: String): Set<Int> {
        if (qNorm.length < 2) return emptySet()
        val ids = HashSet<Int>()
        for ((idx, group) in ALIAS_GROUPS.withIndex()) {
            if (group.any { alias -> alias == qNorm }) ids.add(idx)
        }
        return ids
    }

    /** 앱의 라벨·패키지명이 어떤 별칭 묶음의 별칭과 "정확히 같은" 묶음 번호를 돌려준다.
     *  패키지 조각(예: com.google.* 의 'google')은 보지 않는다 — 벤더 조각 하나로 같은 회사의
     *  다른 앱들(YouTube·Gmail·Maps…)이 모두 "구글" 일치가 되는 오매칭을 막기 위해서다. */
    private fun exactAliasGroupIdsForApp(labelNorm: String, pkgCompact: String): Set<Int> {
        val ids = HashSet<Int>()
        for ((idx, group) in ALIAS_GROUPS.withIndex()) {
            if (group.any { alias ->
                    alias.length >= 2 && (alias == labelNorm || alias == pkgCompact)
                }
            ) {
                ids.add(idx)
            }
        }
        return ids
    }

    private fun scoreApp(
        rawLower: String,
        qNorm: String,
        qTokens: List<String>,
        qAliasIds: Set<Int>,
        app: AppEntry
    ): ScoredApp {
        val labelRaw = app.label.trim()
        val labelLower = labelRaw.lowercase()
        val labelNorm = normalize(labelRaw)
        val pkgLower = app.packageName.trim().lowercase()
        val pkgCompact = normalize(app.packageName)
        val segments = pkgLower.split('.').filter { it.isNotBlank() }

        // 1) 정확 일치 — 라벨 / 패키지명 / 대표 별칭
        if (rawLower.isNotEmpty() && (labelLower == rawLower || (labelNorm.isNotEmpty() && qNorm == labelNorm))) {
            return ScoredApp(app, SCORE_EXACT, true, false, MatchKind.EXACT_LABEL)
        }
        if (rawLower.isNotEmpty() && (pkgLower == rawLower || (pkgCompact.isNotEmpty() && qNorm == pkgCompact))) {
            return ScoredApp(app, SCORE_EXACT, true, false, MatchKind.EXACT_PACKAGE)
        }
        val appAliasGroups = exactAliasGroupIdsForApp(labelNorm, pkgCompact)
        if (qAliasIds.isNotEmpty() && appAliasGroups.any { it in qAliasIds }) {
            return ScoredApp(app, SCORE_EXACT_ALIAS, true, false, MatchKind.EXACT_ALIAS)
        }

        // 2) 부분 일치 — 후보 목록용 점수일 뿐 자동 실행에는 쓰지 않는다.
        var score = 0
        if (labelNorm.isNotEmpty()) {
            val shorter = minOf(qNorm.length, labelNorm.length)
            if (shorter >= 2 && (labelNorm.startsWith(qNorm) || qNorm.startsWith(labelNorm))) {
                score = maxOf(score, SCORE_PARTIAL_PREFIX)
            }
            if (labelNorm.length >= 2 && (labelNorm.contains(qNorm) || (qNorm.contains(labelNorm) && labelNorm.length >= 2))) {
                score = maxOf(score, SCORE_PARTIAL_CONTAINS)
            }
        }
        if (qNorm.length >= 2 && segments.any { it == qNorm }) score = maxOf(score, SCORE_PARTIAL_SEGMENT)
        if (qTokens.isNotEmpty() && qTokens.all { tok ->
                labelLower.contains(tok) || pkgLower.contains(tok) ||
                    labelNorm.contains(tok) || pkgCompact.contains(tok)
            }
        ) {
            score = maxOf(score, SCORE_PARTIAL_TOKENS)
        }
        if (qNorm.length >= 3 && (pkgCompact.contains(qNorm) || pkgLower.contains(rawLower))) {
            score = maxOf(score, SCORE_PARTIAL_PACKAGE)
        }
        if (qNorm.length >= 3) {
            for (seg in segments) {
                if (seg.length >= 3 && (seg.contains(qNorm) || qNorm.contains(seg))) {
                    score = maxOf(score, SCORE_PARTIAL_SEGMENT_PART)
                }
            }
        }

        // 3) 오타 — 후보로는 넓게(길이/4), 자동 실행은 길이 5자 이상·편집거리 1 이하일 때만(유일성은 findBest에서).
        var strictFuzzy = false
        if (qNorm.length >= 3 && labelNorm.length >= 3) {
            val d = editDistance(qNorm, labelNorm)
            val limit = maxOf(1, minOf(qNorm.length, labelNorm.length) / 4)
            if (d <= limit) score = maxOf(score, SCORE_PARTIAL_FUZZY)
            if (qNorm.length >= STRICT_FUZZY_MIN_LEN && labelNorm.length >= STRICT_FUZZY_MIN_LEN && d <= 1) {
                strictFuzzy = true
                score = maxOf(score, SCORE_STRICT_FUZZY)
            }
        }

        // 2.5~3.5) 대표 별칭과의 부분 일치·오타 — 라벨이 영문이어도 한국어 별칭의 오타
        //          (예: "유루브" → 유튜브/YouTube, "인스타그람" → 인스타그램/Instagram)를 후보나 엄격 오타로 잡는다.
        for (idx in appAliasGroups) {
            for (alias in ALIAS_GROUPS[idx]) {
                if (alias.length < 2 || alias == qNorm) continue
                val shorter = minOf(qNorm.length, alias.length)
                if (shorter >= 2 && (alias.startsWith(qNorm) || qNorm.startsWith(alias))) {
                    score = maxOf(score, SCORE_PARTIAL_PREFIX)
                }
                if (qNorm.contains(alias)) {
                    score = maxOf(score, SCORE_PARTIAL_CONTAINS)
                }
                if (shorter >= 3) {
                    val d = editDistance(qNorm, alias)
                    val limit = maxOf(1, shorter / 4)
                    if (d <= limit) score = maxOf(score, SCORE_PARTIAL_FUZZY)
                    if (qNorm.length >= STRICT_FUZZY_MIN_LEN && alias.length >= STRICT_FUZZY_MIN_LEN && d <= 1) {
                        strictFuzzy = true
                        score = maxOf(score, SCORE_STRICT_FUZZY)
                    }
                }
            }
        }

        return ScoredApp(app, score, false, strictFuzzy, if (score > 0) MatchKind.PARTIAL else MatchKind.NONE)
    }

    private fun editDistance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
            }
            val tmp = prev
            prev = cur
            cur = tmp
        }
        return prev[b.length]
    }
}
