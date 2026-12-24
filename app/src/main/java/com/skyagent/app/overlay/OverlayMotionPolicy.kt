package com.skyagent.app.overlay

/**
 * v1.2.8-test (code 62): 하단 바(배지·정지 버튼·인라인 채팅) 전환 애니메이션의 순수 정책.
 *
 * 사용자 피드백(2026-12-25): "하단 바에 애니메이션 추가해서 부드럽게해줘".
 * 옵시디언 다크(#09090B/#121215/#1A1A1F, 보더 #27272A, 텍스트 #F4F4F5/#A1A1AA, 라이브 블루 #3B82F6) 톤에
 * 맞춘 짧고 과하지 않은 FastOutSlowIn 계열 모션. 모든 지속시간은 [durationFor] 로
 * 시스템 애니메이션 배율/ValueAnimator.areAnimatorsEnabled() 를 존중해 0 이 될 수 있다.
 */
object OverlayMotionPolicy {

    /** 배지 등장: 아래에서 10dp 올라오며 0.94 → 1.0 스케일 + 페이드 인. */
    const val SHOW_MS = 260L
    /** 배지 퇴장: 170ms 로 빠르게 내려가며 페이드 아웃. */
    const val HIDE_MS = 170L
    const val SHOW_SLIDE_DP = 10f
    const val SHOW_START_SCALE = 0.94f

    /** 상태 라벨 교체: 옛 문구 70ms 아웃(위로 4dp) → 새 문구 150ms 인(아래 4dp 에서 올라옴). */
    const val LABEL_OUT_MS = 70L
    const val LABEL_IN_MS = 150L
    const val LABEL_SLIDE_DP = 4f

    /** 배지 문구 길이가 바뀔 때 알약 창 폭을 부드럽게 보간하는 시간. */
    const val LABEL_WIDTH_MS = 190L

    /** 정지 버튼(■)·구분선 등장/퇴장: 폭 0↔30dp + 알파 + 0.8↔1.0 스케일. */
    const val STOP_IN_MS = 190L
    const val STOP_OUT_MS = 130L
    const val STOP_START_SCALE = 0.80f

    /** 버튼 터치 프레스 피드백: 누르면 0.96, 떼면 1.0. */
    const val PRESS_SCALE = 0.96f
    const val PRESS_IN_MS = 90L
    const val PRESS_OUT_MS = 130L

    /** 인라인 채팅 펼침/접힘 (기존 값 유지). */
    const val EXPAND_MS = 300L
    const val COLLAPSE_MS = 230L

    /** 시스템 애니메이션 OFF(배율 0)이거나 ValueAnimator.areAnimatorsEnabled()==false 이면 즉시 전환. */
    fun durationFor(baseMs: Long, animationsEnabled: Boolean): Long =
        if (animationsEnabled) baseMs.coerceAtLeast(0L) else 0L

    /**
     * 스프링 없이도 '부드러운 감속'을 내는 FastOutSlowIn 곡선(cubic-bezier(0.4, 0, 0.2, 1)).
     * Android ViewAnimationUtils 의 PathInterpolator 와 같은 제어점.
     */
    const val EASE_X1 = 0.4f
    const val EASE_Y1 = 0.0f
    const val EASE_X2 = 0.2f
    const val EASE_Y2 = 1.0f

    /** 펼침 애니메이션의 감속 곡선(cubic-bezier(0.22, 1, 0.36, 1)). */
    const val EXPAND_X1 = 0.22f
    const val EXPAND_Y1 = 1.0f
    const val EXPAND_X2 = 0.36f
    const val EXPAND_Y2 = 1.0f

    private val DIGITS = Regex("\\d+")

    /**
     * 두 문구가 숫자만 다른가(예: "누르는 중 · 2/4" ↔ "누르는 중 · 3/4").
     * 그렇다면 슬라이드 없이 짧은 크로스페이드만 해 배지가 차분하게 유지된다.
     */
    fun differsOnlyInDigits(oldText: String, newText: String): Boolean {
        if (oldText == newText) return false
        return oldText.replace(DIGITS, "#") == newText.replace(DIGITS, "#")
    }
}
