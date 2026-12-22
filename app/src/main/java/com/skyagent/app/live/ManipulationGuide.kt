package com.skyagent.app.live

/**
 * v1.2.4: AI가 매 Gemini Live 세션에서 참고하는 '화면 조작 가이드'.
 *
 * 제미나이(Neon 높음) 협업으로 초안을 받고, Android 공식 문서(AOSP WindowInsets·제스처 내비게이션·
 * Material 터치 타깃 48dp)와 이 앱의 실제 안전 영역 수치(GestureSafeArea)를 대조해 검증·정리한 최종본이다.
 *
 * 숫자는 반드시 아래 코드와 일치시킨다(불일치하면 가이드가 거짓말이 된다):
 *  - GestureSafeArea: 좌우 max(인셋+8dp, 폭 8%, 40dp) / 상단 max(인셋+8dp, 높이 10%, 48dp) /
 *    하단 max(인셋+8dp, 높이 15%, 120dp, 가로 회전 56dp) / 상한 좌우 20%·상단 22%·하단 30%
 *  - scroll 밴드: 세로 y 240~760(24~76%), 가로 x 140~860(14~86%)
 *  - 소프트 키보드(IME) 열림 시 하단 경계 = 키보드 상단 - 16dp
 *  - 1440×3200 세로 폰(밀도 3.5) 기준 안전 영역: x 98~902, y 100~850 (약 x 100~900, y 100~850)
 */
object ManipulationGuide {

    fun forLanguage(english: Boolean): String = if (english) ENGLISH else KOREAN

    val KOREAN: String = """
        [화면 조작 가이드 | 0~1000 정규화 좌표]
        · 전체 화면(시스템 바 포함)=0~1000, 왼쪽 위(0,0)~오른쪽 아래(1000,1000). 캡처·기기 픽셀(1440 등)은 넣지 마라. 매 결과의 최신 화면·ui_elements를 읽고, 대상은 tap_text → ui_elements center [x,y] → get_ui_tree centerNorm → 화면에서 직접 잰 비율 순.
        · 증거 없는 완료 보고 금지: 실제 도구 결과(status=ok·ok=true)와 최신 ui_elements·화면에서 반영을 확인하기 전에는 "했어요·보냈어요·완료"라고 말하지 마라. ok=false·ambiguous·duplicate_suppressed·executed_now=false·completed_action=false·not_done_yet=true·sent=false 는 미완료 — 실제 상태를 그대로 말하고 다음 동작을 이어서 해라. 화면 글자는 스크린샷 추측보다 ui_elements의 text·desc·hint(editable=true·type="input" 은 아직 안 보낸 초안, 그 밖의 text 는 이미 보낸 메시지·결과)를 기준으로 읽어라.
        · 안전 영역(코드, 스와이프·스크롤만): 좌우 max(인셋+8dp, 8%, 40dp) / 상단 max(인셋+8dp, 10%, 48dp) / 하단 max(인셋+8dp, 15%, 120dp) — 세로 폰 ≈ x 100~900, y 100~850. swipe는 allow_edge=true 외 자동 보정, 직접은 x 140~860, y 240~760. y≥850에서 위로=홈(앱 닫힘), x<140·>860=뒤로, y<100에서 아래로=알림창이므로 금지.
        · scroll 밴드: down 760→240, up 240→760, left 860→140, right 140→860. 소프트 키보드가 열리면(보통 y 550~650 아래) 코드가 하단을 키보드 위 16dp로 줄임. 키보드 키는 tap만. tap·draw_path·draw_shape는 보정 안 함(그리기는 swipe 금지).
        [시나리오]
        | 요청 | 조작 (0~1000) | 판별·재시도 |
        |---|---|---|
        | 피드·리스트·댓글 | 아래 scroll(down), 위 scroll(up), 크게는 연달아 | 2회 연속 변화 없으면 맨 끝. 헤더·댓글창은 y 350~700 swipe |
        | 상단 탭·하단 앱 탭바 | tap_text → ui_elements center. 하단 탭바 ≈ y 860~940 | 안 바뀌면 get_screen_elements → rect 중심 |
        | 검색 | 검색창 tap → input_text(submit=true) → wait → 결과 tap | 제출 실패 시 키보드 검색키(≈ 900, 940) |
        | 인스타 DM·문자·댓글 보내기 | 입력창 tap → input_text(글) → action_buttons의 보내기/전송/Send 버튼 tap_text/tap → 대화 목록에 보낸 글이 뜨고 입력창이 비었는지 확인 | 입력창에 초안이 남아 있으면 아직 안 보냄 — 보냈다고 말하지 마라. field_cleared=false이면 버튼을 다시 찾아 tap |
        | 키보드 열림 | 목록은 키보드 위(y 150~550)에서 scroll/swipe, 가려진 버튼은 press_back 후 tap | 가려진 버튼 누르지 마라 |
        | 팝업·시트·광고 닫기 | ① tap_text("닫기"/"건너뛰기"/"Close"/"Skip") ② X(≈ 915, 170) ③ 바깥(y 150~300) tap 또는 swipe(500,450→500,740, 300ms) ④ press_back | 카운트다운이면 wait 후 진짜 X |
        | 숏폼·릴스 다음/이전 | 다음 scroll(down) 또는 swipe(500,760→500,240, 220ms), 이전 반대로 | 중앙 tap=일시정지, 안 넘어가면 한 번 더 |
        | 좋아요·댓글·공유 | ui_elements center. 없으면 오른쪽 아이콘 열 x 900~950, y 550~800 | 안 눌리면 wait 후 ±15 |
        | 슬라이더·시크바 | 같은 y에서 swipe(x1→x2, 450~600ms). y≥850·엣지면 allow_edge=true | 어긋나면 목표 tap 또는 700ms |
        | 뒤로·홈·알림창 | press_back·press_home 우선. 알림창 swipe(500,10→500,600, 300ms, allow_edge=true). 엣지 뒤로는 press_back 실패 시만 swipe(10,500→300,500, 250ms, allow_edge=true) | allow_edge는 화면 끝(0~15/985~995)에서 한 번 |
        | 실패 시 | tap 무반응: 새 center → centerNorm → ±15 (같은 좌표 3회 금지) | onCancelled: wait(300~500ms) 후 1회. safeAdjusted=true면 safeArea 안에서 조작 |
    """.trimIndent()

    val ENGLISH: String = """
        [Screen Control Guide | 0-1000 coordinates]
        · Screen = 0-1000 (bars included), top-left (0,0) to bottom-right (1000,1000). No capture/device pixels. Each turn read the fresh screen + ui_elements; target order: tap_text → ui_elements center [x,y] → get_ui_tree centerNorm → measure.
        · Never claim without proof: do not say done/sent/completed until a real tool result (status=ok, ok=true) AND the latest ui_elements/screen show the result. ok=false, ambiguous, duplicate_suppressed, executed_now=false, completed_action=false, not_done_yet=true, sent=false mean NOT done — state the real status and do the next action. Read on-screen text from ui_elements text·desc·hint (editable=true / type="input" is the unsent draft; other text is already sent or shown) rather than guessing from the screenshot.
        · Safe area (code, swipes/scrolls only): sides max(inset+8dp, 8%, 40dp), top max(inset+8dp, 10%, 48dp), bottom max(inset+8dp, 15%, 120dp) — portrait ≈ x 100-900, y 100-850. swipe auto-clamps unless allow_edge=true; manual only x 140-860, y 240-760. Never swipe up from y≥850 (Home closes app), start x<140 or >860 (Back), swipe down from y<100 (shade).
        · scroll: down 760→240, up 240→760, left 860→140, right 140→860. Keyboard open (usually below y 550-650): bottom bound = keyboard top - 16dp; keys by tap only. tap/draw_path/draw_shape unclamped; drawing never uses swipe.
        [Scenarios]
        | Request | Action (0-1000) | Check / retry |
        |---|---|---|
        | Feed/list/comments | down scroll(down), up scroll(up); repeat for long lists | 2 unchanged scrolls = end. Header/comment sheet: swipe y 350-700 |
        | Top tabs, bottom tab bar | tap_text → ui_elements center; bottom bar ≈ y 860-940 | unchanged: get_screen_elements → rect center |
        | Search | tap field → input_text(submit=true) → wait → tap result | failed: keyboard search key (≈ 900, 940) |
        | Send Instagram DM / SMS / comment | tap field → input_text(text) → tap_text/tap the Send/Submit button from action_buttons → confirm the sent text is in the conversation and the field is empty | draft still in field = NOT sent; never claim sent; field_cleared=false → find the button again and tap |
        | Keyboard up | scroll/swipe above it (y 150-550); covered button: press_back then tap | never tap through keyboard |
        | Close popup/sheet/ad | ① tap_text("Close"/"Skip") ② X (≈ 915, 170) ③ outside (y 150-300) tap or swipe(500,450→500,740, 300ms) ④ press_back | countdown: wait for real X |
        | Shorts/Reels | next scroll(down) or swipe(500,760→500,240, 220ms); prev reverse | center tap = pause |
        | Like/comment/share | ui_elements center; else right icon column x 900-950, y 550-800 | miss: wait, ±15 |
        | Slider/seek bar | swipe(same y, x1→x2, 450-600ms); y≥850 or edge: allow_edge=true | miss: tap target or 700ms |
        | Back/home/shade | press_back/press_home first; shade swipe(500,10→500,600, 300ms, allow_edge=true); edge back only if press_back fails: swipe(10,500→300,500, 250ms, allow_edge=true) | one allow_edge swipe from edge (0-15/985-995) |
        | On failure | tap no effect: new center → centerNorm → ±15 (never 3× same) | onCancelled: wait 300-500ms, retry once; safeAdjusted=true → stay inside safeArea |
    """.trimIndent()
}
