package com.skyagent.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.3: AppLaunchMatcher 단위 테스트 — 비슷한 이름의 다른 앱을 잘못 여는 문제 방지 검증.
 * (순수 Kotlin 로직만 호출하므로 JVM 단위 테스트로 실행된다: ./gradlew testDebugUnitTest)
 */
class AppLaunchMatcherTest {

    private fun app(pkg: String, label: String) = AppLaunchMatcher.AppEntry(pkg, label, null)

    private val apps: List<AppLaunchMatcher.AppEntry> = listOf(
        app("com.nhn.android.search", "NAVER"),
        app("com.nhn.android.nmap", "네이버 지도"),
        app("com.nhn.android.naverpay", "네이버페이"),
        app("com.nhn.android.webtoon", "네이버 웹툰"),
        app("com.kakao.talk", "카카오톡"),
        app("net.daum.android.map", "카카오맵"),
        app("com.locnall.KimGiSa", "카카오내비"),
        app("com.kakao.t", "카카오 T"),
        app("com.kakao.pay", "카카오페이"),
        app("com.google.android.youtube", "YouTube"),
        app("com.google.android.apps.youtube.music", "YouTube Music"),
        app("com.google.android.apps.maps", "지도"),
        app("com.instagram.android", "Instagram"),
        app("com.android.settings", "설정"),
        app("com.sec.android.app.camera", "카메라"),
        app("com.google.android.gm", "Gmail"),
        app("me.eatfood.app", "배달의민족"),
        app("com.android.deskclock", "시계")
    )

    @Test
    fun naverOpensNaverNotSimilarNamedApps() {
        val r = AppLaunchMatcher.findBest("네이버", apps)
        assertNotNull("'네이버'는 설치된 NAVER 앱에 정확히(별칭) 일치해야 한다", r.best)
        assertEquals("com.nhn.android.search", r.best!!.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_ALIAS, r.kind)
        assertFalse(r.ambiguous)
    }

    @Test
    fun naverWithoutNaverAppReturnsAmbiguousCandidatesInsteadOfOpeningSimilarApp() {
        val withoutNaver = apps.filter { it.packageName != "com.nhn.android.search" }
        val r = AppLaunchMatcher.findBest("네이버", withoutNaver)
        assertNull("'네이버'만으로는 네이버 지도/페이 등을 임의로 열면 안 된다", r.best)
        assertTrue(r.ambiguous)
        val pkgs = r.candidates.map { it.packageName }
        assertTrue(pkgs.contains("com.nhn.android.nmap"))
        assertTrue(pkgs.contains("com.nhn.android.naverpay"))
        assertTrue(pkgs.contains("com.nhn.android.webtoon"))
    }

    @Test
    fun naverMapMatchesExactly() {
        val r1 = AppLaunchMatcher.findBest("네이버 지도", apps)
        assertNotNull(r1.best)
        assertEquals("com.nhn.android.nmap", r1.best!!.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_LABEL, r1.kind)

        val r2 = AppLaunchMatcher.findBest("네이버지도", apps)
        assertNotNull(r2.best)
        assertEquals("com.nhn.android.nmap", r2.best!!.packageName)
    }

    @Test
    fun kakaoOnlyIsAmbiguousAcrossKakaoApps() {
        val r = AppLaunchMatcher.findBest("카카오", apps)
        assertNull("'카카오'만으로는 카카오톡/맵/T/페이/내비 중 하나를 임의로 열면 안 된다", r.best)
        assertTrue(r.ambiguous)
        val pkgs = r.candidates.map { it.packageName }
        assertTrue(pkgs.contains("com.kakao.talk"))
        assertTrue(pkgs.contains("net.daum.android.map"))
        assertTrue(pkgs.contains("com.kakao.t"))
        assertTrue(pkgs.contains("com.kakao.pay"))
        assertTrue(pkgs.contains("com.locnall.KimGiSa"))
    }

    @Test
    fun kakaoTalkMatchesByLabelAliasAndEnglishName() {
        val r1 = AppLaunchMatcher.findBest("카카오톡", apps)
        assertEquals("com.kakao.talk", r1.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_LABEL, r1.kind)

        val r2 = AppLaunchMatcher.findBest("카톡", apps)
        assertEquals("com.kakao.talk", r2.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_ALIAS, r2.kind)

        val r3 = AppLaunchMatcher.findBest("KakaoTalk", apps)
        assertEquals("com.kakao.talk", r3.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_ALIAS, r3.kind)
    }

    @Test
    fun youtubeAndYoutubeMusicAreDistinguished() {
        val r1 = AppLaunchMatcher.findBest("유튜브", apps)
        assertEquals("com.google.android.youtube", r1.best?.packageName)
        assertFalse(r1.ambiguous)

        val r2 = AppLaunchMatcher.findBest("유튜브 뮤직", apps)
        assertEquals("com.google.android.apps.youtube.music", r2.best?.packageName)

        val r3 = AppLaunchMatcher.findBest("YouTube Music", apps)
        assertEquals("com.google.android.apps.youtube.music", r3.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_LABEL, r3.kind)
    }

    @Test
    fun mapsAliasOpensGoogleMapsAndNeverArbitrarilyOpensNaverMap() {
        val r = AppLaunchMatcher.findBest("지도", apps)
        assertEquals("com.google.android.apps.maps", r.best?.packageName)

        val onlyNaver = listOf(app("com.nhn.android.nmap", "네이버 지도"))
        val r2 = AppLaunchMatcher.findBest("지도", onlyNaver)
        assertNull(r2.best)
        assertTrue(r2.ambiguous)
        assertTrue(r2.candidates.any { it.packageName == "com.nhn.android.nmap" })
    }

    @Test
    fun shortUniqueTypoWithinDistanceOneOpensImmediatelyAfterCode67() {
        // v1.2.9-test (code 67): 길이 3자 이상·편집거리 1 이하가 전체에서 유일하면 즉시 실행.
        val r = AppLaunchMatcher.findBest("유루브", apps)
        assertNotNull("3자 오타가 유일하면 바로 연다", r.best)
        assertEquals("com.google.android.youtube", r.best!!.packageName)
        assertTrue(r.kind == AppLaunchMatcher.MatchKind.UNIQUE_FUZZY || r.kind == AppLaunchMatcher.MatchKind.PARTIAL)
        assertFalse(r.ambiguous)
    }

    @Test
    fun shortAliasesAndSlangOpenImmediately() {
        for ((q, pkg) in listOf(
            "유튭" to "com.google.android.youtube",
            "유튜브" to "com.google.android.youtube",
            "유투브" to "com.google.android.youtube",
            "인스타" to "com.instagram.android",
            "카톡" to "com.kakao.talk",
            "배민" to "me.eatfood.app"
        )) {
            val r = AppLaunchMatcher.findBest(q, apps)
            assertNotNull("[$q] should match", r.best)
            assertEquals("[$q]", pkg, r.best!!.packageName)
            assertFalse("[$q] not ambiguous", r.ambiguous)
        }
    }

    @Test
    fun threeCharTypoMatchingMultipleAppsStaysAmbiguous() {
        // "카카오"는 카카오톡·카카오맵·카카오T 와 편집거리 1 로 동률 → 임의로 열지 않는다.
        val r = AppLaunchMatcher.findBest("카카오", apps)
        assertNull(r.best)
        assertTrue(r.ambiguous)
    }

    @Test
    fun longUniqueTypoWithinDistanceOneMayOpen() {
        val r = AppLaunchMatcher.findBest("배달의민죽", apps)
        assertNotNull(r.best)
        assertEquals("me.eatfood.app", r.best!!.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.UNIQUE_FUZZY, r.kind)
    }

    @Test
    fun longTypoMatchingTwoAppsIsAmbiguous() {
        val two = listOf(app("app.alpha", "알파테스트"), app("app.beta", "알파테스타"))
        val r = AppLaunchMatcher.findBest("알파테스투", two)
        assertNull(r.best)
        assertTrue(r.ambiguous)
        assertTrue(r.candidates.size == 2)
    }

    @Test
    fun duplicateExactLabelIsAmbiguous() {
        val twoClocks = apps + app("com.sec.android.app.clockpackage", "시계")
        val r = AppLaunchMatcher.findBest("시계", twoClocks)
        assertNull("같은 이름의 앱이 2개면 하나를 임의로 열지 않는다", r.best)
        assertTrue(r.ambiguous)
        val pkgs = r.candidates.map { it.packageName }
        assertTrue(pkgs.contains("com.android.deskclock"))
        assertTrue(pkgs.contains("com.sec.android.app.clockpackage"))
    }

    @Test
    fun exactPackageNameOpensDirectly() {
        val r = AppLaunchMatcher.findBest("com.kakao.talk", apps)
        assertEquals("com.kakao.talk", r.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_PACKAGE, r.kind)
    }

    @Test
    fun partialPackageNameIsOnlySuggested() {
        val r = AppLaunchMatcher.findBest("com.kakao", apps)
        assertNull("패키지명 부분 일치는 자동 실행하지 않는다", r.best)
        assertTrue(r.ambiguous)
        assertTrue(r.candidates.isNotEmpty())
    }

    @Test
    fun englishAliasForSettings() {
        val r = AppLaunchMatcher.findBest("settings", apps)
        assertEquals("com.android.settings", r.best?.packageName)
        assertEquals(AppLaunchMatcher.MatchKind.EXACT_ALIAS, r.kind)
    }

    @Test
    fun unknownNameFindsNothing() {
        val r = AppLaunchMatcher.findBest("존재하지않는앱xyz", apps)
        assertNull(r.best)
        assertTrue(r.candidates.isEmpty())
        assertFalse(r.ambiguous)
        assertEquals(AppLaunchMatcher.MatchKind.NONE, r.kind)
    }
}
