package com.skyagent.app.accessibility

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.9-test (code 69): 앱 열기(open_app)가 이전에 보던 화면(특정 채팅방 등)을 그대로 복원하지 않고
 * 앱의 시작 화면에서 새로 시작하도록 하는 플래그 계약.
 *  - FLAG_ACTIVITY_NEW_TASK | FLAG_ACTIVITY_RESET_TASK_IF_NEEDED | FLAG_ACTIVITY_CLEAR_TASK
 */
class AppLaunchFreshStartCode69Test {

    @Test
    fun freshLaunchFlagsClearPreviousTaskStack() {
        val flags = AppLaunchMatcher.freshLaunchFlags()
        assertTrue(flags and AppLaunchMatcher.FLAG_NEW_TASK_BIT != 0)
        assertTrue(flags and AppLaunchMatcher.FLAG_CLEAR_TASK_BIT != 0)
        assertTrue(flags and AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT != 0)
    }

    @Test
    fun flagBitsMatchAndroidConstants() {
        // android.content.Intent 의 공개 상수값과 같은지(플랫폼과 어긋나면 인텐트 플래그가 무시된다)
        assertEquals(0x10000000, AppLaunchMatcher.FLAG_NEW_TASK_BIT)
        assertEquals(0x00008000, AppLaunchMatcher.FLAG_CLEAR_TASK_BIT)
        assertEquals(0x00200000, AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT)
        assertEquals(
            AppLaunchMatcher.FLAG_NEW_TASK_BIT or AppLaunchMatcher.FLAG_CLEAR_TASK_BIT or AppLaunchMatcher.FLAG_RESET_TASK_IF_NEEDED_BIT,
            AppLaunchMatcher.freshLaunchFlags()
        )
    }
}
