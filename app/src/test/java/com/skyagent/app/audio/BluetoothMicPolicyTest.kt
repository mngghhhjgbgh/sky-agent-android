package com.skyagent.app.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.2.7-test (code 52): 블루투스 이어폰 마이크 자동 라우팅 정책 단위 테스트.
 *  - BLUETOOTH_CONNECT 미허용 → 아무것도 바꾸지 않고 폰 마이크 폴백("BT mic: permission denied")
 *  - BT 이어폰 연결 → 자동 활성화(API 31+ setCommunicationDevice / API 26~30 legacy SCO)
 *  - BLE Audio 헤드셋 > Bluetooth SCO > A2DP(→SCO 활성화) 우선순위
 *  - 해제·세션 종료 → clear/stop + MODE_NORMAL 원복
 *  - AudioRecord 입력 소스 순서(블루투스=VOICE_COMMUNICATION 1순위, 폰=VOICE_RECOGNITION 1순위)
 */
class BluetoothMicPolicyTest {

    private fun audio(
        ble: Boolean = false,
        sco: Boolean = false,
        a2dp: Boolean = false,
        granted: Boolean = true
    ) = BluetoothMicPolicy.ConnectedAudio(
        hasBleHeadset = ble,
        hasBluetoothSco = sco,
        hasBluetoothA2dp = a2dp,
        bluetoothConnectGranted = granted
    )

    @Test
    fun permissionDeniedFallsBackToPhoneMicWithoutTouchingAudio() {
        val plan = BluetoothMicPolicy.decide(33, audio(ble = true, sco = true, granted = false))
        assertEquals(BluetoothMicPolicy.Route.NONE, plan.route)
        assertTrue(plan.permissionDenied)
        assertFalse(plan.useCommunicationMode)
        assertFalse(plan.useSetCommunicationDevice)
        assertFalse(plan.useLegacyStartSco)
        assertTrue(plan.restoreToNormal)
        assertEquals("BT mic: permission denied", plan.statusLabel)
        assertEquals("BT mic: permission denied", BluetoothMicPolicy.describe(plan, applied = false))
    }

    @Test
    fun connectedBluetoothHeadsetAutoActivatesOnApi31() {
        val plan = BluetoothMicPolicy.decide(33, audio(sco = true))
        assertEquals(BluetoothMicPolicy.Route.BLUETOOTH_SCO, plan.route)
        assertFalse(plan.permissionDenied)
        assertTrue(plan.useCommunicationMode)
        assertTrue(plan.useSetCommunicationDevice)
        assertFalse(plan.useLegacyStartSco)
        assertFalse(plan.restoreToNormal)
        assertEquals("BT mic: SCO", plan.statusLabel)
        assertEquals("BT mic: SCO (on)", BluetoothMicPolicy.describe(plan, applied = true))
        assertEquals("BT mic: SCO (pending)", BluetoothMicPolicy.describe(plan, applied = false))
    }

    @Test
    fun legacyApiUsesStartBluetoothSco() {
        val plan = BluetoothMicPolicy.decide(30, audio(sco = true))
        assertEquals(BluetoothMicPolicy.Route.BLUETOOTH_SCO, plan.route)
        assertTrue(plan.useCommunicationMode)
        assertFalse(plan.useSetCommunicationDevice)
        assertTrue(plan.useLegacyStartSco)
        assertFalse(plan.restoreToNormal)
        // API 26(최소 지원)도 같다.
        assertTrue(BluetoothMicPolicy.decide(26, audio(sco = true)).useLegacyStartSco)
        // 경계: 30 → legacy, 31 → setCommunicationDevice.
        assertTrue(BluetoothMicPolicy.decide(30, audio(sco = true)).useLegacyStartSco)
        assertTrue(BluetoothMicPolicy.decide(31, audio(sco = true)).useSetCommunicationDevice)
    }

    @Test
    fun a2dpOnlyEarbudsActivateScoMicRoute() {
        val plan = BluetoothMicPolicy.decide(33, audio(a2dp = true))
        assertEquals(BluetoothMicPolicy.Route.BLUETOOTH_SCO, plan.route)
        assertTrue(plan.useCommunicationMode)
        assertTrue(plan.useSetCommunicationDevice)
        assertEquals("BT mic: SCO", plan.statusLabel)
    }

    @Test
    fun bleHeadsetHasPriorityOverScoAndA2dp() {
        val plan = BluetoothMicPolicy.decide(33, audio(ble = true, sco = true, a2dp = true))
        assertEquals(BluetoothMicPolicy.Route.BLE_HEADSET, plan.route)
        assertTrue(plan.useCommunicationMode)
        assertEquals("BT mic: BLE headset", plan.statusLabel)
        assertEquals(BluetoothMicPolicy.Route.BLE_HEADSET, BluetoothMicPolicy.priority(true, true, true))
        assertEquals(BluetoothMicPolicy.Route.BLUETOOTH_SCO, BluetoothMicPolicy.priority(false, true, true))
        assertEquals(BluetoothMicPolicy.Route.BLUETOOTH_SCO, BluetoothMicPolicy.priority(false, false, true))
        assertEquals(BluetoothMicPolicy.Route.NONE, BluetoothMicPolicy.priority(false, false, false))
    }

    @Test
    fun noBluetoothHeadsetRestoresPhoneMic() {
        val plan = BluetoothMicPolicy.decide(33, audio())
        assertEquals(BluetoothMicPolicy.Route.NONE, plan.route)
        assertFalse(plan.permissionDenied)
        assertFalse(plan.useCommunicationMode)
        assertTrue(plan.restoreToNormal)
        assertEquals("BT mic: phone mic", plan.statusLabel)
    }

    @Test
    fun disconnectingEarbudsRestoresToNormal() {
        // 세션 중 이어폰 연결 → 라우팅, 해제 → 원복 플래그.
        val connected = BluetoothMicPolicy.decide(33, audio(sco = true))
        assertFalse(connected.restoreToNormal)
        assertTrue(connected.useCommunicationMode)
        val disconnected = BluetoothMicPolicy.decide(33, audio())
        assertEquals(BluetoothMicPolicy.Route.NONE, disconnected.route)
        assertTrue(disconnected.restoreToNormal)
        assertFalse(disconnected.useCommunicationMode)
        // 권한이 도중에 회수돼도 원복 + 폰 마이크 폴백.
        val revoked = BluetoothMicPolicy.decide(33, audio(sco = true, granted = false))
        assertTrue(revoked.restoreToNormal)
        assertEquals("BT mic: permission denied", revoked.statusLabel)
    }

    @Test
    fun sessionStopAlwaysRestoresAllRouting() {
        val stop = BluetoothMicPolicy.stopPlan()
        assertEquals(BluetoothMicPolicy.Route.NONE, stop.route)
        assertTrue(stop.restoreToNormal)
        assertFalse(stop.useCommunicationMode)
        assertFalse(stop.useSetCommunicationDevice)
        assertFalse(stop.useLegacyStartSco)
        assertEquals("BT mic: off", stop.statusLabel)
    }

    @Test
    fun phoneMicSourceOrderPrefersVoiceRecognition() {
        val order = AudioSourcePolicy.order(bluetoothMic = false)
        assertEquals(AudioSourcePolicy.Source.VOICE_RECOGNITION, order.first())
        assertEquals(AudioSourcePolicy.Source.MIC, order[1])
        assertFalse("UNPROCESSED must not be first on phone mic", order.first() == AudioSourcePolicy.Source.UNPROCESSED)
        assertTrue(order.contains(AudioSourcePolicy.Source.DEFAULT))
    }

    @Test
    fun bluetoothMicSourceOrderPrefersVoiceCommunication() {
        val order = AudioSourcePolicy.order(bluetoothMic = true)
        assertEquals(AudioSourcePolicy.Source.VOICE_COMMUNICATION, order.first())
        assertEquals(AudioSourcePolicy.Source.VOICE_RECOGNITION, order[1])
        assertTrue(order.contains(AudioSourcePolicy.Source.UNPROCESSED))
        assertTrue(order.contains(AudioSourcePolicy.Source.DEFAULT))
    }
}
