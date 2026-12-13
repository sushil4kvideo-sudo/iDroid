// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

class AudioLink {
    @Volatile
    private var running = true
    private var started = false
    private var port = PanelLink.PORT + 1
    @Volatile
    private var socket: Socket? = null
    private var thread: Thread? = null

    @Synchronized
    fun start(port: Int) {
        if (!running || started || port <= 0) return
        this.port = port
        started = true
        thread = Thread({ run() }, "audio-link").also { it.start() }
    }

    fun stop() {
        var s: Socket?
        var t: Thread?
        synchronized(this) {
            running = false
            s = socket
            t = thread
        }
        try { s?.close() } catch (_: IOException) {}
        t?.interrupt()
    }

    private fun run() {
        val header = ByteArray(16)
        while (running) {
            var track: AudioTrack? = null
            try {
                Socket().use { s ->
                    s.connect(InetSocketAddress("127.0.0.1", port), 1000)
                    s.tcpNoDelay = true
                    synchronized(this) {
                        if (!running) return@use
                        socket = s
                    }
                    val input = DataInputStream(s.getInputStream())
                    input.readFully(header)
                    val h = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
                    val magic = h.getInt()
                    val rate = h.getInt()
                    val channels = h.getInt()
                    val bits = h.getInt()
                    if (magic != FORMAT || bits != 16 || channels !in 1..2 || rate !in 8000..192000) {
                        throw IOException("unexpected format")
                    }
                    val frame = channels * 2
                    val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
                    val tenth = rate / 10 * frame
                    track = AudioTrack.Builder()
                        .setAudioAttributes(
                            AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(mask)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(
                            maxOf(2 * tenth, AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT))
                        )
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .build()
                    val activeTrack = track!!
                    activeTrack.play()
                    val samples = ByteArray(tenth / 10)
                    val target = rate * 8 / 100
                    val cushion = ByteArray(target * frame)
                    var level = 0f
                    var written = 0
                    var playing = rate
                    while (running) {
                        input.readFully(samples)
                        val ahead = written - activeTrack.playbackHeadPosition
                        if (ahead <= 0) {
                            written += maxOf(0, activeTrack.write(cushion, 0, cushion.size)) / frame
                            level = target.toFloat()
                        } else if (ahead * frame + input.available() > 3 * tenth) {
                            var skip = minOf(input.available(), ahead * frame + input.available() - tenth)
                            skip -= skip % frame
                            while (skip > 0) skip -= input.skipBytes(minOf(skip, samples.size))
                        }
                        level += (ahead - level) / 50f
                        val off = maxOf(-1f, minOf(1f, (level - target) / target.toFloat()))
                        val now = rate + (off * 10f).roundToInt() * rate / 2000
                        if (now != playing) {
                            activeTrack.playbackRate = now
                            playing = now
                        }
                        val w = activeTrack.write(samples, 0, samples.size)
                        if (w < 0) throw IOException("AudioTrack: $w")
                        written += w / frame
                    }
                }
            } catch (_: IOException) {
            } catch (_: RuntimeException) {
            } finally {
                synchronized(this) { socket = null }
                track?.release()
            }
            try {
                Thread.sleep(500)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    companion object {
        private const val FORMAT = 0x55414449 // 'IDAU'
    }
}
