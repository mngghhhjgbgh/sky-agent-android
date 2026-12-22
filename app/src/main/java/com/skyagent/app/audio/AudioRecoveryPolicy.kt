package com.skyagent.app.audio

/**
 * v1.2.6(code 44): 마이크(AudioRecord) 복구·재시도 정책을 순수 Kotlin 으로 분리한 것.
 *
 * 사용자 피드백: "마이크 인식을 못할 때가 많으니까 고쳐."
 *  - AudioStreamer 의 읽기 루프는 read() 오류·예외가 나면 조용히 빠져나가 마이크가 영영 죽었다.
 *  - read() 가 0 을 돌려주는 동안(오버런·일시정지)은 바쁜 루프만 돌았다.
 *  - 이제 오류/0 읽기가 이어지면 백오프 후 AudioRecord 를 다시 열고, 연속 실패가 한도를 넘으면
 *    로그를 남기고 종료한다. 지원 기기에서는 UNPROCESSED(원음) → VOICE_RECOGNITION → MIC → DEFAULT 순으로 연다.
 *
 * Android 의존성이 없어 JVM 단위 테스트(AudioRecoveryPolicyTest)로 검증한다.
 */
object AudioRecoveryPolicy {

    /** 재오픈 전 기본 대기(ms). 시도 횟수에 비례해 늘어난다. */
    const val RECOVERY_BASE_DELAY_MS = 80L

    /** 재오픈 대기 상한(ms). */
    const val RECOVERY_MAX_DELAY_MS = 600L

    /** 연속 재오픈 실패 허용 횟수 — 넘으면 마이크 스레드를 종료한다. */
    const val MAX_RECOVERY_ATTEMPTS = 5

    /** read() 가 0 을 이만큼 연속으로 돌려주면(20ms 기준 약 1초) 레코드를 다시 연다. */
    const val ZERO_READ_REOPEN_AFTER = 200

    /** 0 읽기 중 CPU 를 태우지 않기 위한 짧은 대기(ms). */
    const val ZERO_READ_SLEEP_MS = 5L

    /** AudioRecord 를 열어 볼 AudioSource 순서 (앞에서부터 지원되는 첫 번째를 쓴다). */
    val SOURCE_ORDER: List<String> = listOf("UNPROCESSED", "VOICE_RECOGNITION", "MIC", "DEFAULT")

    /** 시도 횟수(1부터)에 따른 재오픈 대기(ms). */
    fun recoveryDelayMs(attempt: Int): Long =
        minOf(RECOVERY_MAX_DELAY_MS, RECOVERY_BASE_DELAY_MS * maxOf(1, attempt).toLong())

    /** 연속 0 읽기가 이만큼 쌓이면 레코드를 다시 열어야 하는지. */
    fun shouldReopenAfterZeros(consecutiveZeros: Int): Boolean = consecutiveZeros >= ZERO_READ_REOPEN_AFTER

    /** 재오픈 성공 시 시도 횟수를 0으로, 실패 시 +1. */
    fun nextAttempt(attempt: Int, reopenSucceeded: Boolean): Int = if (reopenSucceeded) 0 else attempt + 1

    /** 이 횟수만큼 연속으로 재오픈에 실패하면 마이크 스레드를 포기한다. */
    fun giveUp(attempt: Int): Boolean = attempt >= MAX_RECOVERY_ATTEMPTS
}
