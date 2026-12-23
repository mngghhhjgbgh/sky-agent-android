package com.skyagent.app.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat

/**
 * v1.2.7-test (code 52): 블루투스 이어폰 마이크 자동 라우팅 Android 어댑터.
 *
 *  - [start] 되면 AudioDeviceCallback 을 등록하고 **즉시 한 번** 판정한다(세션 시작 시 자동).
 *  - 이어폰을 꽂거나 빼면 onAudioDevicesAdded/Removed → [refresh] 가 자동으로 다시 판정한다(설정 토글 없음).
 *  - 판정은 [BluetoothMicPolicy.decide] 에 맡기고, 이 클래스는 AudioManager 호출만 담당한다:
 *      · 라우팅: mode = MODE_IN_COMMUNICATION → API 31+ setCommunicationDevice(BLE > SCO 우선),
 *        실패·API 26~30 은 startBluetoothSco() + isBluetoothScoOn = true (실패 시 폰 마이크 폴백).
 *      · 원복: clearCommunicationDevice() / stopBluetoothSco() + isBluetoothScoOn=false + mode = MODE_NORMAL.
 *  - BLUETOOTH_CONNECT 미허용(API 31+)이면 아무것도 건드리지 않고 상태 라벨을
 *    "BT mic: permission denied" 로 둔다 — 앱은 계속 폰 마이크로 정상 동작한다.
 *  - [stop] 은 세션이 끝날 때 반드시 호출해 원상 복구한다.
 */
class BluetoothMicRouter(private val context: Context) {

    private val audioManager: AudioManager? = try {
        context.getSystemService(AudioManager::class.java)
    } catch (_: Throwable) {
        null
    }

    @Volatile
    private var started: Boolean = false

    @Volatile
    private var appliedRoute: BluetoothMicPolicy.Route = BluetoothMicPolicy.Route.NONE

    @Volatile
    private var lastNotifiedLabel: String = ""

    /** 현재 블루투스 헤드셋 마이크로 라우팅됐는가. */
    val isRouted: Boolean get() = appliedRoute != BluetoothMicPolicy.Route.NONE

    /** 진단 카드용 상태 라벨("BT mic: ..."). */
    @Volatile
    var statusLabel: String = BluetoothMicPolicy.STATUS_OFF
        private set

    /** 라우팅(또는 원복) 상태가 바뀔 때 서비스에 알린다(label, isRouted). */
    @Volatile
    var onRouteChanged: ((String, Boolean) -> Unit)? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refresh()
        }
    }

    /** 세션 시작 시 호출 — 콜백 등록 + 즉시 자동 판정. */
    @Synchronized
    fun start() {
        if (started) {
            refresh()
            return
        }
        started = true
        try {
            audioManager?.registerAudioDeviceCallback(deviceCallback, null)
        } catch (t: Throwable) {
            Log.w(TAG, "registerAudioDeviceCallback failed", t)
        }
        refresh()
    }

    /** 세션 종료 시 호출 — 콜백 해제 + 반드시 원상 복구. */
    @Synchronized
    fun stop() {
        started = false
        try {
            audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        } catch (_: Throwable) {
        }
        restoreAudio()
        appliedRoute = BluetoothMicPolicy.Route.NONE
        statusLabel = BluetoothMicPolicy.STATUS_OFF
        notifyIfChanged(force = true)
    }

    /** 오디오 기기 변화·권한 변화 시 자동 호출. */
    @Synchronized
    fun refresh() {
        if (!started) return
        val plan = BluetoothMicPolicy.decide(Build.VERSION.SDK_INT, connectedAudio())
        var applied = false
        if (plan.route == BluetoothMicPolicy.Route.NONE) {
            // 권한 없음·헤드셋 해제: 남아 있던 라우팅을 원상 복구한다.
            restoreAudio()
            appliedRoute = BluetoothMicPolicy.Route.NONE
        } else {
            applied = applyRoute(plan)
            appliedRoute = if (applied) plan.route else BluetoothMicPolicy.Route.NONE
        }
        statusLabel = BluetoothMicPolicy.describe(plan, applied)
        Log.i(TAG, "bt mic refresh: route=${plan.route.id} applied=$applied label=$statusLabel")
        notifyIfChanged()
    }

    private fun notifyIfChanged(force: Boolean = false) {
        val label = statusLabel
        if (!force && label == lastNotifiedLabel) return
        lastNotifiedLabel = label
        try {
            onRouteChanged?.invoke(label, isRouted)
        } catch (_: Throwable) {
        }
    }

    private fun connectedAudio(): BluetoothMicPolicy.ConnectedAudio {
        val am = audioManager
        if (am == null) {
            return BluetoothMicPolicy.ConnectedAudio(bluetoothConnectGranted = hasBluetoothConnectPermission())
        }
        var ble = false
        var sco = false
        var a2dp = false
        try {
            val devices = ArrayList<AudioDeviceInfo>()
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.let { devices.addAll(it) }
            am.getDevices(AudioManager.GET_DEVICES_INPUTS)?.let { devices.addAll(it) }
            for (d in devices) {
                val type = d.type
                if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    sco = true
                } else if (type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    a2dp = true
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    ble = true
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "getDevices failed", t)
        }
        return BluetoothMicPolicy.ConnectedAudio(
            hasBleHeadset = ble,
            hasBluetoothSco = sco,
            hasBluetoothA2dp = a2dp,
            bluetoothConnectGranted = hasBluetoothConnectPermission()
        )
    }

    private fun hasBluetoothConnectPermission(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        return try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    /** 통신 모드 + 통신 장치 설정. 성공하면 true. */
    private fun applyRoute(plan: BluetoothMicPolicy.Plan): Boolean {
        val am = audioManager ?: return false
        return try {
            if (plan.useCommunicationMode) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            if (plan.useSetCommunicationDevice && Build.VERSION.SDK_INT >= BluetoothMicPolicy.API_SET_COMMUNICATION_DEVICE) {
                val device = pickCommunicationDevice(am, plan.route)
                if (device != null && am.setCommunicationDevice(device)) {
                    Log.i(TAG, "communication device set: type=${device.type} route=${plan.route.id}")
                    return true
                }
                Log.i(TAG, "setCommunicationDevice unavailable — falling back to startBluetoothSco")
            }
            startLegacySco(am)
        } catch (t: Throwable) {
            Log.w(TAG, "applyRoute failed", t)
            false
        }
    }

    /** API 31+: getAvailableCommunicationDevices 에서 경로 우선순위대로 고른다. */
    private fun pickCommunicationDevice(
        am: AudioManager,
        route: BluetoothMicPolicy.Route
    ): AudioDeviceInfo? {
        val devices = try {
            am.availableCommunicationDevices ?: emptyList()
        } catch (_: Throwable) {
            emptyList()
        }
        val preferred = when (route) {
            BluetoothMicPolicy.Route.BLE_HEADSET -> intArrayOf(
                AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            )
            BluetoothMicPolicy.Route.BLUETOOTH_SCO -> intArrayOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET
            )
            else -> return null
        }
        for (type in preferred) {
            devices.firstOrNull { it.type == type }?.let { return it }
        }
        return null
    }

    @Suppress("DEPRECATION")
    private fun startLegacySco(am: AudioManager): Boolean {
        return try {
            am.startBluetoothSco()
            am.isBluetoothScoOn = true
            true
        } catch (t: Throwable) {
            Log.w(TAG, "startBluetoothSco failed", t)
            false
        }
    }

    /** 어떤 라우팅이든 폰 기본(내장 마이크·스피커, MODE_NORMAL)으로 되돌린다. */
    @Suppress("DEPRECATION")
    private fun restoreAudio() {
        val am = audioManager ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.clearCommunicationDevice()
        } catch (_: Throwable) {
        }
        try {
            if (am.isBluetoothScoOn) am.stopBluetoothSco()
        } catch (_: Throwable) {
        }
        try {
            am.isBluetoothScoOn = false
        } catch (_: Throwable) {
        }
        try {
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "SkyBtMic"
    }
}
