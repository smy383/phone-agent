package org.mogee.phoneagent

/**
 * 앱 차단은 하지 않는다(사용자 결정 2026-12-05 — 금지 앱·알림창 차단 전부 뺌).
 * 남긴 것은 하나: 이 앱 자체 화면. AI 가 여기서 '다시 시작'을 눌러 멈춤을 스스로 풀지 못하게.
 */
object Guard {
    const val SYSTEM_UI = "com.android.systemui"

    /** 앱 실행·주소 열기 차단 없음(자기 앱만 제외) */
    fun isBlocked(pkg: String?): Boolean = pkg == BuildConfigPkg.SELF

    /** 맨 앞 화면에서 조작해도 되는지. null = 허용, 문자열 = 거부 사유 */
    fun denyReason(fg: String?): String? =
        if (fg == BuildConfigPkg.SELF) "폰 조작 AI 앱 자체 화면은 조작하지 않음(멈춤 해제는 사람만). BACK·HOME 으로 나갈 것" else null

    /** 분할화면·팝업창 포함 — 이 앱 창이 보이면 거부 */
    fun denyReasonAll(active: String?, visibleApps: List<String>): String? =
        denyReason(active) ?: visibleApps.firstNotNullOfOrNull { denyReason(it) }
}

object BuildConfigPkg { const val SELF = "org.mogee.phoneagent" }
