package com.uniqbrowser.ui

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.uniqbrowser.BrowserActivity
import com.uniqbrowser.R

/**
 * Workstream A — UniqWidgetProvider (Uniq v1.4).
 *
 * Home-screen widget: a search box plus shortcuts for New tab, Incognito
 * and Voice search. Every tap launches [BrowserActivity] with
 * [EXTRA_LAUNCH_MODE] set; BrowserActivity must handle that extra in
 * onCreate/onNewIntent (see INTEGRATION_A.md — the extra is new in v1.4,
 * so the handling is a coordinator wiring step, not something this file
 * can do on its own).
 *
 * The widget never opens a URL itself and never reads profile data: it
 * only fires intents.
 */
class UniqWidgetProvider : AppWidgetProvider() {

    companion object {
        /** Intent extra carrying the requested launch mode (a String). */
        const val EXTRA_LAUNCH_MODE = "com.uniqbrowser.extra.LAUNCH_MODE"

        const val MODE_SEARCH = "search"
        const val MODE_NEW_TAB = "new_tab"
        const val MODE_INCOGNITO = "incognito"
        const val MODE_VOICE = "voice"

        /** Build the BrowserActivity intent for a widget/shortcut launch mode. */
        fun newLaunchIntent(context: Context, mode: String): Intent =
            Intent(context, BrowserActivity::class.java).apply {
                action = Intent.ACTION_VIEW
                putExtra(EXTRA_LAUNCH_MODE, mode)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (widgetId in appWidgetIds) {
            appWidgetManager.updateAppWidget(widgetId, buildViews(context))
        }
    }

    private fun buildViews(context: Context): RemoteViews {
        val views = RemoteViews(context.packageName, R.layout.uniq_widget)
        views.setOnClickPendingIntent(
            R.id.uniq_widget_search_box,
            pendingFor(context, MODE_SEARCH, 1001)
        )
        views.setOnClickPendingIntent(
            R.id.uniq_widget_new_tab,
            pendingFor(context, MODE_NEW_TAB, 1002)
        )
        views.setOnClickPendingIntent(
            R.id.uniq_widget_incognito,
            pendingFor(context, MODE_INCOGNITO, 1003)
        )
        views.setOnClickPendingIntent(
            R.id.uniq_widget_voice,
            pendingFor(context, MODE_VOICE, 1004)
        )
        return views
    }

    private fun pendingFor(context: Context, mode: String, requestCode: Int): PendingIntent {
        val intent = newLaunchIntent(context, mode)
        return PendingIntent.getActivity(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
