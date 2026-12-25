package com.skyagent.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 69): 앱 열기(open_app) 인텐트 플래그 계약.
 *  - 기존 동작(NEW_TASK | RESET_TASK_IF_NEEDED)을 유지하고 FLAG_ACTIVITY_CLEAR_TASK 는 쓰지 않는다.
 *    CLEAR_TASK 는 백그라운드에 남아 있던 화면을 지우지만, 사용자가 작성 중인 메시지·화면 상태까지
 *    통째로 파괴해 오히려 피해가 크다(Gemini Round 2 P0-2). 직전 화면을 새 요청 대상으로 착각하지 않는 일은
 *    프롬프트 원칙과 already_foreground 단축이 맡는다.
 */
class AppLaunchFlagsCode69Test {

    @Test
    fun launchFlagsKeepResumeAndNeverClearTask() {
        val flags = AppLaunchMatcher.launchFlags()
        assertTrue(flags and AppLaunchMatcher.FLAG_NEW_TASK_BIT != 0)
        assertTrue(flags and AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT != 0)
        // FLAG_ACTIVITY_CLEAR_TASK (0x00008000) 는 포함하지 않는다
        assertTrue("CLEAR_TASK must not be set", flags and 0x00008000 == 0)
    }

    @Test
    fun flagBitsMatchAndroidConstants() {
        // android.content.Intent 의 공개 상수값과 같은지(플랫폼과 어긋나면 인텐트 플래그가 무시된다)
        assertEquals(0x10000000, AppLaunchMatcher.FLAG_NEW_TASK_BIT)
        assertEquals(0x00200000, AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT)
        assertEquals(
            AppLaunchMatcher.FLAG_NEW_TASK_BIT or AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT,
            AppLaunchMatcher.launchFlags()
        )
    }
}
