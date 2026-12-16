package com.aziz.thorclips

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * Opens when you add the clip widget (and when you change it later):
 * what to show, and whether clips get a short moving preview.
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

        var mode = ClipsWidget.mode(this, widgetId)
        var moving = ClipsWidget.moving(this, widgetId)

        val ui = Ui(this, Settings(this).palette(this))
        ui.applyWindow(this)
        val col = ui.column()
        col.addView(ui.header("Clip widget", R.drawable.ic_myclips, null))

        val show = ui.settingRow("Show", { mode.label }) { r ->
            ui.choose("Show", WidgetMode.values().map { it.label to it }, mode) { mode = it; r() }
        }
        col.addView(show)
        col.addView(ui.settingRow("Short moving preview", { if (moving) "On" else "Off" }) { r ->
            moving = !moving; r()
        })
        col.addView(ui.text(
            "Moving preview flips through 8 small pictures from the last 2 seconds of each clip " +
                "(widgets can't play real video). They're made once per clip and only move while the " +
                "widget is on screen, so it stays light. Slideshows fade to the next clip every 6 seconds.",
            13f, dim = true
        ).apply { setPadding(ui.dp(4), ui.dp(10), 0, 0) })

        col.addView(ui.primaryButton("Done") { save(mode, moving) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(18) })
        col.addView(ui.text(
            "Resize it in Cocoon: Start → Edit Grid, select the widget, press Y. It can go from 2×1 up to " +
                "nearly the whole screen, as long as there's free space next to it. Tall is great for DS / 3DS clips.",
            13f, dim = true
        ).apply { setPadding(ui.dp(4), ui.dp(16), 0, 0) })
        setContentView(ScrollView(this).apply { addView(col) })
        show.requestFocus()
    }

    private fun save(mode: WidgetMode, moving: Boolean) {
        ClipsWidget.setMode(this, widgetId, mode)
        ClipsWidget.setMoving(this, widgetId, moving)
        val mgr = AppWidgetManager.getInstance(this)
        val app = applicationContext
        val id = widgetId
        Thread { runCatching { ClipsWidget.draw(app, mgr, id) } }.start()
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        finish()
    }
}
