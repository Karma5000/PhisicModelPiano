package com.example.midipiano

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

object Native {
    init { System.loadLibrary("piano") }
    external fun start(): Boolean
    external fun stop()
    external fun midi(status: Int, d1: Int, d2: Int)
    external fun setParam(id: Int, v: Float)
}

private class Param(val name: String, val id: Int, val min: Float, val max: Float, val def: Float)

/** Tastiera a schermo di un'ottava (7 tasti bianchi + 5 neri), multitouch.
 *  La velocity dipende dall'altezza del tocco: in alto piano, in basso forte. */
class KeyboardView(ctx: Context) : View(ctx) {
    var base = 60
        set(v) { releaseAll(); field = v; invalidate() }
    private val whites = intArrayOf(0, 2, 4, 5, 7, 9, 11)
    private val blacks = intArrayOf(1, 3, 6, 8, 10)
    private val blackCenter = floatArrayOf(1f, 2f, 4f, 5f, 6f)
    private val down = HashMap<Int, Int>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun noteAt(x: Float, y: Float): Int {
        val w = width / 7f
        if (y < height * 0.6f) {
            for (i in blacks.indices)
                if (Math.abs(x - blackCenter[i] * w) < w * 0.3f) return base + blacks[i]
        }
        return base + whites[(x / w).toInt().coerceIn(0, 6)]
    }

    private fun press(id: Int, x: Float, y: Float) {
        val n = noteAt(x, y)
        down[id] = n
        val vel = (40 + 80 * (y / height)).toInt().coerceIn(30, 127)
        Native.midi(0x90, n, vel)
    }

    private fun release(id: Int) {
        val n = down.remove(id)
        if (n != null) Native.midi(0x80, n, 0)
    }

    private fun releaseAll() {
        down.values.toList().forEach { Native.midi(0x80, it, 0) }
        down.clear()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                press(e.getPointerId(i), e.getX(i), e.getY(i))
            }
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val id = e.getPointerId(i)
                if (down[id] != noteAt(e.getX(i), e.getY(i))) {
                    release(id)
                    press(id, e.getX(i), e.getY(i))
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> release(e.getPointerId(e.actionIndex))
            MotionEvent.ACTION_CANCEL -> releaseAll()
        }
        invalidate()
        return true
    }

    override fun onDraw(c: Canvas) {
        val w = width / 7f
        val h = height.toFloat()
        val on = down.values.toSet()
        for (i in 0 until 7) {
            paint.style = Paint.Style.FILL
            paint.color = if (base + whites[i] in on) Color.rgb(150, 200, 255) else Color.WHITE
            c.drawRect(i * w, 0f, (i + 1) * w, h, paint)
            paint.style = Paint.Style.STROKE
            paint.color = Color.BLACK
            paint.strokeWidth = 3f
            c.drawRect(i * w, 0f, (i + 1) * w, h, paint)
        }
        paint.style = Paint.Style.FILL
        for (i in blacks.indices) {
            paint.color = if (base + blacks[i] in on) Color.GRAY else Color.BLACK
            val cx = blackCenter[i] * w
            c.drawRect(cx - w * 0.3f, 0f, cx + w * 0.3f, h * 0.6f, paint)
        }
    }
}

class MainActivity : Activity() {
    private lateinit var status: TextView
    private val opened = mutableListOf<MidiDevice>()
    private val handler = Handler(Looper.getMainLooper())
    private val mm by lazy { getSystemService(MIDI_SERVICE) as MidiManager }

    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            var i = offset
            val end = offset + count
            while (i < end) {
                val s = msg[i].toInt() and 0xFF
                if (s < 0x80) { i++; continue }
                val len = when (s and 0xF0) { 0x80, 0x90, 0xA0, 0xB0, 0xE0 -> 3; 0xC0, 0xD0 -> 2; else -> 1 }
                if (len == 3 && i + 2 < end)
                    Native.midi(s, msg[i + 1].toInt() and 0x7F, msg[i + 2].toInt() and 0x7F)
                i += len
            }
        }
    }

    private fun connect(info: MidiDeviceInfo) {
        if (info.outputPortCount == 0) return
        mm.openDevice(info, { dev ->
            if (dev != null) {
                opened += dev
                dev.openOutputPort(0)?.connect(receiver)
                val name = info.properties.getString(MidiDeviceInfo.PROPERTY_NAME)
                runOnUiThread { status.text = "Connesso: $name" }
            }
        }, handler)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = TextView(this).apply {
            text = "VERSIONE 3 - Tastiera a schermo attiva. Collega una tastiera MIDI (USB/OTG) per usarla."
            textSize = 16f; setPadding(24, 32, 24, 16)
        }
        val kb = KeyboardView(this)
        val oct = TextView(this).apply { textSize = 16f; gravity = Gravity.CENTER }
        fun refresh() { oct.text = "Ottava DO" + (kb.base / 12 - 1) }
        refresh()
        val btnDown = Button(this).apply {
            text = "Ottava -"
            setOnClickListener { kb.base = (kb.base - 12).coerceAtLeast(24); refresh() }
        }
        val btnUp = Button(this).apply {
            text = "Ottava +"
            setOnClickListener { kb.base = (kb.base + 12).coerceAtMost(96); refresh() }
        }
        var ped = false
        val pedal = Button(this).apply {
            text = "Pedale: OFF"
            setOnClickListener {
                ped = !ped
                Native.midi(0xB0, 64, if (ped) 127 else 0)
                text = "Pedale: " + (if (ped) "ON" else "OFF")
            }
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(btnDown)
            addView(oct, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            addView(btnUp)
            addView(pedal)
        }
        val params = listOf(
            Param("Volume", 0, 0.2f, 3f, 1f),
            Param("Brillantezza", 1, 0.3f, 3f, 1f),
            Param("Sustain", 2, 0.3f, 3f, 1f),
            Param("Smorzamento acuti", 3, 0.2f, 4f, 1f),
            Param("Inarmonicita", 4, 0f, 4f, 1f),
            Param("Riverbero", 5, 0f, 1f, 0.25f),
            Param("Cassa", 6, 0f, 1f, 0.5f)
        )
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 8, 24, 8) }
        for (p in params) {
            val label = TextView(this)
            val bar = SeekBar(this).apply {
                max = 100
                progress = ((p.def - p.min) / (p.max - p.min) * 100).toInt()
            }
            fun upd() {
                val v = p.min + (p.max - p.min) * bar.progress / 100f
                label.text = p.name + ": " + String.format("%.2f", v)
                Native.setParam(p.id, v)
            }
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, value: Int, fromUser: Boolean) { upd() }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
            upd()
            panel.addView(label)
            panel.addView(bar)
        }
        val scroll = ScrollView(this).apply { addView(panel); visibility = View.GONE }
        val toggle = Button(this).apply {
            text = "Regola suono"
            setOnClickListener { scroll.visibility = if (scroll.visibility == View.GONE) View.VISIBLE else View.GONE }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(status)
            addView(row)
            addView(toggle)
            addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(kb, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        })
        Native.start()
        mm.devices.forEach { connect(it) }
        mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
            override fun onDeviceAdded(device: MidiDeviceInfo) { connect(device) }
        }, handler)
    }

    override fun onDestroy() {
        opened.forEach { it.close() }
        Native.stop()
        super.onDestroy()
    }
}
