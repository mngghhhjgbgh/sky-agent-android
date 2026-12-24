package com.skyagent.app.tools

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.8-test (code 61): 바지인·수동 정지 시 진행 중인 도구 작업 취소 정책 단위 테스트.
 */
class ToolCancelPolicyTest {

    @Test
    fun batchAndWaitToolsAreCancelledOnBargeIn() {
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("execute_actions"))
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("execute_action_batch"))
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("wait"))
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("wait_for_text"))
        // 별칭·대문자도 정규화해서 같게 본다.
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn(" EXECUTE_ACTIONS "))
        // v1.2.8-test (code 62): 드로잉 캔버스 앱에서 dispatchGesture 로 긋는 중이면 남은 획을 즉시 취소
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("draw_path"))
        assertTrue(ToolCancelPolicy.shouldCancelOnBargeIn("draw_shape"))
    }

    @Test
    fun singleAtomicGesturesAreNotCancelled() {
        for (tool in listOf("tap", "tap_id", "tap_text", "click_text", "swipe", "scroll", "input_text", "open_app", "press_back")) {
            assertFalse("$tool must finish atomically", ToolCancelPolicy.shouldCancelOnBargeIn(tool))
        }
    }

    @Test
    fun onlyBatchToolsGetStepProgressLabel() {
        assertTrue(ToolCancelPolicy.isBatch("execute_actions"))
        assertTrue(ToolCancelPolicy.isBatch("execute_action_batch"))
        assertFalse(ToolCancelPolicy.isBatch("tap"))
        assertFalse(ToolCancelPolicy.isBatch("wait"))
    }
}
