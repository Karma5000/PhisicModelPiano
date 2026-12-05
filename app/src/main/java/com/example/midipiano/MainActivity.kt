package com.example.midipiano

import android.app.Activity
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

object Native {
    init { System.loadLibrary("piano") }
    external fun start(): Boolean
    external fun stop()
    external fun midi(status: Int, d1: Int, d2: Int)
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
            text = "Collega una tastiera MIDI (USB/OTG)"; textSize = 18f; setPadding(32, 64, 32, 32)
        }
        val test = Button(this).apply {
            text = "Prova: DO centrale (tieni premuto)"
            setOnTouchListener { _, e ->
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> Native.midi(0x90, 60, 100)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> Native.midi(0x80, 60, 0)
                }
                true
            }
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; addView(status); addView(test)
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
