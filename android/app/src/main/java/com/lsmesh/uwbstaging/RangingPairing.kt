package com.lsmesh.uwbstaging

/** A Jetpack UWB session scope becomes unusable after the app starts or stops its flow. */
internal class RangingPairing<Session> {
    enum class Phase { EMPTY, READY, RANGING, SPENT }

    var phase = Phase.EMPTY
        private set
    var localCode: String? = null
        private set
    var peerCode: String? = null
        private set
    private var session: Session? = null

    val readySession: Session?
        get() = session.takeIf { phase == Phase.READY }

    fun prepare(newSession: Session, code: String) {
        check(phase == Phase.EMPTY)
        session = newSession
        localCode = code
        phase = Phase.READY
    }

    fun start(enteredPeerCode: String) {
        check(phase == Phase.READY)
        peerCode = enteredPeerCode
        phase = Phase.RANGING
    }

    fun stop() {
        if (phase != Phase.RANGING) return
        session = null
        phase = Phase.SPENT
    }

    fun reset() {
        session = null
        localCode = null
        peerCode = null
        phase = Phase.EMPTY
    }
}
