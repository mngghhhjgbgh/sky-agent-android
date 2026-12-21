package com.skyagent.app.guard

import android.content.Context
import android.util.Log
import com.skyagent.app.AgentState
import com.skyagent.app.i18n.L
import com.skyagent.app.service.SkyForegroundService
import com.skyagent.app.settings.SecureSettings

/**
 * v1.2.0: 안전 가드레일 정책.
 *  - 기본 보호 패키지(은행·카드·간편결제·인증 앱) 목록 + 설정에서 추가/해제한 목록
 *  - 위험 동작 키워드 휴리스틱 (결제·송금·주문·삭제·전송·탈퇴·로그인 등)
 *  - SecureSettings 값을 캐시해 0.7초 주기 화면 캡처·접근성 이벤트에서도 부담 없이 확인한다.
 */
data class ProtectedApp(
    val pkg: String,
    val labelKo: String,
    val labelEn: String
) {
    /** 현재 앱 표시 언어에 맞는 앱 이름 */
    fun label(): String = L.t(labelKo, labelEn)
}

object GuardrailPolicy {

    private const val TAG = "SkyGuardrailPolicy"

    /**
     * 기본 보호 패키지 — 주요 은행·카드·간편결제·본인인증·인증기 앱.
     * (패키지명은 각 사의 결제 연동 문서·Play 스토어 기준. 설정에서 개별 해제하거나
     *  다른 패키지를 추가로 보호 목록에 넣을 수 있다.)
     */
    val DEFAULT_PROTECTED_APPS: List<ProtectedApp> = listOf(
        // 은행
        ProtectedApp("com.kbstar.kbbank", "KB스타뱅킹", "KB Star Banking"),
        ProtectedApp("com.shinhan.sbanking", "신한 SOL뱅크", "Shinhan SOL Bank"),
        ProtectedApp("com.shinhan.smartcaremgr", "신한 슈퍼SOL", "Shinhan Super SOL"),
        ProtectedApp("com.wooribank.smart.npib", "우리WON뱅킹", "Woori WON Banking"),
        ProtectedApp("com.hanabank.oqf", "하나원큐", "Hana OneQ"),
        ProtectedApp("com.hanabank.ebk.hanabanking", "하나은행", "Hana Bank"),
        ProtectedApp("com.nonghyup.nhallonebank", "NH올원뱅크", "NH All One Bank"),
        ProtectedApp("com.kakaobank.channel", "카카오뱅크", "KakaoBank"),
        ProtectedApp("viva.republica.toss", "토스", "Toss"),
        ProtectedApp("com.kbankwith.smartbank", "케이뱅크", "K bank"),
        // 카드·간편결제
        ProtectedApp("com.kbcard.cxh.appcard", "KB Pay", "KB Pay"),
        ProtectedApp("com.shcard.smartpay", "신한 SOL페이", "Shinhan SOL Pay"),
        ProtectedApp("com.shinhancard.smartshinhan", "신한카드", "Shinhan Card"),
        ProtectedApp("com.hyundaicard.appcard", "현대카드", "Hyundai Card"),
        ProtectedApp("com.wooricard.smartapp", "우리WON카드", "Woori WON Card"),
        ProtectedApp("com.wooricard.wpay", "우리페이", "Woori Pay"),
        ProtectedApp("com.hanaskcard.paycla", "하나Pay", "Hana Pay"),
        ProtectedApp("nh.smart.nhallonepay", "NH Pay", "NH Pay"),
        ProtectedApp("com.lcacApp", "디지로카(롯데카드)", "LOCA (Lotte Card)"),
        ProtectedApp("com.lottemembers.android", "L.POINT with L.PAY", "L.POINT with L.PAY"),
        ProtectedApp("kr.co.samsungcard.mpocket", "삼성 앱카드", "Samsung Card"),
        ProtectedApp("net.ib.android.smcard", "삼성 monimo", "Samsung monimo"),
        ProtectedApp("kvp.jjy.MispAndroid320", "ISP/페이북", "ISP / Paybook"),
        ProtectedApp("com.kftc.bankpay.android", "뱅크페이", "BankPay"),
        ProtectedApp("com.nhnent.payapp", "PAYCO", "PAYCO"),
        ProtectedApp("com.ssg.serviceapp.android.egiftcertificate", "SSGPAY", "SSGPAY"),
        ProtectedApp("com.samsung.android.spay", "삼성 월렛", "Samsung Wallet"),
        ProtectedApp("com.samsung.android.spaylite", "삼성 월렛(미니)", "Samsung Wallet (mini)"),
        ProtectedApp("com.google.android.apps.walletnfcrel", "Google 지갑", "Google Wallet"),
        // 본인인증·인증기
        ProtectedApp("com.sktelecom.tauth", "PASS (SKT)", "PASS (SKT)"),
        ProtectedApp("com.kt.ktauth", "PASS (KT)", "PASS (KT)"),
        ProtectedApp("com.lguplus.smartotp", "PASS (LG U+)", "PASS (LG U+)"),
        ProtectedApp("com.google.android.apps.authenticator2", "Google Authenticator", "Google Authenticator"),
        ProtectedApp("com.azure.authenticator", "Microsoft Authenticator", "Microsoft Authenticator"),
        ProtectedApp("com.ahnlab.v3mobileplus", "V3 Mobile Plus", "V3 Mobile Plus"),
        ProtectedApp("com.TouchEn.mVaccine.webs", "TouchEn mVaccine", "TouchEn mVaccine"),
        ProtectedApp("kr.co.shiftworks.vguardweb", "VGuard", "VGuard")
    )

    @Volatile
    private var loaded = false

    @Volatile
    private var cachedGuardrailsOn = true

    @Volatile
    private var cachedSensitiveOn = true

    @Volatile
    private var cachedEffective: Set<String> = DEFAULT_PROTECTED_APPS.map { it.pkg }.toSet()

    /** SecureSettings 에서 가드레일 설정을 다시 읽어 캐시한다. 설정 변경·세션 시작·서비스 연결 시 호출. */
    fun reload(context: Context) {
        try {
            val appContext = context.applicationContext
            val s = SecureSettings(appContext)
            val guard = s.guardrailsEnabled
            val sensitive = s.sensitiveAppGuardEnabled
            val disabled = splitPackages(s.sensitiveAppsDisabled).toSet()
            val extra = splitPackages(s.sensitiveAppsExtra)
            val effective = LinkedHashSet<String>()
            for (app in DEFAULT_PROTECTED_APPS) {
                if (app.pkg !in disabled) effective.add(app.pkg)
            }
            for (pkg in extra) effective.add(pkg)
            cachedGuardrailsOn = guard
            cachedSensitiveOn = sensitive
            cachedEffective = effective
            loaded = true
        } catch (t: Throwable) {
            // 설정을 읽지 못해도 안전한 기본값(전체 보호)을 유지한다.
            Log.w(TAG, "reload failed — keeping safe defaults", t)
            loaded = true
        }
    }

    fun ensureLoaded(context: Context) {
        if (!loaded) reload(context)
    }

    /** 안전 가드레일 전체 토글 */
    fun guardrailsEnabled(context: Context): Boolean {
        ensureLoaded(context)
        return cachedGuardrailsOn
    }

    /** 민감 앱(금융·인증·결제) 보호 토글 */
    fun sensitiveAppGuardEnabled(context: Context): Boolean {
        ensureLoaded(context)
        return cachedSensitiveOn
    }

    fun effectiveSensitivePackages(context: Context): Set<String> {
        ensureLoaded(context)
        return cachedEffective
    }

    fun isSensitivePackage(pkg: String, context: Context): Boolean {
        val p = pkg.trim()
        if (p.isEmpty()) return false
        return effectiveSensitivePackages(context).contains(p)
    }

    /** 패키지의 표시 이름 — 기본 목록이면 다국어 이름, 아니면 설치된 앱 라벨, 그것도 없으면 패키지명. */
    fun sensitiveLabel(context: Context, pkg: String): String {
        val def = DEFAULT_PROTECTED_APPS.firstOrNull { it.pkg == pkg }
        if (def != null) return def.label()
        return try {
            val pm = context.packageManager
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
        } catch (_: Throwable) {
            pkg
        }
    }

    /** open_app(app_name) 으로 보호 대상 앱을 열려는지 — 앱 이름/라벨로 보호 패키지를 찾는다. */
    fun sensitivePackageForAppName(context: Context, appName: String): String? {
        val q = appName.trim().lowercase()
        if (q.isEmpty()) return null
        val effective = effectiveSensitivePackages(context)
        for (app in DEFAULT_PROTECTED_APPS) {
            if (app.pkg !in effective) continue
            val ko = app.labelKo.lowercase()
            val en = app.labelEn.lowercase()
            if (q == ko || q == en) return app.pkg
            if (ko.length >= 2 && (ko.contains(q) || q.contains(ko))) return app.pkg
            if (en.length >= 2 && (en.contains(q) || q.contains(en))) return app.pkg
        }
        // 사용자가 추가한 패키지는 설치된 앱 라벨로도 비교한다.
        val pm = context.packageManager
        for (pkg in effective) {
            if (DEFAULT_PROTECTED_APPS.any { it.pkg == pkg }) continue
            try {
                val label = pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().lowercase()
                if (label.isNotEmpty() && (label == q || (label.length >= 2 && (label.contains(q) || q.contains(label))))) {
                    return pkg
                }
            } catch (_: Throwable) {
            }
        }
        return null
    }

    fun splitPackages(raw: String): List<String> =
        raw.split(',', '，', ';', '\n', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    fun joinPackages(list: Collection<String>): String =
        list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

    // ---------------------------------------------------------------- 위험 동작 키워드 휴리스틱

    private val KO_RISK_KEYWORDS = listOf(
        "결제", "송금", "이체", "전송", "보내기", "주문하기", "주문", "구매", "삭제", "영구 삭제", "영구삭제",
        "탈퇴", "회원탈퇴", "계정 삭제", "로그인", "출금", "충전하기", "환전", "환불", "승인하기", "결제수단"
    )

    private val EN_RISK_REGEX = Regex(
        "(?i)(?:^|[^a-z])(pay|payment|checkout|purchase|buy|order|place order|order now|transfer|send|send money|" +
            "delete|erase|remove|permanently delete|withdraw|log ?in|login|sign ?in|deactivate|close account)(?:[^a-z]|$)"
    )

    /**
     * 글자/설명에서 고위험 동작 키워드를 찾는다. 없으면 null.
     * 한국어는 부분 일치(조사·어미 대응), 영어는 단어 경계 기준으로 판별한다.
     */
    fun matchRiskKeyword(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return null
        val lower = t.lowercase()
        val compact = lower.replace(Regex("\\s+"), "")
        for (k in KO_RISK_KEYWORDS) {
            val kc = k.replace(" ", "")
            if (lower.contains(k) || compact.contains(kc)) return k
        }
        val m = EN_RISK_REGEX.find(t)
        if (m != null) return m.groupValues[1]
        return null
    }
}

/**
 * v1.2.0: 지금 이 순간의 가드레일 상태(비밀번호 화면·민감 앱·확인 대기)를 한 곳에서 갱신한다.
 * 접근성 서비스(판정) · 도구 실행기(차단/승인 대기) · 포그라운드 서비스(캡처 정지·배지)가 함께 쓴다.
 */
object GuardrailRuntime {

    /** 판정 결과(비밀번호/민감 앱)를 반영한다. 상태가 바뀌었으면 true. */
    fun setEvalResult(passwordProtected: Boolean, sensitivePackage: String, sensitiveLabel: String): Boolean {
        val cur = AgentState.guardStatus.value
        if (cur.passwordProtected == passwordProtected &&
            cur.sensitivePackage == sensitivePackage &&
            cur.sensitiveAppLabel == sensitiveLabel
        ) return false
        AgentState.guardStatus.value = cur.copy(
            passwordProtected = passwordProtected,
            sensitivePackage = sensitivePackage,
            sensitiveAppLabel = sensitiveLabel
        )
        notifyService()
        return true
    }

    /** 확인 카드 대기 상태를 반영한다. */
    fun setConfirmPending(pending: Boolean, reason: String = ""): Boolean {
        val cur = AgentState.guardStatus.value
        val cleanReason = if (pending) reason else ""
        if (cur.confirmPending == pending && cur.confirmReason == cleanReason) return false
        AgentState.guardStatus.value = cur.copy(confirmPending = pending, confirmReason = cleanReason)
        notifyService()
        return true
    }

    /** 세션 종료 등에서 모든 보호/대기 상태를 초기화한다. */
    fun clear() {
        val cur = AgentState.guardStatus.value
        val next = cur.copy(
            passwordProtected = false,
            sensitivePackage = "",
            sensitiveAppLabel = "",
            confirmPending = false,
            confirmReason = ""
        )
        if (next == cur) return
        AgentState.guardStatus.value = next
        notifyService()
    }

    /** 화면 캡처·자동 조작을 멈춰야 하는 상태인지 (비밀번호 입력창 또는 민감 앱) */
    val isBlocked: Boolean
        get() = AgentState.guardStatus.value.blocked

    /** 사용자 확인 카드를 기다리는 중인지 (이 동안 AI 제스처를 막는다) */
    val isConfirmPending: Boolean
        get() = AgentState.guardStatus.value.confirmPending

    private fun notifyService() {
        try {
            SkyForegroundService.instance?.onGuardStatusChanged()
        } catch (_: Throwable) {
        }
    }
}
