package org.mogee.phoneagent

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** 화면 요소를 AI 가 읽기 좋은 목록으로. 글자·설명이 있거나 누를 수 있는 것만 */
object Tree {
    private const val MAX = 400
    private const val MAX_VISIT = 4000
    private const val BUDGET_MS = 6000L

    /** 결과 + 잘렸는지. 웹 화면은 노드가 수천 개라 방문 수·시간에 상한을 둔다(크롬에서 30초 넘게 걸림, 12/5 실측) */
    fun dump(root: AccessibilityNodeInfo, screenW: Int, screenH: Int): Pair<JSONArray, Boolean> {
        val out = JSONArray()
        val screen = Rect(0, 0, screenW, screenH)
        val deadline = System.currentTimeMillis() + BUDGET_MS
        var visited = 0
        var cut = false
        fun walk(n: AccessibilityNodeInfo?, depth: Int) {
            if (n == null || depth > 60) return
            if (out.length() >= MAX || ++visited > MAX_VISIT || System.currentTimeMillis() > deadline) { cut = true; return }
            if (!n.isVisibleToUser) return
            val r = Rect().also { n.getBoundsInScreen(it) }
            if (!Rect.intersects(r, screen)) return   // 화면 밖 가지는 통째로 건너뜀
            val text = when {
                n.isPassword -> "••••"
                n.isShowingHintText -> ""
                else -> n.text?.toString().orEmpty()
            }
            val label = n.contentDescription?.toString().orEmpty()
            val hint = n.hintText?.toString().orEmpty()
            val useful = text.isNotBlank() || label.isNotBlank() || n.isClickable || n.isEditable || n.isScrollable || n.isCheckable
            if (useful && r.width() > 0 && r.height() > 0 && Rect.intersects(r, screen)) {
                val o = JSONObject()
                    .put("type", n.className?.toString()?.substringAfterLast('.') ?: "")
                    .put("x", r.centerX()).put("y", r.centerY())
                    .put("rect", JSONArray(listOf(r.left, r.top, r.right, r.bottom)))
                if (text.isNotBlank()) o.put("text", text.take(300))
                if (label.isNotBlank()) o.put("label", label.take(300))
                if (hint.isNotBlank() && text.isBlank()) o.put("hint", hint.take(100))
                n.viewIdResourceName?.let { o.put("id", it.substringAfter(":id/")) }
                if (n.isClickable || n.isLongClickable) o.put("clickable", true)
                if (n.isEditable) o.put("editable", true)
                if (n.isScrollable) o.put("scrollable", true)
                if (n.isCheckable) o.put("checked", n.isChecked)
                if (n.isFocused) o.put("focused", true)
                if (n.isSelected) o.put("selected", true)
                if (!n.isEnabled) o.put("enabled", false)
                out.put(o)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1)
        }
        walk(root, 0)
        return out to cut
    }

    /** 지금 포커스된 입력칸(없으면 화면에서 포커스 가진 편집칸) */
    fun focusedInput(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.let { if (it.isEditable) return it }
        fun find(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (n == null) return null
            if (n.isEditable && n.isFocused) return n
            for (i in 0 until n.childCount) find(n.getChild(i))?.let { return it }
            return null
        }
        return find(root)
    }

    private val ENTER = Regex("^(엔터|enter|검색|search|완료|done|이동|go|전송|send|보내기|확인|ok|다음|next|return|실행)$", RegexOption.IGNORE_CASE)

    /** 키보드 창에서 엔터 역할 키(이름이 검색·완료·이동·전송 등). 안드로이드 10 이하 엔터용 */
    fun findEnterKey(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var visited = 0
        fun find(n: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
            if (n == null || depth > 30 || ++visited > 1500) return null
            val name = (n.contentDescription ?: n.text)?.toString()?.trim().orEmpty()
            if (name.isNotEmpty() && ENTER.matches(name)) {
                val r = Rect().also { n.getBoundsInScreen(it) }
                if (r.width() > 0 && r.height() > 0) return n
            }
            for (i in 0 until n.childCount) find(n.getChild(i), depth + 1)?.let { return it }
            return null
        }
        return find(root, 0)
    }
}
