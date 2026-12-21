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
 *    유튜브/YouTube, 인스타그램/Instagram, 네이버/Naver, 디스코드/Discord, 크롬/Chrome 등)을 고려한다.
 *  - 정확히 못 찾아도 비슷한 앱 후보를 돌려줘 모델이 바로 열 수 있게 한다.
 */
object AppLaunchMatcher {

    data class AppEntry(
        val packageName: String,
        val label: String,
        val activityName: String? = null
    )

    data class MatchResult(
        val best: AppEntry?,
        val score: Int,
        val candidates: List<AppEntry>
    )

    private const val MIN_MATCH_SCORE = 50

    /** 한국어/영어 대표 앱 별칭 — 같은 묶음의 이름은 서로 같은 앱으로 본다. (정규화된 소문자·공백 없음) */
    private val ALIAS_GROUPS: List<List<String>> = listOf(
        listOf("카카오톡", "카톡", "kakaotalk"),
        listOf("유튜브", "youtube"),
        listOf("유튜브뮤직", "youtubemusic"),
        listOf("인스타그램", "인스타", "instagram", "insta"),
        listOf("네이버", "naver"),
        listOf("네이버지도", "navermap"),
        listOf("네이버웹툰", "naverwebtoon"),
        listOf("네이버페이", "naverpay"),
        listOf("디스코드", "discord"),
        listOf("크롬", "chrome"),
        listOf("구글", "google"),
        listOf("구글지도", "googlemaps", "지도", "maps"),
        listOf("지메일", "gmail"),
        listOf("카카오맵", "kakaomap"),
        listOf("카카오내비", "카카오네비", "kakaonavi"),
        listOf("카카오페이", "kakaopay"),
        listOf("카카오뱅크", "kakaobank"),
        listOf("카카오티", "카카오t", "kakaot"),
        listOf("토스", "toss"),
        listOf("배달의민족", "배민", "baemin"),
        listOf("쿠팡", "coupang"),
        listOf("멜론", "melon"),
        listOf("넷플릭스", "netflix"),
        listOf("스포티파이", "spotify"),
        listOf("페이스북", "facebook"),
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
        listOf("교보문고", "kyobobook")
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

    /** query 와 가장 잘 맞는 앱과 후보 목록을 돌려준다. */
    fun findBest(query: String, apps: List<AppEntry>): MatchResult {
        val rawLower = query.trim().lowercase()
        val qNorm = normalize(query)
        if (qNorm.isEmpty()) return MatchResult(null, 0, emptyList())
        val qTokens = rawLower.split(Regex("\\s+")).map { normalize(it) }.filter { it.isNotEmpty() }
        val qAliasIds = aliasIdsForQuery(qNorm)

        val scored = ArrayList<Pair<AppEntry, Int>>()
        for (app in apps) {
            val score = scoreApp(rawLower, qNorm, qTokens, qAliasIds, app)
            if (score > 0) scored.add(app to score)
        }
        val top = scored.sortedWith(
            compareByDescending<Pair<AppEntry, Int>> { it.second }
                .thenBy { kotlin.math.abs(normalize(it.first.label).length - qNorm.length) }
                .thenBy { it.first.label.lowercase() }
        ).take(8)
        val best = top.firstOrNull()?.takeIf { it.second >= MIN_MATCH_SCORE }?.first
        return MatchResult(best, top.firstOrNull()?.second ?: 0, top.map { it.first })
    }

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

    private fun aliasIdsForQuery(qNorm: String): Set<Int> {
        if (qNorm.length < 2) return emptySet()
        val ids = HashSet<Int>()
        for ((idx, group) in ALIAS_GROUPS.withIndex()) {
            val hit = group.any { alias ->
                alias.length >= 2 && (
                    qNorm == alias ||
                        qNorm.contains(alias) ||
                        (qNorm.length >= 2 && alias.contains(qNorm))
                    )
            }
            if (hit) ids.add(idx)
        }
        return ids
    }

    private fun aliasIdsForApp(
        labelNorm: String,
        pkgCompact: String,
        segments: List<String>
    ): Set<Int> {
        val keys = ArrayList<String>(segments.size + 2)
        if (labelNorm.isNotEmpty()) keys.add(labelNorm)
        if (pkgCompact.isNotEmpty()) keys.add(pkgCompact)
        for (s in segments) if (s.isNotEmpty()) keys.add(s)
        val ids = HashSet<Int>()
        for ((idx, group) in ALIAS_GROUPS.withIndex()) {
            val hit = group.any { alias ->
                alias.length >= 2 && keys.any { k -> k == alias || k.contains(alias) }
            }
            if (hit) ids.add(idx)
        }
        return ids
    }

    private fun scoreApp(
        rawLower: String,
        qNorm: String,
        qTokens: List<String>,
        qAliasIds: Set<Int>,
        app: AppEntry
    ): Int {
        val labelRaw = app.label.trim()
        val labelLower = labelRaw.lowercase()
        val labelNorm = normalize(labelRaw)
        val pkgLower = app.packageName.trim().lowercase()
        val pkgCompact = normalize(app.packageName)
        val segments = pkgLower.split('.').filter { it.isNotBlank() }
        var score = 0

        if (rawLower.isNotEmpty() && (labelLower == rawLower || pkgLower == rawLower)) {
            score = maxOf(score, 100)
        }
        if (labelNorm.isNotEmpty() && qNorm == labelNorm) score = maxOf(score, 100)
        if (pkgCompact.isNotEmpty() && qNorm == pkgCompact) score = maxOf(score, 96)

        if (labelNorm.isNotEmpty()) {
            if (minOf(qNorm.length, labelNorm.length) >= 2 &&
                (qNorm.startsWith(labelNorm) || labelNorm.startsWith(qNorm))
            ) {
                score = maxOf(score, 88)
            }
            if (labelNorm.contains(qNorm) || (qNorm.contains(labelNorm) && labelNorm.length >= 2)) {
                score = maxOf(score, 82)
            }
        }
        if (segments.any { it == qNorm }) score = maxOf(score, 86)
        if (qTokens.isNotEmpty() && qTokens.all { tok ->
                labelLower.contains(tok) || pkgLower.contains(tok) ||
                    labelNorm.contains(tok) || pkgCompact.contains(tok)
            }
        ) {
            score = maxOf(score, 80)
        }
        if (qNorm.length >= 3 && (pkgCompact.contains(qNorm) || pkgLower.contains(rawLower))) {
            score = maxOf(score, 72)
        }
        val appAliasIds = aliasIdsForApp(labelNorm, pkgCompact, segments)
        if (qAliasIds.isNotEmpty() && appAliasIds.any { it in qAliasIds }) {
            score = maxOf(score, 74)
        }
        if (qNorm.length >= 3) {
            for (seg in segments) {
                if (seg.length >= 3 && (seg.contains(qNorm) || qNorm.contains(seg))) {
                    score = maxOf(score, 64)
                }
            }
        }
        if (qNorm.length >= 3 && labelNorm.length >= 3) {
            val d = editDistance(qNorm, labelNorm)
            val limit = maxOf(1, minOf(qNorm.length, labelNorm.length) / 4)
            if (d <= limit) score = maxOf(score, 58)
        }
        return score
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
