package com.aziz.thorclips

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Opens when you add the clip widget (and when you change it later):
 * pick the latest clip (still or moving), the last 3 as a slideshow, or your favourites.
 */
class WidgetConfigActivity : Activity() {

    private var widgetId = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // If you back out, the launcher must not add the widget.
        setResult(RESULT_CANCELED)
        widgetId = intent?.extras?.getInt(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            ?: AppWidgetManager.INVALID_APPWIDGET_ID
        if (widgetId == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }

        val ui = Ui(this, Settings(this).palette(this))
        ui.applyWindow(this)
        val col = ui.column()
        col.addView(ui.header("Clip widget", R.drawable.ic_myclips, null))
        col.addView(ui.text("What should the widget show?", 16f).apply { setPadding(ui.dp(4), ui.dp(16), 0, ui.dp(4)) })

        val current = ClipsWidget.mode(this, widgetId)
        var first: android.view.View? = null
        for (m in WidgetMode.values()) {
            val b = if (m == current) ui.primaryButton(m.label) { pick(m) } else ui.secondaryButton(m.label) { pick(m) }
            col.addView(b, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(10) })
            if (m == current) first = b
        }
        col.addView(ui.text(
            "Moving preview flips through small pictures from the last few seconds of the clip " +
                "(widgets can't play real video). Slideshows fade to the next clip every 6 seconds. " +
                "Tap a clip on the widget to play it, or the title to open My Clips.",
            13f, dim = true
        ).apply { setPadding(ui.dp(4), ui.dp(16), 0, 0) })
        setContentView(ScrollView(this).apply { addView(col) })
        first?.isFocusable = true
        first?.requestFocus()
    }

    private fun pick(m: WidgetMode) {
        ClipsWidget.setMode(this, widgetId, m)
        val mgr = AppWidgetManager.getInstance(this)
        val app = applicationContext
        val id = widgetId
        Thread { runCatching { ClipsWidget.draw(app, mgr, id) } }.start()
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        finish()
    }
}
