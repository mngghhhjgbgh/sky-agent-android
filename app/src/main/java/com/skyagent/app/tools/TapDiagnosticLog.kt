package com.skyagent.app.tools

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * v1.2.7-test (code 50): 최근 탭·도구 실행 로그 링 버퍼 — 순수 Kotlin(Android 의존성 없음).
 *
 * 실기기에서 또 오클릭이 나면 진단 카드의 "최근 로그 10건 복사" 버튼 한 번으로
 * [시간 · 도구 · 상태 · 요청→최종 좌표 · 대상 라벨/res_id · 거부 사유 · som_rev · 재시도] 를
 *클립보드에 복사해 그대로 붙여 넣을 수 있게 한다. (Logcat 없이 원인을 추적하기 위함)
 *
 * JVM 단위 테스트(TapDiagnosticLogTest)로 검증한다.
 */
class TapDiagnosticLog(private val capacity: Int = DEFAULT_CAPACITY) {

    data class Entry(val seq: Long, val atMs: Long, val line: String)

    private val buf = ArrayDeque<Entry>()
    private var seq: Long = 0L
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    init {
        require(capacity >= 1) { "capacity must be >= 1" }
    }

    /** 한 줄 기록을 추가하고, 오래된 것부터 잘라 최근 [capacity] 건만 남긴다. */
    @Synchronized
    fun add(atMs: Long, line: String): Entry {
        seq += 1L
        val oneLine = line.replace('\n', ' ').replace('\r', ' ').trim()
        val e = Entry(seq, atMs, oneLine)
        buf.addLast(e)
        while (buf.size > capacity) buf.removeFirst()
        return e
    }

    @Synchronized
    fun entries(): List<Entry> = buf.toList()

    @Synchronized
    fun size(): Int = buf.size

    @Synchronized
    fun clear() {
        buf.clear()
    }

    /** 복사용 텍스트: 선택적 머리말 + 최근 기록(오래된 것 → 최신). */
    @Synchronized
    fun format(header: String = ""): String {
        val sb = StringBuilder()
        if (header.isNotBlank()) {
            sb.append(header.trim()).append('\n')
        }
        if (buf.isEmpty()) {
            sb.append("(no tap log yet)")
        } else {
            for (e in buf) {
                sb.append('#').append(e.seq).append(' ')
                    .append(timeFormat.format(Date(e.atMs))).append(' ')
                    .append(e.line).append('\n')
            }
        }
        return sb.toString().trimEnd()
    }

    companion object {
        const val DEFAULT_CAPACITY = 10
    }
}
