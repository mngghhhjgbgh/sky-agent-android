package com.skyagent.app

import kotlinx.coroutines.flow.MutableStateFlow

/**
 * 서비스(세션)와 Compose UI가 상태를 공유하는 전역 홀더.
 */
object AgentState {
    val running = MutableStateFlow(false)
    val muted = MutableStateFlow(false)
    val status = MutableStateFlow("대기 중")
    val lastUserText = MutableStateFlow("")
    val lastAgentText = MutableStateFlow("")
    val toolLog = MutableStateFlow<List<String>>(emptyList())
    val accessibilityConnected = MutableStateFlow(false)

    fun addToolLog(line: String) {
        val current = toolLog.value
        val next = (current + line).takeLast(6)
        toolLog.value = next
    }

    fun resetTranscript() {
        lastUserText.value = ""
        lastAgentText.value = ""
        toolLog.value = emptyList()
    }
}
