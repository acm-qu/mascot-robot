package com.acmqu.acmo

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.acmqu.acmo.face.Expression
import com.acmqu.acmo.face.FaceView
import com.acmqu.acmo.gemini.LiveSession
import com.acmqu.acmo.gemini.Personality
import com.acmqu.acmo.gemini.Sentence
import com.acmqu.acmo.remote.Entry
import com.acmqu.acmo.remote.FaceCues
import com.acmqu.acmo.remote.FaceTag
import com.acmqu.acmo.remote.Failure
import com.acmqu.acmo.remote.Line
import com.acmqu.acmo.remote.RemoteServer
import com.acmqu.acmo.remote.RobotLink
import com.acmqu.acmo.remote.Said
import com.acmqu.acmo.remote.Snapshot
import com.acmqu.acmo.remote.Tags
import com.acmqu.acmo.voice.AudioOut
import com.acmqu.acmo.voice.ElevenLabs
import com.acmqu.acmo.voice.MicPipeline
import com.acmqu.acmo.voice.Speaker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Call
import org.vosk.Model

/**
 * What ACMO does, as one state machine on the main thread:
 *
 *   IDLE ──wake word──▶ LISTENING ──the model answers──▶ THINKING ──its voice──▶ SPEAKING ──▶ IDLE
 *
 * The wake word is heard on the tablet; from then on the microphone streams
 * into a Gemini Live session, which decides when the person has finished,
 * plans the faces for its answer (one per sentence, through a tool call) and
 * writes and speaks it in its own voice ([Reply]). With `conversation.voice = elevenlabs` in acmo.conf
 * Gemini makes no audio: it hands the whole answer over through [Personality.SAY_TOOL] and ElevenLabs
 * speaks it; that session is new every exchange, with the conversation so far as history. The face is idle
 * while waiting, excited from the wake word until the answer begins, then walks the planned faces as
 * the sentences are heard.
 *
 * One session is kept open across exchanges so that follow-ups remember the
 * conversation; it is dropped after [MEMORY_MS] of quiet. Errors are a sad
 * face and a spoken apology, because the face is the only screen there is.
 *
 * The remote console is the other way in: lines an operator typed, spoken in
 * an ElevenLabs voice ([say]). They queue up and play one after another, or
 * cut in. A line is SPEAKING like a reply is, with the face the operator chose.
 */
class Brain(
    private val face: FaceView,
    /** Android's own text-to-speech: only for the things said when the session cannot. */
    private val speaker: Speaker,
    private val apiKey: String,
    private val scope: CoroutineScope,
    private val apology: String,
    /** The console's voice; null when no ElevenLabs key was built in. */
    private val eleven: ElevenLabs?,
    /** The wheel-control board over USB: every face set here is also written to it. */
    private val robot: RobotLink,
): MicPipeline.Listener, RemoteServer.Host {

    enum class State { BOOTING, IDLE, LISTENING, THINKING, SPEAKING }

    @Volatile var state = State.BOOTING
        private set(value) {
            field = value
            onStateChanged?.invoke(value)
        }

    /** Fires on the main thread whenever [state] changes; the dev bar's mic button watches it. */
    var onStateChanged: ((State) -> Unit)? = null

    /** Main thread: why the last exchange failed (the apology is being spoken), or null as the next one starts. Dev mode shows it. */
    var onError: ((String?) -> Unit)? = null

    @Volatile private var mic: MicPipeline? = null
    @Volatile private var session: LiveSession? = null
    private var sessionExpiring = false
    private var sessionSays = false   // whether [session] answers through the say tool, for the ElevenLabs voice
    private var resumptionHandle: String? = null
    private var lastExchangeAt = 0L

    private var listenJob: Job? = null    // gives up on a wake that leads nowhere
    private var replyJob: Job? = null     // gives up on a model that never answers, or never stops
    private var forgetJob: Job? = null    // closes a quiet session after MEMORY_MS

    // The reply being spoken. Whichever thread sees the reply first creates the player.
    @Volatile private var out: AudioOut? = null
    private var faces: List<Expression> = emptyList()
    private val heard = StringBuilder()
    private val said = StringBuilder()

    // The reply of the exchange in progress.
    @Volatile private var reply: Reply? = null   // read on the socket thread too

    // The conversation so far, for say sessions, which start fresh each exchange: what the person
    // said and ACMO answered, alternately. Forgotten with the conversation, after MEMORY_MS.
    private val turns = ArrayList<String>()
    private var typed = ""   // the dev bar's prompt, which has no input transcript

    // Lines from the console: the one playing, and the ones waiting their turn.
    private val queue = ArrayDeque<Entry>()
    @Volatile private var playing: Entry? = null   // read on the socket thread too
    private var call: Call? = null                 // the ElevenLabs stream of [playing]
    private var nextId = 1
    private var lastFailure: Failure? = null
    private val main = Handler(Looper.getMainLooper())

    /** Whether ACMO listens for its name and talks through Gemini at all; see [setConversation]. */
    private var conversation = true

    /**
     * A Gemini exchange in flight: listening, thinking, or its voice playing. A console
     * line's voice is not it, and neither is the quiet after a failed one.
     */
    private val conversing: Boolean
        get() = state == State.LISTENING || state == State.THINKING ||
            (state == State.SPEAKING && out != null && playing == null)

    fun start(model: Model) {
        mic = MicPipeline(model, this).also { it.start() }
        // A typed prompt or a remote line may still be in flight, or have come and gone, while
        // the model loaded (BOOTING allows both): the microphone joins whatever state that left.
        when (state) {
            State.BOOTING -> goIdle()
            State.IDLE -> mic?.setMode(idleMode())
            else -> mic?.setMode(MicPipeline.Mode.PAUSED)
        }
    }

    /**
     * Listening for "hey ACMO" and talking through Gemini can be switched off -- for a scripted
     * show, when only the console should make ACMO talk. Off, the microphone stays paused, typed
     * prompts are ignored, and a conversation in progress is cut short.
     */
    fun setConversation(on: Boolean) {
        if (conversation == on) return
        conversation = on
        Log.i(TAG, if (on) "conversation on" else "conversation off")
        when {
            on -> if (state == State.IDLE) mic?.setMode(MicPipeline.Mode.WAKE)
            conversing -> {
                interrupt()
                goIdle()
            }
            state == State.IDLE -> mic?.setMode(MicPipeline.Mode.PAUSED)
        }
    }

    /** What the microphone does while ACMO waits: listens for its name, or nothing. */
    private fun idleMode() = if (conversation) MicPipeline.Mode.WAKE else MicPipeline.Mode.PAUSED

    fun stop() {
        listenJob?.cancel()
        replyJob?.cancel()
        forgetJob?.cancel()
        mic?.stop()
        mic = null
        val o = out
        out = null
        o?.cancel()
        dropLines()
        dropReply()
        closeSession()
        speaker.stop()
        state = State.BOOTING
    }

    /** The app left or returned to the foreground. Background microphones are silent on modern Android anyway. */
    fun setForeground(foreground: Boolean) {
        if (mic == null) return
        if (foreground) {
            if (state == State.IDLE) mic?.setMode(idleMode())
        } else {
            val o = out
            out = null
            o?.cancel()
            dropLines()
            dropReply()
            speaker.stop()
            goIdle()
            mic?.setMode(MicPipeline.Mode.PAUSED)
            closeSession()
        }
    }

    /** Dev mode: listen right now, no wake word needed -- or, if already listening, stop. */
    fun toggleListening() {
        if (mic == null || !conversation) return   // no microphone yet (permission, model), or nothing to listen for
        when (state) {
            State.IDLE -> listen()
            State.LISTENING -> {
                mic?.setMode(MicPipeline.Mode.PAUSED)
                goIdle()
            }
            else -> {}
        }
    }

    /** Dev mode: a typed prompt, straight to the model. */
    fun submitText(text: String) {
        val prompt = text.trim()
        if (prompt.isEmpty() || !conversation) return
        // BOOTING is allowed on purpose: a typed prompt is the one way to talk to
        // ACMO on a device with no microphone, or before the model has loaded.
        if (state != State.IDLE && state != State.LISTENING && state != State.BOOTING) return
        listenJob?.cancel()
        mic?.setMode(MicPipeline.Mode.PAUSED)
        state = State.THINKING
        val r = newReply()
        setFace(Expression.EXCITED)
        Log.i(TAG, "typed: \"$prompt\"")
        typed = prompt
        openSession(says = r.elevenVoice).sendText(prompt)
        armReplyTimeout()
    }

    // ---- MicPipeline.Listener (main thread) ----

    override fun onWake() {
        if (state != State.IDLE || !conversation) {
            // The mic flipped itself to STREAM; this state does not want that.
            mic?.setMode(MicPipeline.Mode.PAUSED)
            return
        }
        listen()
    }

    override fun onSpeech() {
        Log.d(TAG, "speech started")
    }

    override fun onNothingHeard() {
        when (state) {
            State.LISTENING -> shrug()
            State.IDLE -> mic?.setMode(idleMode())
            else -> {}
        }
    }

    override fun onMicError(message: String) {
        Log.e(TAG, "microphone: $message")
        setFace(Expression.SAD)
    }

    // ---- listening ----

    private fun listen() {
        state = State.LISTENING
        heard.clear()   // whatever an exchange that came to nothing left behind
        typed = ""
        val r = newReply()
        setFace(Expression.EXCITED)
        val s = openSession(says = r.elevenVoice)
        mic?.sink = s::sendAudio
        mic?.setMode(MicPipeline.Mode.STREAM)
        listenJob?.cancel()
        listenJob = scope.launch {
            delay(MAX_LISTEN_MS)
            if (state == State.LISTENING) shrug()
        }
    }

    /** Nothing usable was heard: a surprised look, then back to waiting. */
    private fun shrug() {
        listenJob?.cancel()
        mic?.setMode(MicPipeline.Mode.PAUSED)
        setFace(Expression.SURPRISED)
        replyJob?.cancel()
        replyJob = scope.launch {
            delay(1500)
            goIdle()
        }
    }

    // ---- the session ----

    /**
     * The session for this exchange: the open one, or a new one that picks up the conversation if it is
     * recent. A [says] session is new every exchange, so the conversation goes into it as history.
     */
    private fun openSession(says: Boolean): LiveSession {
        session?.let { if (!sessionExpiring && sessionSays == says) return it }
        closeSession()
        val handle = if (says) null else resumptionHandle?.takeIf { SystemClock.elapsedRealtime() - lastExchangeAt < MEMORY_MS }
        val listener = SessionListener(says)
        val s = LiveSession(apiKey, Personality.setup(handle, says), listener)
        listener.self = s
        session = s
        sessionSays = says
        sessionExpiring = false
        Log.i(TAG, when {
            says -> "opening a session for the ElevenLabs voice, ${turns.size / 2} earlier exchange(s)"
            handle != null -> "opening a session, continuing the conversation"
            else -> "opening a session"
        })
        s.connect()
        if (says) s.sendHistory(turns)
        return s
    }

    private fun closeSession() {
        val s = session ?: return
        session = null
        sessionExpiring = false
        resumptionHandle = s.resumptionHandle ?: resumptionHandle
        s.close()
    }

    /** The model has started answering: stop listening, start waiting for its voice. */
    private fun replyBegins() {
        if (state == State.LISTENING) {
            listenJob?.cancel()
            mic?.setMode(MicPipeline.Mode.PAUSED)
            state = State.THINKING
        }
        armReplyTimeout()
    }

    private fun armReplyTimeout() {
        replyJob?.cancel()
        replyJob = scope.launch {
            delay(REPLY_TIMEOUT_MS)
            if (state == State.THINKING) fail("no answer within ${REPLY_TIMEOUT_MS / 1000} s")
        }
    }

    /** Callbacks from one session. A session that is no longer [Brain.session] is ignored. */
    private inner class SessionListener(private val says: Boolean) : LiveSession.Listener {
        lateinit var self: LiveSession
        private fun current() = self === session

        override fun onReady() {
            if (current()) Log.i(TAG, "session ready")
        }

        override fun onSay(feelings: List<Expression>, words: String, language: String?) {
            if (!current() || (state != State.LISTENING && state != State.THINKING)) return
            val text = words.trim()
            val asked = heard.trim().toString().ifEmpty { typed }
            Log.i(TAG, "heard: \"$asked\"")
            heard.clear()
            mic?.sink = null
            closeSession()   // its say call stays unanswered, so it never speaks; the next exchange gets a new one
            if (text.isEmpty()) {
                shrug()
                return
            }
            replyBegins()
            faces = feelings
            setFace(feelings.first())
            Log.i(TAG, "faces: ${feelings.joinToString(" ") { it.label }}")
            turns += asked
            turns += text
            reply?.say(text, language)
        }

        override fun onFaces(feelings: List<Expression>) {
            if (!current() || (state != State.LISTENING && state != State.THINKING)) return
            replyBegins()
            faces = feelings
            setFace(feelings.first())
            Log.i(TAG, "faces: ${feelings.joinToString(" ") { it.label }}")
        }

        override fun onAudio(pcm: ByteArray, bytesBefore: Long) {
            // Socket thread. Anything arriving while idle is a reply to something ACMO gave up on.
            if (!current() || says) return   // a say session answers in its tool call; any voice it makes is not wanted
            if (playing != null) return   // a console line has the player; nothing the session sends now is for it
            val st = state
            if (st != State.LISTENING && st != State.THINKING && st != State.SPEAKING) return
            mic?.setMode(MicPipeline.Mode.PAUSED)   // the robot must not hear itself
            val r = reply ?: return
            if (r.audio(pcm)) main.post { if (current() && state == State.LISTENING) replyBegins() }
        }

        override fun onTranscript(text: String, input: Boolean, audioBytes: Long) {
            if (!current()) return
            if (input) {
                heard.append(text)
                return
            }
            said.append(text)
            if (state != State.LISTENING && state != State.THINKING && state != State.SPEAKING) return
            if (playing == null) reply?.transcript(text, audioBytes)
        }

        override fun onTurnComplete(audioBytes: Long) {
            if (!current()) return
            if (says) {
                // A say session that ends a turn is still current only if it never called say.
                if (audioBytes > 0) fail("Gemini answered aloud instead of calling ${Personality.SAY_TOOL}")
                return
            }
            if (audioBytes == 0L) return   // the turn that only planned the faces; the spoken one follows
            if (heard.isNotEmpty()) Log.i(TAG, "heard: \"${heard.trim()}\"")
            if (said.isNotEmpty()) Log.i(TAG, "said: \"${said.trim()}\"")
            heard.clear()
            said.clear()
            if (playing == null) reply?.turnDone() else dropReply()   // a console line has the player
        }

        override fun onInterrupted() {
            if (!current()) return
            Log.i(TAG, "interrupted")
            if (playing != null) return
            dropReply()
            out?.cancel()
        }

        override fun onGoAway(timeLeftMs: Long) {
            if (!current()) return
            Log.i(TAG, "session expiring in $timeLeftMs ms")
            sessionExpiring = true
            if (state == State.IDLE) closeSession()
        }

        override fun onClosed(failure: String?) {
            if (!current()) return
            resumptionHandle = self.resumptionHandle ?: resumptionHandle
            session = null
            if (failure == null) return
            Log.w(TAG, "session lost: $failure")
            if (self.resumed && !self.ready && state == State.LISTENING) {
                // A stale handle, most likely. Once more, from scratch.
                resumptionHandle = null
                val s = openSession(says = false)
                mic?.sink = s::sendAudio
                return
            }
            if (conversing) fail("Gemini session lost: $failure")   // a console line playing over an idle session is not a lost reply
        }
    }

    // ---- the voice ----

    /** A new exchange: whatever was left of the last reply is forgotten. */
    private fun newReply(): Reply {
        dropReply()
        onError?.invoke(null)
        // The voice acmo.conf asks for. No switch to Gemini's voice after a 429: that exchange fails, and so
        // does the next, until ElevenLabs answers again (the settings card shows it).
        val elevenVoice = ELEVEN_VOICE && eleven != null
        // Its connection opens while the person talks, not after: ~0.3-1 s on the tablet's Wi-Fi.
        if (elevenVoice) eleven?.warm()
        return Reply(elevenVoice).also { reply = it }
    }

    /** Forgets the reply in progress, and stops ElevenLabs saying it. The players are the caller's to stop. */
    private fun dropReply() {
        reply?.drop()
        reply = null
    }

    /**
     * One reply on its way out, in one of two voices.
     *
     * Gemini's own ([elevenVoice] false): its audio plays as it arrives, and the planned faces change as
     * its transcript finishes each sentence.
     *
     * ElevenLabs' ([elevenVoice] true): Gemini hands the whole answer over through [Personality.SAY_TOOL]
     * and makes no audio; [say] sends it to ElevenLabs as one line, so eleven_v3 voices it with the whole
     * answer in view, and the planned faces change where each sentence begins. There is no fallback: if
     * ElevenLabs fails, the exchange fails, with the usual apology.
     *
     * Main thread, apart from [audio].
     */
    private inner class Reply(val elevenVoice: Boolean) {
        // Gemini's voice: its player, and the faces cued before the player existed. Guarded by the Reply.
        private var gemini: AudioOut? = null
        private val geminiCues = ArrayList<Pair<Long, Expression>>()
        private var geminiFace = 0

        private var call: Call? = null   // the ElevenLabs line downloading
        @Volatile private var dropped = false

        /** Some of Gemini's audio. Socket thread. Returns whether it is the first. */
        fun audio(pcm: ByteArray): Boolean = synchronized(this) {
            if (dropped || elevenVoice) return false
            gemini?.let {
                it.play(pcm)
                return false
            }
            val o = player()
            gemini = o
            geminiCues.forEach { cueGemini(o, it) }
            geminiCues.clear()
            o.play(pcm)
            true
        }

        /** A few words of Gemini's transcript; [audioBytes] of its audio had come with them. */
        fun transcript(words: String, audioBytes: Long) {
            if (dropped || elevenVoice) return
            // The next sentence gets the next planned face once the audio has got there.
            if (Sentence.endsIn(words) && geminiFace + 1 < faces.size) {
                val cue = audioBytes + CUE_LEAD_BYTES to faces[++geminiFace]
                synchronized(this) { gemini?.let { cueGemini(it, cue) } ?: geminiCues.add(cue) }
            }
        }

        /** Gemini's spoken turn is over. */
        fun turnDone() {
            if (dropped || elevenVoice) return
            val o = synchronized(this) { gemini }
            if (o != null) o.finish() else fail("no audio for the reply")
        }

        /**
         * Gemini's whole answer, for the ElevenLabs voice, in [language]: the ISO 639-1 code Gemini tagged it
         * with, or null for ElevenLabs to tell from the text.
         */
        fun say(text: String, language: String?) {
            if (dropped) return
            val el = eleven ?: return fail("no ElevenLabs key")
            val o = player()
            // The first sentence's face is on already; each one after it, where ElevenLabs gets to it.
            val cues = FaceCues(Sentence.pauses(text).mapIndexedNotNull { i, at -> faces.getOrNull(1 + i)?.let { FaceTag("", at, it) } })
            // The language is logged with the text, so a code that does not match the words shows in logcat.
            Log.i(TAG, "reply in the ElevenLabs voice, language ${language ?: "not named"}: \"$text\"")
            call = el.stream(text, language = language, sink = object : ElevenLabs.Sink {
                override fun timed(atByte: LongArray) {
                    for (c in cues.feed(atByte)) cueVoice(o, c.atByte, c.feeling)
                }

                override fun play(pcm: ByteArray) = o.play(pcm)

                override fun finish() {
                    main.post {
                        if (dropped) return@post
                        call = null
                        o.finish()
                    }
                }

                override fun fail(message: String) {
                    main.post { if (!dropped) this@Brain.fail(message) }
                }
            })
        }

        fun drop() {
            dropped = true
            call?.cancel()
            call = null
        }

        private fun cueVoice(o: AudioOut, atByte: Long, feeling: Expression) {
            Log.i(TAG, "reply: cue ${feeling.label} at ${atByte / AudioOut.BYTES_PER_MS} ms")
            o.cue(atByte) { if (out === o && state == State.SPEAKING) setFace(feeling) }
        }

        private fun cueGemini(o: AudioOut, cue: Pair<Long, Expression>) {
            o.cue(cue.first) { if (out === o && state == State.SPEAKING) setFace(cue.second) }
        }
    }

    private fun player(): AudioOut {
        out?.let { return it }
        synchronized(this) {
            out?.let { return it }
            return AudioOut(onStart = ::onSpeechStart, onFinish = ::onSpeechEnd, onLevel = ::onSpeechLevel).also { out = it }
        }
    }

    private fun onSpeechStart(o: AudioOut) {
        if (o !== out) return
        if (state == State.LISTENING || state == State.THINKING) {
            replyBegins()
            state = State.SPEAKING
            if (faces.isEmpty()) setFace(Expression.HAPPY)   // it spoke without planning faces
        }
        playing?.let { Log.i(TAG, "line #${it.id} playing") }
        face.setSpeaking(true)
        // A reply has a fixed limit; a line from the console gets one that fits its length.
        val limit = playing?.let { LINE_GRACE_MS + LINE_MS_PER_CHAR * it.line.text.length } ?: MAX_SPEAK_MS
        replyJob?.cancel()
        replyJob = scope.launch {
            delay(limit)
            if (state == State.SPEAKING && out === o) {
                Log.w(TAG, "${playing?.let { "line #${it.id}" } ?: "the reply"} ran long; cutting it off")
                o.cancel()
            }
        }
    }

    /** The voice heard has gone silent (0), quiet (1) or loud (2): the mouth follows. */
    private fun onSpeechLevel(o: AudioOut, level: Int) {
        if (o !== out) return
        face.setMouthLevel(level)
    }

    private fun onSpeechEnd(o: AudioOut) {
        if (o !== out) return
        out = null
        face.setSpeaking(false)
        if (state != State.SPEAKING) return
        if (playing != null) {
            lineEnded()
        } else {
            lastExchangeAt = SystemClock.elapsedRealtime()
            goIdle()
        }
    }

    // ---- lines from the console (RemoteServer.Host, main thread) ----

    override fun say(line: Line, now: Boolean): Said {
        val entry = Entry(nextId++, line)
        if (now) {
            interrupt()
            queue.addFirst(entry)
            playNext()
            return Said(entry.id, 0)
        }
        val ahead = queue.size + (if (playing != null) 1 else 0)
        queue.addLast(entry)
        if (state == State.IDLE || state == State.BOOTING) playNext()
        return Said(entry.id, ahead)
    }

    /**
     * The face was tapped: if ACMO is answering or speaking -- a reply or a console line -- it stops,
     * with the sentences still on their way to ElevenLabs and the console's queue. Otherwise nothing.
     */
    fun stopTalking() {
        if (state != State.THINKING && state != State.SPEAKING) return
        Log.i(TAG, "tapped")
        hush()
    }

    /** Be quiet: whatever is playing stops, the queue is forgotten, and ACMO waits for its name. */
    override fun hush() {
        Log.i(TAG, "hush")
        interrupt()
        queue.clear()
        idle()
    }

    override fun snapshot(): Snapshot = Snapshot(state, face.expression, playing, queue.toList(), lastFailure)

    /**
     * Shows [e] on the screen and, at the same time, sends it to the robot over USB serial.
     * The face already showing is not set again, so the board never gets the same line twice in a row.
     */
    private fun setFace(e: Expression) {
        if (e == face.expression) return
        face.setExpression(e)
        robot.face(e)
    }

    /** Cancels the remote line playing and forgets the ones waiting. */
    private fun dropLines() {
        call?.cancel()
        call = null
        queue.clear()
        playing = null
    }

    /** Cuts off whatever ACMO is doing -- a remote line, or a conversation -- without deciding what comes next. */
    private fun interrupt() {
        val wasConversing = conversing   // read before the player and the jobs are gone
        listenJob?.cancel()
        replyJob?.cancel()
        mic?.sink = null
        mic?.setMode(MicPipeline.Mode.PAUSED)
        val o = out
        out = null
        o?.cancel()
        call?.cancel()
        call = null
        dropReply()
        speaker.stop()
        faces = emptyList()
        face.setSpeaking(false)
        if (wasConversing) {
            // Dropping the socket is what keeps the model's late audio out of the player. The
            // resumption handle survives, so the next "hey ACMO" still remembers the conversation.
            Log.i(TAG, "interrupting the conversation")
            closeSession()
            heard.clear()
            said.clear()
        }
        playing = null
    }

    /** Speaks the next line from the console, or goes idle when there is none. */
    private fun playNext() {
        val entry = queue.removeFirstOrNull() ?: run {
            idle()
            return
        }
        val voice = eleven ?: run {
            // Unreachable from the server, which answers 503 without a key.
            lastFailure = Failure(entry.id, "no ElevenLabs key")
            idle()
            return
        }
        listenJob?.cancel()
        replyJob?.cancel()
        mic?.sink = null
        mic?.setMode(MicPipeline.Mode.PAUSED)
        playing = entry   // first: from here the session's audio is turned away, so a late reply cannot make this line's player
        out?.let {   // a reply that slipped in late; it would swallow this line's audio
            out = null
            it.cancel()
        }
        dropReply()
        faces = emptyList()
        lastFailure = null
        state = State.SPEAKING
        // The operator's face until the first face tag -- or that tag's face, if only tags come before it:
        // the v3 model takes a second or two to start, and the face should not flip when it does.
        val text = entry.line.text
        val tags = Tags.faces(text)
        val opening = Tags.opening(text) ?: entry.line.feeling
        setFace(opening)
        Log.i(TAG, "line #${entry.id} (${opening.label}): \"$text\"")
        // The player is made here, on the main thread, so the socket thread only ever feeds this one.
        val o = player()
        val cues = FaceCues(tags)
        call = voice.stream(text, sink = object : ElevenLabs.Sink {
            private var fed = 0   // characters timed so far; OkHttp's thread only

            override fun timed(atByte: LongArray) {
                fed += atByte.size
                // OkHttp's thread. A cue is registered before the audio it points into reaches the player,
                // and guarded by identity: a stopped line's cue must never touch the next line's face.
                for (c in cues.feed(atByte)) {
                    Log.i(TAG, "line #${entry.id}: cue ${c.feeling.label} at ${c.atByte / AudioOut.BYTES_PER_MS} ms")
                    o.cue(c.atByte) { if (playing === entry) setFace(c.feeling) }
                }
            }

            override fun play(pcm: ByteArray) = o.play(pcm)

            override fun finish() {
                // Still OkHttp's thread, like feed(): the counts are only ever touched there. ElevenLabs times one entry
                // per code point; if that ever changes, the cues are off, and this is the line that says so.
                val expected = text.codePointCount(0, text.length)
                if (fed != expected) Log.w(TAG, "line #${entry.id}: ElevenLabs timed $fed characters of $expected; the cues may be off")
                if (cues.pending > 0) Log.w(TAG, "line #${entry.id}: ${cues.pending} face tag(s) never reached")
                o.finish()
            }

            override fun fail(message: String) {
                main.post { lineFailed(entry, o, message) }
            }
        })
    }

    /** The last byte of the line has been heard. */
    private fun lineEnded() {
        val entry = playing ?: return
        Log.i(TAG, "line #${entry.id} done")
        playing = null
        call?.cancel()   // a stream still running into a cancelled player (the watchdog, a dead AudioTrack)
        call = null
        playNext()
    }

    /** ElevenLabs could not deliver the line: a sad face for a moment, then on with the queue. */
    private fun lineFailed(entry: Entry, o: AudioOut, message: String) {
        if (entry !== playing) return
        Log.e(TAG, "line #${entry.id} failed: $message")
        lastFailure = Failure(entry.id, message)
        if (out === o) out = null
        o.cancel()
        call = null
        playing = null
        face.setSpeaking(false)
        setFace(Expression.SAD)
        replyJob?.cancel()
        replyJob = scope.launch {
            delay(FAIL_PAUSE_MS)
            playNext()
        }
    }

    // ---- failure, and back to idle ----

    private fun fail(why: String) {
        Log.e(TAG, "conversation failed: $why")
        onError?.invoke(why)
        listenJob?.cancel()
        replyJob?.cancel()
        mic?.setMode(MicPipeline.Mode.PAUSED)
        dropReply()
        val o = out
        out = null
        o?.cancel()
        face.setSpeaking(false)
        setFace(Expression.SAD)
        // Kept in replyJob so a line cutting in can stop the apology from going idle underneath it.
        replyJob = scope.launch {
            try {
                speaker.speak(apology, "en")
            } catch (_: Exception) {
            }
            if (isActive) goIdle()
        }
    }

    /** Back to waiting for the wake word -- unless the console has lines waiting, which come first. */
    private fun goIdle() {
        if (queue.isNotEmpty()) playNext() else idle()
    }

    private fun idle() {
        listenJob?.cancel()
        replyJob?.cancel()
        state = State.IDLE
        faces = emptyList()
        playing = null
        face.setSpeaking(false)
        setFace(Expression.IDLE)
        mic?.sink = null
        mic?.setMode(idleMode())
        if (sessionExpiring) closeSession()
        forgetJob?.cancel()
        forgetJob = scope.launch {
            delay(MEMORY_MS)
            if (state == State.IDLE) {
                closeSession()
                resumptionHandle = null
                turns.clear()
                Log.i(TAG, "forgot the conversation")
            }
        }
    }

    companion object {
        private const val TAG = "Brain"

        /** Whether the conversation speaks in the ElevenLabs voice rather than Gemini's own (acmo.conf). */
        val ELEVEN_VOICE: Boolean = when (val v = AcmoConfig.string("conversation.voice")) {
            "gemini" -> false
            "elevenlabs" -> true
            else -> error("conversation.voice must be gemini or elevenlabs, not \"$v\"")
        }

        /** How long ACMO keeps the thread of a conversation after the last exchange. */
        val MEMORY_MS: Long = AcmoConfig.long("brain.memory_ms")

        /** From the wake word, how long the person may take before ACMO gives up. */
        val MAX_LISTEN_MS: Long = AcmoConfig.long("brain.max_listen_ms")

        /** From the model's first sign of an answer, how long its voice may take to start. */
        val REPLY_TIMEOUT_MS: Long = AcmoConfig.long("brain.reply_timeout_ms")

        /** No reply is this long; if one is, the socket has stopped saying so. */
        const val MAX_SPEAK_MS = 90_000L

        /**
         * A line from the console may play this long plus [LINE_MS_PER_CHAR] for each of its
         * characters. Speech is 70-100 ms a character; the budget is generous because it only
         * has to catch a stuck player -- a stalled stream is already ended by ElevenLabs' read
         * timeout. The longest line (2 000 characters) gets 310 s.
         */
        const val LINE_GRACE_MS = 10_000L
        const val LINE_MS_PER_CHAR = 150L

        /** How long the sad face stays after a remote line fails, before the next one. */
        const val FAIL_PAUSE_MS = 1500L

        /**
         * The transcript runs about a second ahead of the audio it describes,
         * so a sentence that ends in a transcript chunk ends in the audio about
         * this much later. Tune it if the face changes early or late.
         */
        const val CUE_LEAD_BYTES = 1000 * AudioOut.BYTES_PER_MS
    }
}
