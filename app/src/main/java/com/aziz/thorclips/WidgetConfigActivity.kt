package com.aziz.thorclips

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout

/**
 * Opens when you add the clip widget (and when you change it later):
 * pick "Latest clip" or "Last 3 clips".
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

        val current = ClipsWidget.count(this, widgetId)
        fun option(label: String, n: Int) = (if (n == current) ui.primaryButton(label) { pick(n) }
            else ui.secondaryButton(label) { pick(n) })
        val one = option("Latest clip", 1)
        col.addView(one, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
        col.addView(option("Last 3 clips", 3), LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
        col.addView(ui.text("Tap a preview on the widget to play it, or the title to open My Clips.", 13f, dim = true)
            .apply { setPadding(ui.dp(4), ui.dp(16), 0, 0) })
        setContentView(col)
        one.isFocusable = true
        one.requestFocus()
    }

    private fun pick(n: Int) {
        ClipsWidget.setCount(this, widgetId, n)
        val mgr = AppWidgetManager.getInstance(this)
        val app = applicationContext
        val id = widgetId
        Thread { runCatching { ClipsWidget.draw(app, mgr, id) } }.start()
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        finish()
    }
}
