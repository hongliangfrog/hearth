package com.hearth.app

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * 系统默认助手入口（docs/BENCHMARK.md T5）：长按电源键 / Home 键唤起时，直接进入语音对话。
 * 用户需要在系统设置“默认应用 → 数字助理应用”里选择 Hearth。
 */
class AssistActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_VOICE, true),
        )
        finish()
    }
}
