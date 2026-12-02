package ai.frigate.android.widget

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.widget.RemoteViews
import ai.frigate.android.R

class LatestAlertWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val views = RemoteViews(context.packageName, R.layout.widget_latest)
        views.setTextViewText(R.id.widget_text, readText(context))
        manager.updateAppWidget(ids, views)
    }

    companion object {
        private const val PREFS = "frigate-widget"

        fun saveText(context: Context, text: String) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("text", text).apply()
        }

        fun readText(context: Context): String {
            return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("text", "No alerts yet")
                ?: "No alerts yet"
        }
    }
}
