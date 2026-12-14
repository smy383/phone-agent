package org.mogee.phoneagent

import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.accessibility.AccessibilityNodeInfo

/**
 * 업데이트 설치 뒤 뜨는 Google Play 프로텍트 '앱 검사 권장됨' 창 넘기기(0.6.1)
 * — SelfUpdate 가 해시·서명을 확인한 우리 APK 를 설치하는 60초 동안만, 우리 앱 이름과 '정확히 같은' 글이 있는 플레이 스토어 창에서
 *   '세부정보 더보기' → '검사 없이 설치'를 단계마다 한 번씩만 누른다.
 * '검사 없이 설치'는 버튼이 아니라 설명 글 속 링크(ClickableSpan)라 노드 클릭으로는 옆 링크가 눌린다(12/13 실사고)
 * → 그 글자 범위의 링크만 직접 누른다. 좌표 탭·엉뚱한 부모 클릭은 하지 않는다(못 찾으면 사람에게 맡김).
 */
object PlayProtect {
    const val PKG = "com.android.vending"
    private val MORE = listOf("세부정보 더보기", "More details")
    private val SKIP = listOf("검사 없이 설치", "Install without scanning")

    /** 한 번의 설치 세션 동안 단계마다 한 번만 */
    class State { var more = false; var skip = false }

    /** 무언가 눌렀으면 true. 예외는 밖으로 내지 않는다(설치 세션 정리가 건너뛰어지지 않게) */
    fun handle(svc: AgentService, root: AccessibilityNodeInfo, label: String, st: State): Boolean = try {
        if (!hasExact(root, label)) false
        else if (!st.skip && clickSkip(svc, root)) { st.skip = true; ActionLog.add(svc, "플레이 프로텍트: 검사 없이 설치"); true }
        else if (!st.more && !st.skip && clickMore(root)) { st.more = true; ActionLog.add(svc, "플레이 프로텍트: 세부정보 더보기"); true }
        else false
    } catch (_: Exception) { false }

    private fun walk(n: AccessibilityNodeInfo?, depth: Int = 0, f: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (n == null || depth > 25) return null
        if (f(n)) return n
        for (i in 0 until n.childCount) walk(n.getChild(i), depth + 1, f)?.let { return it }
        return null
    }

    private fun txt(n: AccessibilityNodeInfo) = n.text?.toString()?.trim().orEmpty()
    private fun hasExact(root: AccessibilityNodeInfo, s: String) = walk(root) { txt(it) == s } != null

    /** 버튼이면 그대로, 설명 글 속 링크면 그 문구 범위의 링크만 */
    private fun clickSkip(svc: AgentService, root: AccessibilityNodeInfo): Boolean {
        walk(root) { it.isClickable && SKIP.any { w -> txt(it).equals(w, true) } }?.let { return it.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
        val n = walk(root) { SKIP.any { w -> txt(it).contains(w, true) } } ?: return false
        val t = n.text as? Spanned ?: return false
        for (s in t.getSpans(0, t.length, ClickableSpan::class.java)) {
            val text = t.subSequence(t.getSpanStart(s), t.getSpanEnd(s)).toString().trim()
            if (SKIP.any { text.equals(it, true) }) {
                // 접근성 링크(AccessibilityClickableSpan)는 받은 View 를 쓰지 않고 대상 앱 쪽에서 클릭을 실행한다
                s.onClick(android.view.View(svc))
                return true
            }
        }
        return false
    }

    /** '세부정보 더보기' 글이 있는 노드 자신 또는 바로 위 부모(버튼)만 */
    private fun clickMore(root: AccessibilityNodeInfo): Boolean {
        val n = walk(root) { MORE.any { w -> txt(it).equals(w, true) } } ?: return false
        val target = if (n.isClickable) n else n.parent?.takeIf { it.isClickable } ?: return false
        return target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
}
