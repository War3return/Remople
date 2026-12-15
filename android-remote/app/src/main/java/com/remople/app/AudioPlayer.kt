package com.remople.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * PC가 보내는 48kHz 모노 16비트 소리를 재생한다.
 * 네트워크가 잠깐 막혔다 몰려 오면 소리가 계속 늦어지므로, 0.25초 넘게 쌓이면 버리고 따라잡는다.
 */
class AudioPlayer {
    private val track: AudioTrack
    private val queue = LinkedBlockingQueue<ByteArray>()
    private val queued = AtomicInteger(0)
    @Volatile private var running = true
    private val thread: Thread

    init {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_GAME)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setBufferSizeInBytes(maxOf(min * 2, RATE * 2 / 10))   // 약 0.1초
            .build()
        track.play()
        thread = Thread(::loop, "audio").apply { start() }
    }

    /** data[off..] = PCM (리틀 엔디언 16비트). */
    fun write(data: ByteArray, off: Int) {
        if (!running) return
        val len = data.size - off
        if (len <= 0) return
        if (queued.get() > MAX_QUEUED) {
            queue.clear()
            queued.set(0)
        }
        queue.offer(data.copyOfRange(off, data.size))
        queued.addAndGet(len)
    }

    fun release() {
        running = false
        thread.interrupt()
        try { thread.join(300) } catch (_: InterruptedException) { }
        try { track.stop() } catch (_: Exception) { }
        track.release()
    }

    private fun loop() {
        try {
            while (running) {
                val b = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                queued.addAndGet(-b.size)
                track.write(b, 0, b.size)
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val RATE = 48_000
        const val MAX_QUEUED = RATE * 2 / 4   // 0.25초
    }
}
