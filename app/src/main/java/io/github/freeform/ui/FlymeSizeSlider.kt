package io.github.freeform.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.widget.SeekBar
import android.widget.TextView
import io.github.freeform.R

// Flyme Display & font size uses a dotted 22dp track with a 14dp thumb centre.
// Keep SeekBar's touch, keyboard and accessibility range handling.
internal class FlymeSizeSlider(
    context: Context, title: String, range: IntRange, initial: Int,
    label: TextView, save: (Int) -> Unit,
    private val unitSuffix: String = "%",
) : SeekBar(context, null, 0) {
    private val unit = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val track = context.getColor(R.color.fd_sys_color_surface_container_low_default)
    private val blue = context.getColor(R.color.fd_sys_color_primary_blue)
    private val radius = 11 * unit

    init {
        tag = title
        contentDescription = title
        isFocusable = true
        setPadding(radius.toInt(), 0, radius.toInt(), 0)
        min = range.first
        max = range.last
        progress = initial
        fun display(value: Int) {
            label.text = "$title   $value$unitSuffix"
            stateDescription = "$value$unitSuffix"
        }
        display(initial)
        setOnSeekBarChangeListener(object : OnSeekBarChangeListener {
            private var tracking = false
            override fun onStartTrackingTouch(bar: SeekBar) { tracking = true }
            override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                display(value)
                if (fromUser && !tracking) save(value)
            }
            override fun onStopTrackingTouch(bar: SeekBar) {
                tracking = false
                save(bar.progress)
            }
        })
    }

    override fun onDraw(canvas: Canvas) {
        val cy = height / 2f
        val span = width - radius * 2
        paint.color = track
        canvas.drawRoundRect(0f, cy - radius, width.toFloat(), cy + radius, radius, radius, paint)
        val divisions = ((max - min) / 5).coerceIn(1, 10)
        for (i in 0..divisions) canvas.drawCircle(radius + span * i / divisions, cy, 3 * unit, paint)
        val cx = radius + span * (progress - min) / (max - min)
        paint.color = blue
        canvas.drawCircle(cx, cy, radius, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(cx, cy, 7 * unit, paint)
    }
}
