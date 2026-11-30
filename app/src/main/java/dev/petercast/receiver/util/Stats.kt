package dev.petercast.receiver.util

import java.util.concurrent.atomic.AtomicLong

/** Contatori thread-safe per l'overlay statistiche e per i log periodici. */
class Stats {
    val videoPackets = AtomicLong()
    val videoBytes = AtomicLong()
    val keyframes = AtomicLong()
    val framesRendered = AtomicLong()
    val framesDroppedLate = AtomicLong()
    val framesDroppedQueue = AtomicLong()
    val audioPackets = AtomicLong()
    val audioDropped = AtomicLong()
    val audioUnderruns = AtomicLong()
    val keyframeRequests = AtomicLong()
    @Volatile var lastLatencyUs = 0L
    @Volatile var decoderName = "-"

    private var lastSnapshotNs = System.nanoTime()
    private var lastRendered = 0L
    private var lastBytes = 0L

    fun reset() {
        listOf(videoPackets, videoBytes, keyframes, framesRendered, framesDroppedLate,
            framesDroppedQueue, audioPackets, audioDropped, audioUnderruns, keyframeRequests)
            .forEach { it.set(0) }
        lastLatencyUs = 0
        lastRendered = 0
        lastBytes = 0
        lastSnapshotNs = System.nanoTime()
    }

    /** Da chiamare ~1 volta al secondo. */
    @Synchronized
    fun snapshot(): String {
        val now = System.nanoTime()
        val dt = ((now - lastSnapshotNs) / 1e9).coerceAtLeast(0.001)
        val r = framesRendered.get()
        val b = videoBytes.get()
        val fps = (r - lastRendered) / dt
        val mbps = (b - lastBytes) * 8 / dt / 1e6
        lastSnapshotNs = now
        lastRendered = r
        lastBytes = b
        return "dec=$decoderName  fps=%.1f  %.1f Mbit/s  key=%d  render=%d  drop(late)=%d  drop(queue)=%d  audio=%d drop=%d underrun=%d  IDRreq=%d  lat≈%d ms"
            .format(fps, mbps, keyframes.get(), r, framesDroppedLate.get(), framesDroppedQueue.get(),
                audioPackets.get(), audioDropped.get(), audioUnderruns.get(), keyframeRequests.get(),
                lastLatencyUs / 1000)
    }
}
