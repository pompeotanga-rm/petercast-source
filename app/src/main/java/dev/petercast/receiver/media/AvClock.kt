package dev.petercast.receiver.media

/**
 * Orologio di presentazione condiviso tra audio e video.
 *
 * - Senza audio: ancora PTS del sender -> tempo locale con un piccolo jitter buffer
 *   (targetLatencyUs) che si adatta: se i pacchetti arrivano più tardi del previsto
 *   l'ancora slitta in avanti; se arrivano in anticipo rientra lentamente.
 * - Con audio: l'audio è master. AudioPipeline pubblica (pts in riproduzione, istante locale)
 *   da AudioTrack.getTimestamp() e il video si allinea a quello.
 *
 * Tutti i tempi locali sono in µs nel dominio System.nanoTime() (lo stesso usato da
 * MediaCodec.releaseOutputBuffer(index, renderTimestampNs)).
 */
class AvClock(@Volatile var targetLatencyUs: Long = 60_000) {
    private val lock = Any()
    private var anchored = false
    private var anchorPtsUs = 0L
    private var anchorLocalUs = 0L
    private var audioMaster = false
    private var lastAudioUpdateUs = 0L

    @Volatile var lowLatencyNoSync = false

    fun nowUs(): Long = System.nanoTime() / 1000

    fun reset() = synchronized<Unit>(lock) {
        anchored = false
        audioMaster = false
        lastAudioUpdateUs = 0L
    }

    /** Da chiamare all'arrivo di ogni pacchetto video (adatta il jitter buffer). */
    fun observeArrival(ptsUs: Long) = synchronized<Unit>(lock) {
        val now = nowUs()
        if (!anchored) {
            anchorPtsUs = ptsUs
            anchorLocalUs = now
            anchored = true
            return@synchronized
        }
        if (isAudioMasterLocked(now)) return@synchronized
        val expected = anchorLocalUs + (ptsUs - anchorPtsUs)
        val delta = now - expected
        when {
            delta > targetLatencyUs -> anchorLocalUs += delta // salto: rete bloccata / burst
            delta > 0 -> anchorLocalUs += delta / 8            // arrivo in ritardo: assorbe
            delta < -5_000 -> anchorLocalUs -= 500             // in anticipo: recupera latenza
            else -> {}
        }
    }

    /** Istante locale (µs) in cui mostrare il frame con questo PTS. */
    fun renderTimeUs(ptsUs: Long): Long = synchronized(lock) {
        val now = nowUs()
        if (lowLatencyNoSync || !anchored) return@synchronized now
        if (isAudioMasterLocked(now)) {
            anchorLocalUs + (ptsUs - anchorPtsUs)
        } else {
            anchorLocalUs + (ptsUs - anchorPtsUs) + targetLatencyUs
        }
    }

    /** L'audio comunica: "il campione con PTS ptsUs esce dagli altoparlanti all'istante localUs". */
    fun updateFromAudio(ptsUs: Long, localUs: Long) = synchronized<Unit>(lock) {
        anchorPtsUs = ptsUs
        anchorLocalUs = localUs
        anchored = true
        audioMaster = true
        lastAudioUpdateUs = nowUs()
    }

    fun isAudioMaster(): Boolean = synchronized(lock) { isAudioMasterLocked(nowUs()) }

    private fun isAudioMasterLocked(now: Long): Boolean {
        if (audioMaster && now - lastAudioUpdateUs > 500_000) {
            // audio fermo da >500 ms: torna all'orologio di arrivo senza perdere l'ancora
            audioMaster = false
            anchorLocalUs -= targetLatencyUs
        }
        return audioMaster
    }
}
