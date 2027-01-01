package com.hearth.app.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.hearth.app.MainActivity
import com.hearth.app.R

/**
 * 桌面小组件（docs/STATUS.md 第 4 章“入口”）：左侧显示今天的一句话（来自简报的 headline），
 * 右侧“交给管家”按钮直接打开输入面板。内容由后台同步写入（[update]），小组件本身不发网络请求。
 */
class ButlerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val headline = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HEADLINE, null)
        for (id in ids) manager.updateAppWidget(id, views(context, headline))
    }

    companion object {
        private const val PREFS = "hearth_widget"
        private const val KEY_HEADLINE = "headline"

        /** 后台同步拿到新简报后调用：保存一句话并刷新所有小组件。 */
        fun update(context: Context, headline: String?) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_HEADLINE, headline).apply()
            val manager = AppWidgetManager.getInstance(context)
            val ids = manager.getAppWidgetIds(ComponentName(context, ButlerWidget::class.java))
            for (id in ids) manager.updateAppWidget(id, views(context, headline))
        }

        /** 退出登录时清空，避免锁屏旁的桌面上留着家里的信息。 */
        fun clear(context: Context) = update(context, null)

        private fun views(context: Context, headline: String?): RemoteViews =
            RemoteViews(context.packageName, R.layout.widget_butler).apply {
                setTextViewText(R.id.widget_headline, headline ?: context.getString(R.string.widget_loading))
                setOnClickPendingIntent(R.id.widget_root, open(context, capture = false))
                setOnClickPendingIntent(R.id.widget_capture, open(context, capture = true))
            }

        private fun open(context: Context, capture: Boolean): PendingIntent {
            val intent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(MainActivity.EXTRA_QUICK_CAPTURE, capture)
                .putExtra(MainActivity.EXTRA_DESTINATION, MainActivity.DEST_TODAY)
            return PendingIntent.getActivity(
                context,
                if (capture) 1 else 0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
    }
}
