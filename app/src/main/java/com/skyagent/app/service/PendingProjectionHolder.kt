package com.skyagent.app.service

import android.content.Intent

/**
 * v1.1.3: MainActivity에서 화면 공유(MediaProjection) 동의를 받은 직후의 결과를 잠시 보관한다.
 *  - 아직 getMediaProjection()으로 한 번도 소비하지 않은 동의 결과만 담는다(Android 14+ 동의 토큰은 1회용).
 *  - 웨이크 워드(WakeWordService)로 에이전트를 바로 시작할 때 이 동의가 살아 있으면 화면 캡처까지 함께 시작한다.
 *  - 소비되면(또는 새 세션이 시작되면) 즉시 비운다.
 */
object PendingProjectionHolder {
    @Volatile
    var resultCode: Int = 0
        private set

    @Volatile
    var data: Intent? = null
        private set

    fun offer(resultCode: Int, data: Intent?) {
        if (resultCode != 0 && data != null) {
            this.resultCode = resultCode
            this.data = data
        }
    }

    fun peek(): Pair<Int, Intent>? {
        val d = data ?: return null
        val rc = resultCode
        if (rc == 0) return null
        return rc to d
    }

    fun clear() {
        resultCode = 0
        data = null
    }
}
