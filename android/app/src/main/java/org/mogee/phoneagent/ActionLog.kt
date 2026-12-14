package org.mogee.phoneagent

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 모든 명령을 폰 안에도 남긴다(입력 글자는 길이만). 512KB 넘으면 한 번 돌린다 */
object ActionLog {
    private const val TAG = "PhoneAgent"
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.KOREA)
    private val recent = ArrayDeque<String>()

    @Synchronized
    fun add(ctx: Context, line: String) {
        val s = "${fmt.format(Date())} $line"
        Log.i(TAG, s)
        recent.addLast(s)
        while (recent.size > 50) recent.removeFirst()
        try {
            val f = File(ctx.filesDir, "actions.log")
            if (f.length() > 512 * 1024) f.renameTo(File(ctx.filesDir, "actions.log.1"))
            f.appendText(s + "\n")
        } catch (_: Exception) { }
    }

    @Synchronized
    fun last(n: Int): List<String> = recent.toList().takeLast(n).reversed()
}
