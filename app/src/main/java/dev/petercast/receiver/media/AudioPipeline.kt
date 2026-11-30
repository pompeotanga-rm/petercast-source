package dev.petercast.receiver.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.util.Log
import dev.petercast.receiver.net.AudioConfig
import dev.petercast.receiver.net.Packet
import dev.petercast.receiver.util.Stats
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val TAG = "PeterCast/Audio"

/**
 * Pipeline audio: frame AAC-LC grezzi (senza ADTS) -> MediaCodec -> PCM 16 bit -> AudioTrack.
 *
 * L'audio è il clock master: ogni ~100 ms legge AudioTrack.getTimestamp() e pubblica su
 * AvClock la coppia (PTS in riproduzione, istante locale). Il video si allinea.
 * Se la coda supera MAX_QUEUE_MS (accumulo di latenza) viene svuotata.
 */
class AudioPipeline(private val clock: AvClock, private val stats: Stats) {
    companion object {
        private const val MIME = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val MAX_QUEUE_MS = 250
        private const val DISCONTINUITY_US = 100_000L
        private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000,
            22050, 16000, 12000, 11025, 8000, 7350)

        /** AudioSpecificConfig AAC-LC (2 byte) = csd-0. */
        fun aacLcAsc(sampleRate: Int, channels: Int): ByteArray {
            val idx = SAMPLE_RATES.indexOf(sampleRate)
            require(idx >= 0) { "sample rate non supportato: $sampleRate" }
            require(channels in 1..7) { "canali non supportati: $channels" }
            val v = (2 shl 11) or (idx shl 7) or (channels shl 3)
            return byteArrayOf((v shr 8).toByte(), v.toByte())
        }
    }

    private val queue = LinkedBlockingQueue<Packet>()
    @Volatile private var running = false
    private var thread: Thread? = null
    @Volatile private var maxQueued = 12
    @Volatile private var prebufferFrames = 3

    fun start(cfg: AudioConfig) {
        stop()
        val frameMs = cfg.samplesPerFrame * 1000.0 / cfg.sampleRate
        maxQueued = (MAX_QUEUE_MS / frameMs).toInt().coerceAtLeast(4)
        prebufferFrames = ((clock.targetLatencyUs / 1000.0) / frameMs).toInt().coerceIn(1, maxQueued - 1)
        running = true
        thread = Thread({ run(cfg) }, "petercast-audio").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.let {
            it.interrupt()
            try { it.join(1000) } catch (_: InterruptedException) {}
            if (it.isAlive) Log.w(TAG, "thread audio non terminato entro 1 s")
        }
        thread = null
        queue.clear()
    }

    fun onFrame(p: Packet) {
        if (!running) return
        stats.audioPackets.incrementAndGet()
        if (queue.size >= maxQueued) {
            stats.audioDropped.addAndGet(queue.size.toLong())
            queue.clear()
            Log.w(TAG, "coda audio > $MAX_QUEUE_MS ms: svuotata per recuperare latenza")
        }
        queue.offer(p)
    }

    private fun run(cfg: AudioConfig) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var codec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            val format = MediaFormat.createAudioFormat(MIME, cfg.sampleRate, cfg.channels).apply {
                setInteger(MediaFormat.KEY_IS_ADTS, 0)
                setInteger(MediaFormat.KEY_AAC_PROFILE,
                    if (cfg.eld) MediaCodecInfo.CodecProfileLevel.AACObjectELD else MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setByteBuffer("csd-0", ByteBuffer.wrap(cfg.asc ?: aacLcAsc(cfg.sampleRate, cfg.channels)))
            }
            val c = MediaCodec.createDecoderByType(MIME)
            c.configure(format, null, null, 0)
            c.start()
            codec = c
            Log.i(TAG, "decoder audio ${c.name} ${cfg.sampleRate} Hz ${cfg.channels} ch, prebuffer=$prebufferFrames frame")

            var sampleRate = cfg.sampleRate
            var channels = cfg.channels
            track = buildTrack(sampleRate, channels)
            val info = MediaCodec.BufferInfo()
            val ts = AudioTimestamp()
            var framesWritten = 0L
            var basePtsUs = Long.MIN_VALUE
            var playing = false
            var lastClockUpdateUs = 0L

            // Prebuffer: accumula un po' di jitter buffer prima di partire.
            while (running && queue.size < prebufferFrames) Thread.sleep(5)

            while (running) {
                val p = queue.poll(20, TimeUnit.MILLISECONDS)
                if (p != null) {
                    val inIdx = c.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        val buf = c.getInputBuffer(inIdx)!!
                        buf.clear()
                        if (p.payload.size <= buf.capacity()) {
                            buf.put(p.payload)
                            c.queueInputBuffer(inIdx, 0, p.payload.size, p.ptsUs, 0)
                        } else {
                            c.queueInputBuffer(inIdx, 0, 0, p.ptsUs, 0)
                        }
                    } else {
                        stats.audioDropped.incrementAndGet()
                    }
                }

                var outIdx = c.dequeueOutputBuffer(info, 0)
                while (outIdx != MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val of = c.outputFormat
                        val sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        Log.i(TAG, "formato PCM: $sr Hz $ch ch")
                        if (sr != sampleRate || ch != channels) {
                            track?.release()
                            sampleRate = sr
                            channels = ch
                            track = buildTrack(sr, ch)
                            framesWritten = 0
                            basePtsUs = Long.MIN_VALUE
                            playing = false
                        }
                    } else if (outIdx >= 0) {
                        val t = track!!
                        if (info.size > 0) {
                            val bytesPerFrame = 2 * channels
                            val expected = if (basePtsUs == Long.MIN_VALUE) Long.MIN_VALUE
                                else basePtsUs + framesWritten * 1_000_000L / sampleRate
                            if (expected == Long.MIN_VALUE || kotlin.math.abs(info.presentationTimeUs - expected) > DISCONTINUITY_US) {
                                // primo frame o discontinuità (perdita/gap): riallinea la base PTS
                                basePtsUs = info.presentationTimeUs - framesWritten * 1_000_000L / sampleRate
                                if (expected != Long.MIN_VALUE) Log.w(TAG, "discontinuità audio ${(info.presentationTimeUs - expected) / 1000} ms")
                            }
                            val out = c.getOutputBuffer(outIdx)!!
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            if (!playing) { t.play(); playing = true }
                            // WRITE_BLOCKING: il ritmo lo dà l'hardware audio.
                            val written = t.write(out, info.size, AudioTrack.WRITE_BLOCKING)
                            if (written > 0) framesWritten += written / bytesPerFrame
                        }
                        c.releaseOutputBuffer(outIdx, false)
                    }
                    outIdx = c.dequeueOutputBuffer(info, 0)
                }

                val now = clock.nowUs()
                if (playing && basePtsUs != Long.MIN_VALUE && now - lastClockUpdateUs > 100_000) {
                    lastClockUpdateUs = now
                    // Conteggio di Android: solo i vuoti veri in uscita, non i normali intervalli tra due pacchetti.
                    stats.audioUnderruns.set(track!!.underrunCount.toLong())
                    if (track!!.getTimestamp(ts)) {
                        val playedPts = basePtsUs + ts.framePosition * 1_000_000L / sampleRate
                        clock.updateFromAudio(playedPts, ts.nanoTime / 1000)
                    }
                }
            }
        } catch (_: InterruptedException) {
            // stop()
        } catch (e: Exception) {
            Log.e(TAG, "pipeline audio interrotta", e)
        } finally {
            try { track?.pause(); track?.flush(); track?.release() } catch (_: Exception) {}
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            Log.i(TAG, "pipeline audio chiusa")
        }
    }

    private fun buildTrack(sampleRate: Int, channels: Int): AudioTrack {
        val mask = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val builder = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(mask)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(minBuf * 2)
        if (Build.VERSION.SDK_INT >= 26) builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        return builder.build()
    }
}
