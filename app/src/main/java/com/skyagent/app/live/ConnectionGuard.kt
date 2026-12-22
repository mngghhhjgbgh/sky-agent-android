package com.skyagent.app.live

/**
 * v1.2.6: WebSocket 세션 세대(generation) 가드.
 *
 * 재연결·중지로 새 소켓을 만들면 세대가 올라간다. 이전 세대의 WebSocket 콜백(onOpen/onMessage/
 * onClosing/onClosed/onFailure)은 [isCurrent] 가 false 라 전부 무시되어, 살아남은 구 소켓이
 * setup 재전송·중복 toolCall·중복 오디오를 받아도 서비스로 전달되지 않는다. 순수 Kotlin 이라 단위 테스트한다.
 */
class ConnectionGuard {

    private var generation: Long = 0L

    /** 새 연결 세대를 연다. 이전 세대는 모두 무효가 된다. */
    @Synchronized
    fun open(): Long {
        generation += 1L
        return generation
    }

    /** 현재 연결을 끊거나 중지한다 — 진행 중인 세대를 무효화한다. */
    @Synchronized
    fun invalidate() {
        generation += 1L
    }

    /** 이 콜백의 세대가 아직 현재 세대인지. */
    @Synchronized
    fun isCurrent(gen: Long): Boolean = gen == generation

    @Synchronized
    fun current(): Long = generation
}
