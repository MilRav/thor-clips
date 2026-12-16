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
        var quality = ClipsWidget.quality(this, widgetId)
        var length = ClipsWidget.length(this, widgetId)
        var part = ClipsWidget.part(this, widgetId)
        var tap = ClipsWidget.tap(this, widgetId)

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
        col.addView(ui.settingRow("Preview length", { length.label }) { r ->
            ui.choose("Preview length", PreviewLength.values().map { it.label to it }, length) { length = it; r() }
        })
        col.addView(ui.settingRow("Preview from", { part.label }) { r ->
            ui.choose("Which part of the clip", PreviewPart.values().map { it.label to it }, part) { part = it; r() }
        })
        col.addView(ui.settingRow("Preview smoothness", { quality.label }) { r ->
            ui.choose("Preview smoothness", PreviewQuality.values().map { "${it.label} — ${it.note}" to it }, quality) {
                quality = it; r()
            }
        })
        col.addView(ui.settingRow("A / tap opens", { tap.label }) { r ->
            ui.choose("Pressing A or tapping the widget", WidgetTap.values().map { it.label to it }, tap) { tap = it; r() }
        })
        col.addView(ui.text(
            "Moving preview flips through small pictures from each clip (widgets can't play real video). " +
                "Android gives widgets little picture memory, so long previews (and slideshows) can't keep " +
                "every picture: the pictures get spread out and the preview plays sped up. " +
                "Smoother and longer previews use more memory and take longer to make after saving " +
                "(in the background, one clip at a time). Random picks change at most every 30 minutes, " +
                "when you save a clip or open My Clips. Slideshows fade to the next clip when its preview has " +
                "finished (every 6 seconds for still pictures).",
            13f, dim = true
        ).apply { setPadding(ui.dp(4), ui.dp(10), 0, 0) })

        col.addView(ui.primaryButton("Done") { save(mode, moving, quality, tap, length, part) },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(18) })
        col.addView(ui.text(
            "Resize it in Cocoon: Start → Edit Grid, select the widget, press Y. It can go from 1×1 up to " +
                "a full screen, as long as there's free space next to it. When it's very small the title and " +
                "names hide so the picture fits. Tall is great for DS / 3DS clips.",
            13f, dim = true
        ).apply { setPadding(ui.dp(4), ui.dp(16), 0, 0) })
        setContentView(ScrollView(this).apply { addView(col) })
        show.requestFocus()
    }

    private fun save(
        mode: WidgetMode, moving: Boolean, quality: PreviewQuality, tap: WidgetTap,
        length: PreviewLength, part: PreviewPart,
    ) {
        ClipsWidget.setLength(this, widgetId, length)
        ClipsWidget.setPart(this, widgetId, part)
        ClipsWidget.reshuffle(this, widgetId) // new settings: new random picks right away
        ClipsWidget.setMode(this, widgetId, mode)
        ClipsWidget.setMoving(this, widgetId, moving)
        ClipsWidget.setQuality(this, widgetId, quality)
        ClipsWidget.setTap(this, widgetId, tap)
        val mgr = AppWidgetManager.getInstance(this)
        val app = applicationContext
        val id = widgetId
        Thread { runCatching { ClipsWidget.draw(app, mgr, id) } }.start()
        setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        finish()
    }
}
