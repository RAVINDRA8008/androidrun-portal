package com.mobilerun.portal.aagna.ui

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.view.View
import kotlin.math.*

/** Little amber fox. The same states drive the visible caption and facial expression. */
class AagnaMascot(context: Context) : View(context) {
    var mood = "Ready"
        set(value) {
            field = value
            contentDescription = "Aagna, $value"
            invalidate()
        }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun color(hex: String) { ink.color = Color.parseColor(hex) }
    private fun Canvas.oval(x: Float, y: Float, w: Float, h: Float) =
        drawOval(x-w,y-h,x+w,y+h,ink)

    override fun onDraw(c: Canvas) {
        super.onDraw(c)
        val t = SystemClock.uptimeMillis()/1000.0
        val pulse = sin(t*4).toFloat()
        val s = min(width,height)/120f
        c.save()
        c.translate(width/2f, height/2f)
        c.scale(s,s)
        color("#38281D")
        c.oval(0f,49f,32f,4f)
        c.translate(0f,2*pulse)
        c.rotate(when (mood) { "Approval" -> -12f; "Thinking" -> 9f; else -> 2*pulse })
        for (side in listOf(-1,1)) {
            c.save()
            c.scale(side.toFloat(),1f)
            c.rotate(if (mood == "Listening") 5*pulse else 0f,32f,-20f)
            color("#FFAD48")
            val ear = Path().apply {
                moveTo(10f,-25f); quadTo(40f,-60f,43f,-43f)
                lineTo(45f,1f); close()
            }
            c.drawPath(ear,ink)
            color("#F47F62")
            c.oval(34f,-29f,6f,12f)
            c.restore()
        }
        color("#FFB752")
        c.drawRoundRect(-48f,-33f,48f,40f,36f,36f,ink)
        color("#FFF0CD")
        c.drawRoundRect(-42f,-21f,42f,35f,28f,28f,ink)
        for (side in listOf(-1,1)) {
            val x = side*18f
            color("#FFAB92")
            c.oval(side*29f,13f,7f,4f)
            color("#301E23")
            val blink = t % 3.7 < .14
            c.oval(x,1f,5f,if (blink) 1f else if (mood == "Approval") 10f else 7.5f)
            if (!blink) {
                color("#FFFFFF")
                c.drawCircle(x-1.5f,-2f,2f,ink)
            }
        }
        color("#301E23")
        if (mood == "Speaking") {
            c.oval(0f,16f,8f,5f + 3*sin(t*18).toFloat())
        } else if (mood == "Approval") c.oval(0f,16f,4f,5f)
        else {
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 3.2f
            ink.strokeCap = Paint.Cap.ROUND
            c.drawArc(-8f,6f,8f,19f,15f,150f,false,ink)
            ink.style = Paint.Style.FILL
        }
        c.restore()
        if (isShown && windowVisibility == VISIBLE) postInvalidateDelayed(50)
    }
}
