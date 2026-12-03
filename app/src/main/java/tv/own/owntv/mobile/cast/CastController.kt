package tv.own.owntv.mobile.cast

import android.content.Context
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import tv.own.owntv.mobile.playback.PlaybackService
import tv.own.owntv.player.PlaybackSession

/**
 * Whoever is playing something, from the cast path's point of view.
 *
 * Both tuners implement it. The controller cannot ask "what is playing" of the app in general —
 * there are two tuners and only one of them ever has the stream — so the one that started it says so
 * by offering, and stays reachable for the two moments that matter: the receiver taking over, and
 * the receiver giving it back.
 */
interface CastHandoff {
    val castPositionMs: Long

    /** Stop local playback and wait a bounded time for the connection to close. */
    suspend fun releaseToCast()

    /** Play the same thing on this phone again, from [positionMs]. */
    fun resumeFromCast(positionMs: Long)
}

/**
 * Casting, start to finish.
 *
 * It owns the Cast session, the remote engine while one exists, and the two handovers in between. The
 * rest of the app talks to it through [offer] — "here is what is about to play; did you take it?" —
 * which is the one question a tuner has to ask before starting its own engine.
 *
 * **Google Play services may not be there at all** (an emulator image without it, a de-Googled
 * phone). [CastContext.getSharedInstance] fails in that case, so the failure is ignored: casting simply
 * never becomes available and every other path behaves as though this class did not exist.
 *
 * The Cast context is built off the main thread and joined when it is ready. This class is created
 * while the activity starts, so building it there loaded the Cast framework from Play services on the
 * main thread before the first frame of every cold start, whether or not anything is ever cast.
 */
class CastController(
    private val context: Context,
    private val session: PlaybackSession,
    private val seekStepMs: StateFlow<Long>,
) {

    private val _engine = MutableStateFlow<CastPlaybackEngine?>(null)

    /** The receiver as an engine while one is playing, null the rest of the time. */
    val engine: StateFlow<CastPlaybackEngine?> = _engine

    private val _deviceName = MutableStateFlow<String?>(null)

    /** What the receiver calls itself — "Living Room TV" — for the message over the picture. */
    val deviceName: StateFlow<String?> = _deviceName

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var takeover: Job? = null
    private var pendingPosition: Long? = null

    private fun cancelTakeover() {
        takeover?.cancel()
        takeover = null
        pendingPosition = null
    }

    private var connected: CastSession? = null
    private var owner: CastHandoff? = null
    private var current: CastRequest? = null

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(s: CastSession, sessionId: String) = takeOver(s)
        override fun onSessionResumed(s: CastSession, wasSuspended: Boolean) = takeOver(s)
        override fun onSessionEnded(s: CastSession, error: Int) = handBack()

        // The route went away — the receiver was unplugged, or the phone left the Wi-Fi. Treated
        // exactly like ending the session on purpose: what must not happen is the stream vanishing
        // with the network and the phone showing a still frame of nothing.
        override fun onSessionSuspended(s: CastSession, reason: Int) = handBack()
        override fun onSessionStartFailed(s: CastSession, error: Int) = handBack()
        override fun onSessionResumeFailed(s: CastSession, error: Int) = handBack()

        override fun onSessionStarting(s: CastSession) {}
        override fun onSessionEnding(s: CastSession) {}
        override fun onSessionResuming(s: CastSession, sessionId: String) {}
    }

    init {
        runCatching {
            CastContext.getSharedInstance(context, Dispatchers.IO.asExecutor())
                .addOnSuccessListener { castContext -> join(castContext) }
        }
    }

    /** On the main thread, once the Cast context is ready. */
    private fun join(castContext: CastContext) {
        runCatching {
            castContext.sessionManager.addSessionManagerListener(listener, CastSession::class.java)
            // A session can already be up — the app was reopened while the television was still
            // playing. Taken as one starting now: recorded, so the next offer() goes straight to it, and
            // anything that began here before the context was ready moves over as it would then.
            castContext.sessionManager.currentCastSession?.takeIf { it.isConnected }?.let(::takeOver)
        }
    }

    /**
     * The stream the caller is about to start. **True means the television took it and the local
     * engine must not be started**; false means play it here as usual.
     *
     * A stream the receiver cannot play still returns true: it was handed over, and the refusal is
     * shown as a player error rather than silently played on the phone instead. Casting a channel and
     * getting it on the handset would be the confusing outcome, not the helpful one.
     */
    fun offer(owner: CastHandoff, request: CastRequest): Boolean {
        cancelTakeover()
        this.owner = owner
        current = request
        val s = connected ?: return false
        val existing = _engine.value
        if (existing != null) {
            existing.load(request)
        } else {
            startRemote(s, request)
        }
        return true
    }

    /** The caller stopped playing altogether. The device stays connected, ready for the next thing. */
    fun release(owner: CastHandoff) {
        if (this.owner !== owner) return
        cancelTakeover()
        this.owner = null
        current = null
        _engine.value?.let { it.stopRemote(); it.detach() }
        _engine.value = null
    }

    private fun takeOver(s: CastSession) {
        if (connected === s && (_engine.value != null || pendingPosition != null)) return
        cancelTakeover()
        connected = s
        _deviceName.value = s.castDevice?.friendlyName
        val request = current ?: return
        val handoff = owner ?: return
        // Where the phone had got to. A live channel resumes at the edge, so its position is not a
        // place to start from and is deliberately thrown away.
        val position = if (request.isLive) 0L else handoff.castPositionMs
        pendingPosition = position
        takeover = scope.launch {
            val fresh = request.forTakeover(position, handoff::releaseToCast)
            ensureActive()
            pendingPosition = null
            startRemote(s, fresh, position)
        }
    }

    private fun startRemote(s: CastSession, request: CastRequest?, resumePosition: Long = 0L) {
        val remote = CastPlaybackEngine(s, seekStepMs)
        _engine.value = remote
        // The lock screen, the media buttons and the notification follow the engine, so they follow
        // the television without a second implementation of any of the three.
        session.attach(remote)
        PlaybackService.start(context)
        if (request == null) remote.refuse(resumePosition) else remote.load(request)
    }

    private fun handBack() {
        connected = null
        _deviceName.value = null
        val remote = _engine.value
        val position = pendingPosition ?: remote?.position?.value ?: return
        cancelTakeover()
        remote?.detach()
        _engine.value = null
        // Withdrawn before the local engine starts: the tuner attaches its own on the way back in,
        // and two attaches racing would leave the session pointing at a stopped engine.
        session.attach(null)
        owner?.resumeFromCast(position)
    }
}
