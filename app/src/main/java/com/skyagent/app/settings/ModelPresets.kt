package com.skyagent.app.settings

import com.skyagent.app.i18n.L

/**
 * v1.1.11: 모델 선택 UI 와 할당량 초과 시 자동 모델 전환이 함께 쓰는 프리셋 모델 목록.
 * 번역/전사 전용(translate/transcribe)은 제외. v1.2.8-test(code 53)부터 gemini-live-duplex-1 은
 * Live Interactions WebRTC(+WebSocket 폴백)로 지원하므로 포함한다.
 */
data class PresetModel(
    val id: String,
    val descKo: String,
    val descEn: String
) {
    /** 현재 앱 언어에 맞는 짧은 설명 */
    fun desc(): String = L.t(descKo, descEn)
}

object ModelPresets {
    /** v1.2.8 (code 46): 권장 · 기본 = gemini-4-live(GA). 할당량 초과 시 자동 전환은 이 순서대로 아직 시도하지 않은 모델을 고른다. */
    val ALL: List<PresetModel> = listOf(
        PresetModel("gemini-4-live", "권장 · 기본", "Recommended · Default"),
        PresetModel("gemini-live-1", "최신", "Latest"),
        PresetModel("gemini-live-duplex-1", "풀듀플렉스 · WebRTC", "Full-duplex · WebRTC"),
        PresetModel("gemini-3.8-live", "초저지연", "Ultra-low latency"),
        PresetModel("gemini-3.8-live-extended-thinking", "깊은 추론", "Deep reasoning"),
        PresetModel("gemini-3.1-flash-live-preview", "구형 프리뷰", "Older preview"),
        PresetModel("gemini-2.5-flash-native-audio-preview-12-2025", "2.5 네이티브 오디오", "2.5 native audio")
    )

    val IDS: List<String> = ALL.map { it.id }

    fun normalize(id: String): String = id.trim().removePrefix("models/").lowercase()
}
