package org.mogee.phoneagent

import java.util.Locale

/** 화면 글 고르기 — 폰 언어가 한국어면 한국어, 그 밖엔 영어. (AI·서버로 가는 오류 글은 바꾸지 않는다) */
fun tr(ko: String, en: String): String = if (Locale.getDefault().language == "ko") ko else en
