package com.skyagent.app.tools

import org.json.JSONArray

/**
 * v1.2.9-test (code 66): ui_elements JSON 배열을 [PostActionVerification.Snapshot] 으로 변환한다.
 * 값은 도구 응답과 같은 필드(text·desc·res_id·zone·checked·selected·editable·focused·scrollable·rect·center)에서 읽는다.
 */
object VerificationSnapshots {

    fun fromUiElements(
        elements: JSONArray?,
        foregroundPackage: String,
        foregroundApp: String,
        capturedAtMs: Long = 0L
    ): PostActionVerification.Snapshot {
        val list = ArrayList<PostActionVerification.Element>()
        var focusedText = ""
        if (elements != null) {
            for (i in 0 until elements.length()) {
                val o = elements.optJSONObject(i) ?: continue
                val focused = o.optBoolean("focused", false)
                val editable = o.optBoolean("editable", false)
                val text = o.optString("text", "")
                val rectArr = o.optJSONArray("rect")
                val rect = ArrayList<Int>(4)
                if (rectArr != null) {
                    for (j in 0 until minOf(4, rectArr.length())) rect.add(rectArr.optInt(j, 0))
                }
                val center = o.optJSONArray("center")
                if (focused && editable && text.isNotEmpty()) {
                    focusedText = if (focusedText.isEmpty()) text else "$focusedText $text"
                }
                list.add(
                    PostActionVerification.Element(
                        text = text,
                        desc = o.optString("desc", ""),
                        hint = o.optString("hint", ""),
                        state = o.optString("state", ""),
                        resId = o.optString("res_id", ""),
                        zone = o.optString("zone", ""),
                        checked = o.optBoolean("checked", false),
                        selected = o.optBoolean("selected", false),
                        editable = editable,
                        focused = focused,
                        scrollable = o.optBoolean("scrollable", false),
                        rect = rect,
                        cx = center?.optInt(0, 0) ?: 0,
                        cy = center?.optInt(1, 0) ?: 0,
                        className = o.optString("class", "")
                    )
                )
            }
        }
        return PostActionVerification.Snapshot(
            foregroundPackage = foregroundPackage,
            foregroundApp = foregroundApp,
            elements = list,
            focusedInputText = focusedText,
            capturedAtMs = capturedAtMs
        )
    }
}
