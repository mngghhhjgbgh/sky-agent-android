package com.skyagent.app.audio

/**
 * v1.2.7-test (code 52): 블루투스 이어폰 마이크 자동 라우팅 정책 — 순수 Kotlin(Android 의존성 없음).
 *
 * 사용자 지시: "그냥 블루투스 이어폰끼면 1번이 자동으로 적용되게해 설정으로 건드는게아니라"
 *  - 설정 토글 없이, 세션 시작 시와 오디오 기기 연결/해제(AudioDeviceCallback) 때마다 자동으로 판정한다.
 *  - 우선순위: BLE Audio 헤드셋(TYPE_BLE_HEADSET) → Bluetooth SCO(TYPE_BLUETOOTH_SCO) →
 *    A2DP 이어폰(TYPE_BLUETOOTH_A2DP)은 SCO 를 활성화해 마이크를 연다.
 *  - BLUETOOTH_CONNECT 권한이 없으면(API 31+) 아무것도 바꾸지 않고 폰 마이크로 안전하게 폴백하며
 *    상태 라벨을 "BT mic: permission denied" 로 남긴다.
 *  - 헤드셋이 해제되거나 세션이 끝나면 clearCommunicationDevice / stopBluetoothSco + MODE_NORMAL 로
 *    반드시 원상 복구한다(restoreToNormal=true).
 *
 * Android 어댑터는 [BluetoothMicRouter] 가 맡고, JVM 단위 테스트([BluetoothMicPolicyTest])가 이 정책을 검증한다.
 */
object BluetoothMicPolicy {

    enum class Route(val id: String) {
        /** 폰 내장 마이크(기본). */
        NONE("phone_mic"),
        /** BLE Audio 헤드셋 마이크. */
        BLE_HEADSET("ble_headset"),
        /** Bluetooth SCO(통신) 헤드셋 마이크. */
        BLUETOOTH_SCO("bluetooth_sco")
    }

    /** 현재 연결된 오디오 기기 요약(서비스가 AudioManager.getDevices 로 채운다). */
    data class ConnectedAudio(
        val hasBleHeadset: Boolean = false,
        val hasBluetoothSco: Boolean = false,
        val hasBluetoothA2dp: Boolean = false,
        val bluetoothConnectGranted: Boolean = true
    ) {
        val hasAnyBluetoothHeadset: Boolean get() = hasBleHeadset || hasBluetoothSco || hasBluetoothA2dp
    }

    /** 이번 상태에서 해야 할 일. */
    data class Plan(
        val route: Route,
        val permissionDenied: Boolean,
        /** AudioManager.mode = MODE_IN_COMMUNICATION 로 둘 것인가. */
        val useCommunicationMode: Boolean,
        /** API 31+ setCommunicationDevice(device) 사용. */
        val useSetCommunicationDevice: Boolean,
        /** API 26~30 startBluetoothSco() + isBluetoothScoOn = true 사용. */
        val useLegacyStartSco: Boolean,
        /** clearCommunicationDevice / stopBluetoothSco + MODE_NORMAL 로 원복할 것인가. */
        val restoreToNormal: Boolean,
        /** 진단 카드용 상태 라벨("BT mic: ..."). */
        val statusLabel: String
    )

    const val STATUS_OFF = "BT mic: off"
    const val STATUS_PHONE_MIC = "BT mic: phone mic"
    const val STATUS_PERMISSION_DENIED = "BT mic: permission denied"
    const val STATUS_BLE = "BT mic: BLE headset"
    const val STATUS_SCO = "BT mic: SCO"

    /** setCommunicationDevice 가 도입된 API 레벨. */
    const val API_SET_COMMUNICATION_DEVICE = 31

    /** 블루투스 이어폰 연결 상태에서 어떤 경로를 쓸지(우선순위: BLE > SCO > A2DP→SCO). */
    fun priority(hasBleHeadset: Boolean, hasBluetoothSco: Boolean, hasBluetoothA2dp: Boolean): Route = when {
        hasBleHeadset -> Route.BLE_HEADSET
        hasBluetoothSco || hasBluetoothA2dp -> Route.BLUETOOTH_SCO
        else -> Route.NONE
    }

    /**
     * 현재 API 레벨·연결 상태에서의 라우팅 계획.
     *  - 권한 없음 → NONE + permissionDenied (폰 마이크 폴백, 원복 플래그 true).
     *  - 헤드셋 없음 → NONE + restoreToNormal (혹시 남아 있던 라우팅을 원복).
     *  - 헤드셋 있음 → BLE/SCO + 통신 모드, API 31+ 는 setCommunicationDevice, 26~30 은 legacy SCO.
     */
    fun decide(apiLevel: Int, connected: ConnectedAudio): Plan {
        if (!connected.bluetoothConnectGranted) {
            return Plan(
                route = Route.NONE,
                permissionDenied = true,
                useCommunicationMode = false,
                useSetCommunicationDevice = false,
                useLegacyStartSco = false,
                restoreToNormal = true,
                statusLabel = STATUS_PERMISSION_DENIED
            )
        }
        val route = priority(connected.hasBleHeadset, connected.hasBluetoothSco, connected.hasBluetoothA2dp)
        if (route == Route.NONE) {
            return Plan(
                route = Route.NONE,
                permissionDenied = false,
                useCommunicationMode = false,
                useSetCommunicationDevice = false,
                useLegacyStartSco = false,
                restoreToNormal = true,
                statusLabel = STATUS_PHONE_MIC
            )
        }
        val api31 = apiLevel >= API_SET_COMMUNICATION_DEVICE
        return Plan(
            route = route,
            permissionDenied = false,
            useCommunicationMode = true,
            useSetCommunicationDevice = api31,
            useLegacyStartSco = !api31,
            restoreToNormal = false,
            statusLabel = if (route == Route.BLE_HEADSET) STATUS_BLE else STATUS_SCO
        )
    }

    /** 세션 종료 시 계획 — 어떤 경로로 라우팅됐든 블루투스 장치·SCO·모드를 모두 원복한다. */
    fun stopPlan(): Plan = Plan(
        route = Route.NONE,
        permissionDenied = false,
        useCommunicationMode = false,
        useSetCommunicationDevice = false,
        useLegacyStartSco = false,
        restoreToNormal = true,
        statusLabel = STATUS_OFF
    )

    /** 상태 라벨에 적용 여부를 붙인다. 예: "BT mic: SCO (on)" / "BT mic: SCO (pending)". */
    fun describe(plan: Plan, applied: Boolean): String = when {
        plan.route == Route.NONE -> plan.statusLabel
        applied -> plan.statusLabel + " (on)"
        else -> plan.statusLabel + " (pending)"
    }
}

/**
 * v1.2.7-test (code 52): AudioRecord 입력 소스 순서 정책 — 순수 Kotlin.
 *  - 블루투스 헤드셋 마이크 라우팅 중: VOICE_COMMUNICATION(통신 모드 마이크) 1순위 → VOICE_RECOGNITION → MIC → UNPROCESSED → DEFAULT.
 *  - 폰 내장 마이크: VOICE_RECOGNITION 1순위(삼성 기기에서 UNPROCESSED 로 열면 소리가 작게 잡히는 문제를 줄임)
 *    → MIC → UNPROCESSED → DEFAULT.
 */
object AudioSourcePolicy {

    enum class Source { VOICE_COMMUNICATION, VOICE_RECOGNITION, MIC, UNPROCESSED, DEFAULT }

    fun order(bluetoothMic: Boolean): List<Source> = if (bluetoothMic) {
        listOf(
            Source.VOICE_COMMUNICATION,
            Source.VOICE_RECOGNITION,
            Source.MIC,
            Source.UNPROCESSED,
            Source.DEFAULT
        )
    } else {
        listOf(
            Source.VOICE_RECOGNITION,
            Source.MIC,
            Source.UNPROCESSED,
            Source.DEFAULT
        )
    }
}
