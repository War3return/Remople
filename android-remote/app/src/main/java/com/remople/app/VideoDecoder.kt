package com.remople.app

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * PC가 보낸 H.264를 폰의 하드웨어 디코더(MediaCodec)로 풀어 Surface에 바로 그린다.
 * avcC: 서버가 처음 보내는 설정(SPS/PPS). 프레임은 길이 접두(AVCC) 형식이라 시작 코드로 바꿔 넣는다.
 * 프레임마다 안드로이드 화면 회전값이 붙어 오고, 화면에 나올 때 onPicture(가로, 세로, 회전)로 알려 준다.
 */
class VideoDecoder(
    surface: Surface,
    avcc: ByteArray,
    guessW: Int,
    guessH: Int,
    private val onPicture: (Int, Int, Int) -> Unit,
    private val onError: (Throwable) -> Unit,
) {
    private class Frame(val data: ByteArray, val off: Int, val len: Int, val key: Boolean, val rot: Int)

    private val codec: MediaCodec
    private val lengthSize: Int
    private val queue = LinkedBlockingQueue<Frame>()
    private val rotations = HashMap<Long, Int>()   // 디코더 스레드만 만진다
    @Volatile private var running = true
    private val thread: Thread
    private var outW = guessW
    private var outH = guessH
    private var lastW = -1
    private var lastH = -1
    private var lastRot = -1

    init {
        require(avcc.size >= 7 && avcc[0].toInt() == 1) { "avcC 형식이 아닙니다" }
        lengthSize = (avcc[4].toInt() and 3) + 1
        var p = 5
        val sps = ByteArrayOutputStream()
        repeat(avcc[p++].toInt() and 0x1f) {
            val n = u16(avcc, p); p += 2
            sps.write(START); sps.write(avcc, p, n); p += n
        }
        val pps = ByteArrayOutputStream()
        repeat(avcc[p++].toInt() and 0xff) {
            val n = u16(avcc, p); p += 2
            pps.write(START); pps.write(avcc, p, n); p += n
        }

        codec = MediaCodec.createDecoderByType(MIME)
        val format = MediaFormat.createVideoFormat(MIME, guessW, guessH).apply {
            setByteBuffer("csd-0", ByteBuffer.wrap(sps.toByteArray()))
            setByteBuffer("csd-1", ByteBuffer.wrap(pps.toByteArray()))
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
            setInteger(MediaFormat.KEY_PRIORITY, 0)   // 실시간
            if (Build.VERSION.SDK_INT >= 30) {
                val caps = codec.codecInfo.getCapabilitiesForType(MIME)
                if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency))
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
        }
        try {
            codec.configure(format, surface, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
        thread = Thread(::loop, "video-decoder").apply { start() }
    }

    /** 프레임 하나를 넣는다. data[off..]는 이 객체가 가져가서 고쳐 쓴다. */
    fun submit(data: ByteArray, off: Int, key: Boolean, rot: Int) {
        if (!running) return
        val annexB = toAnnexB(data, off)
        queue.offer(Frame(annexB.first, annexB.second, annexB.third, key, rot))
    }

    fun release() {
        running = false
        try { thread.join(500) } catch (_: InterruptedException) { }
        try { codec.stop() } catch (_: Exception) { }
        try { codec.release() } catch (_: Exception) { }
    }

    private fun loop() {
        val info = MediaCodec.BufferInfo()
        var pending: Frame? = null
        var pts = 0L
        try {
            while (running) {
                val f = pending ?: queue.poll(4, TimeUnit.MILLISECONDS)
                pending = null
                if (f != null) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!
                        buf.clear()
                        buf.put(f.data, f.off, f.len)
                        pts += 16_667
                        rotations[pts] = f.rot
                        if (rotations.size > 240) rotations.keys.filter { it < pts - 4_000_000 }.forEach(rotations::remove)
                        codec.queueInputBuffer(idx, 0, f.len, pts, if (f.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    } else {
                        pending = f   // 입력 칸이 없으면 다음 바퀴에 다시
                    }
                }
                drain(info)
            }
        } catch (e: Exception) {
            if (running) onError(e)
        }
    }

    private fun drain(info: MediaCodec.BufferInfo) {
        while (running) {
            val o = codec.dequeueOutputBuffer(info, 0)
            when {
                o >= 0 -> {
                    val rot = rotations.remove(info.presentationTimeUs) ?: lastRot.coerceAtLeast(0)
                    codec.releaseOutputBuffer(o, true)   // 바로 화면에 그린다
                    report(rot)
                }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    var w = f.getInteger(MediaFormat.KEY_WIDTH)
                    var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                    if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                    outW = w; outH = h
                }
                else -> return
            }
        }
    }

    private fun report(rot: Int) {
        if (outW == lastW && outH == lastH && rot == lastRot) return
        lastW = outW; lastH = outH; lastRot = rot
        onPicture(outW, outH, rot)
    }

    /** 길이 접두 NAL들을 시작 코드(00 00 00 01) NAL들로. 길이가 4바이트면 제자리에서 바꾼다. */
    private fun toAnnexB(d: ByteArray, off: Int): Triple<ByteArray, Int, Int> {
        if (lengthSize == 4) {
            var p = off
            while (p + 4 <= d.size) {
                val n = ((d[p].toInt() and 0xff) shl 24) or ((d[p + 1].toInt() and 0xff) shl 16) or
                    ((d[p + 2].toInt() and 0xff) shl 8) or (d[p + 3].toInt() and 0xff)
                d[p] = 0; d[p + 1] = 0; d[p + 2] = 0; d[p + 3] = 1
                p += 4 + n
            }
            return Triple(d, off, d.size - off)
        }
        val out = ByteArrayOutputStream(d.size + 64)
        var p = off
        while (p + lengthSize <= d.size) {
            var n = 0
            for (i in 0 until lengthSize) n = (n shl 8) or (d[p + i].toInt() and 0xff)
            p += lengthSize
            if (n <= 0 || p + n > d.size) break
            out.write(START); out.write(d, p, n); p += n
        }
        val b = out.toByteArray()
        return Triple(b, 0, b.size)
    }

    private companion object {
        const val MIME = MediaFormat.MIMETYPE_VIDEO_AVC
        val START = byteArrayOf(0, 0, 0, 1)
        fun u16(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 8) or (b[p + 1].toInt() and 0xff)
    }
}
