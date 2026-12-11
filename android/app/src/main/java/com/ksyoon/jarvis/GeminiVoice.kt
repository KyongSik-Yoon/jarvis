package com.ksyoon.jarvis

import android.content.Context
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.min

/**
 * Gemini 목소리(온라인)로 말한다. [Speaker] 가 켜져 있으면 이쪽으로 보낸다.
 *
 * SSE(`:streamGenerateContent?alt=sse`)로 도착하는 PCM 청크를 [PcmStreamBuffer] 에 짧은 초기 프리버퍼만 쌓은 뒤
 * [AudioTrack] 으로 곧바로 흘려보내, 긴 답변도 전체 합성을 기다리지 않고 첫 조각 도착 직후 말하기 시작한다.
 * 여러 조각으로 나뉜 긴 답은 최대 [PARALLEL] 개를 동시에 요청해 앞 조각이 재생되는 동안 뒤 조각을 미리 받아 둔다.
 *
 * 짧은 조각([CACHE_CHARS] 자 이하 — 폰이 스스로 하는 고정 문구들)은 스트리밍 재생과 동시에 모은 소리를
 * 정상 완료 시 저장해 두고 다음부터 바로 쓴다.
 *
 * 재생 시작 전 한 조각이라도 못 만들면 그 말(아직 못 한 부분)은 기기 목소리로 넘기고, [COOL_MS] 동안은 Gemini 를 부르지 않는다.
 * 말들은 들어온 차례대로 하나씩 한다(기기 목소리로 넘긴 말이 끝나야 다음 말).
 */
object GeminiVoice {
    private const val PREFS = "gemini"
    private const val KEY_ALIAS = "gemini-api-key"
    private const val PREF_KEYS = "keys"
    private const val PREF_LEGACY_KEY = "key"
    private const val PREF_CUSTOM_PRESETS = "custom_presets"
    private const val PREF_TEMPERATURE = "temperature"
    private const val PARALLEL = 3
    private const val COOL_MS = 60_000L
    private const val CONNECT_MS = 5_000
    /** 이만큼 아무것도 오지 않으면 끊긴 것으로 본다. */
    private const val SILENCE_MS = 15_000
    /** 한 조각의 시작 또는 다음 청크를 기다리는 가장 긴 시간. */
    private const val PIECE_LIMIT_MS = 40_000L
    /** 짧은 고정 문구·알림만 디스크에 캐시해 두고, 일회성 긴 답은 저장하지 않는다. */
    private const val CACHE_CHARS = 120
    private const val CACHE_FILES = 300
    /**
     * 새 AudioTrack 시작 시 유휴 상태 블루투스 A2DP·앰프·노이즈 게이트가 완전히 깨어나고
     * 첫 음절 앞에 자연스러운 여백을 두기 위한 비가청 워밍업 길이(ms).
     * - [LEAD_IN_IDLE_MS]: 캐시 히트 등으로 곧바로 재생할 때 쓰는 유휴 깨우기 여백.
     * - [LEAD_IN_PREWARM_TAIL_MS]: HTTP 대기 중 이미 선행 워밍업을 흘려보낸 뒤 첫 음성 직전에 얹는 짧은 여백.
     * - [LEAD_IN_AFTER_EARCON_MS]: 직전에 신호음(earcon)이 울려 경로가 이미 열려 있을 때의 여백.
     */
    private const val LEAD_IN_IDLE_MS = 650
    private const val LEAD_IN_PREWARM_TAIL_MS = 180
    private const val LEAD_IN_AFTER_EARCON_MS = 250

    private val main = Handler(Looper.getMainLooper())
    private val statusWatchers = mutableSetOf<() -> Unit>()
    private val keyLock = Any()
    private val keyPool = GeminiKeyPool()
    private val sealedKeys = LinkedHashMap<String, String>()
    @Volatile private var keysLoaded = false
    private val keySeq = AtomicInteger()

    /** 키 추가 결과: 새로 저장된 키 끝 4자리 목록, 중복 수, 형식 오류 수. */
    data class AddKeysResult(val addedTails: List<String>, val duplicated: Int, val invalid: Int)

    /** 마지막 Gemini 실패로 기기 목소리로 넘어간 이유(성공하면 null). UI 상태 줄 안내용. */
    @Volatile var lastFallback: String? = null
        private set

    fun watchStatus(w: () -> Unit) {
        synchronized(statusWatchers) { statusWatchers += w }
    }

    fun unwatchStatus(w: () -> Unit) {
        synchronized(statusWatchers) { statusWatchers -= w }
    }

    private fun notifyStatus() {
        val copy = synchronized(statusWatchers) { statusWatchers.toList() }
        if (copy.isNotEmpty()) main.post { copy.forEach { it() } }
    }

    private fun setFallback(reason: String?) {
        if (lastFallback == reason) return
        lastFallback = reason
        notifyStatus()
    }

    // ── 설정 (다중 API 키 풀 · 기존 단일 키 자동 마이그레이션) ──────

    private fun ensureLoaded(ctx: Context) {
        if (keysLoaded) return
        synchronized(keyLock) {
            if (keysLoaded) return
            val p = prefs(ctx)
            val raw = p.getString(PREF_KEYS, null)
            val metas = ArrayList<GeminiKeyMeta>()
            sealedKeys.clear()
            if (raw != null) {
                runCatching {
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val id = obj.optString("id")
                        val tail = obj.optString("tail")
                        val sealed = obj.optString("sealed")
                        val endpoint = GeminiEndpoint.of(obj.optString("endpoint").ifEmpty { null })
                        if (id.isNotEmpty() && sealed.isNotEmpty()) {
                            sealedKeys[id] = sealed
                            metas += GeminiKeyMeta(id, tail.ifEmpty { "????" }, endpoint)
                        }
                    }
                }
            } else {
                // 기존 단일 키("key")가 있으면 그대로 다중 키 목록으로 마이그레이션한다.
                val legacy = p.getString(PREF_LEGACY_KEY, null)
                if (!legacy.isNullOrEmpty()) {
                    val tail = runCatching { GeminiKeyPool.tailOf(Vault.unseal(KEY_ALIAS, legacy)) }.getOrDefault("????")
                    val id = "k-legacy"
                    sealedKeys[id] = legacy
                    metas += GeminiKeyMeta(id, tail)
                    persistLocked(ctx, metas)
                    p.edit().remove(PREF_LEGACY_KEY).apply()
                }
            }
            keyPool.replaceAll(metas)
            keysLoaded = true
        }
    }

    private fun persistLocked(ctx: Context, metas: List<GeminiKeyMeta>) {
        val arr = JSONArray()
        for (m in metas) {
            val sealed = sealedKeys[m.id] ?: continue
            arr.put(
                JSONObject()
                    .put("id", m.id)
                    .put("tail", m.tail)
                    .put("endpoint", m.endpoint.id)
                    .put("sealed", sealed),
            )
        }
        prefs(ctx).edit().putString(PREF_KEYS, arr.toString()).apply()
    }

    private fun unsealKey(ctx: Context, id: String): String? {
        ensureLoaded(ctx)
        val sealed = synchronized(keyLock) { sealedKeys[id] } ?: return null
        return runCatching { Vault.unseal(KEY_ALIAS, sealed) }.getOrNull()
    }

    /** 보고 알림 요약 등 보조 Gemini 텍스트 호출용: 현재 가용한 키들을 활성 우선순위로 돌려준다(평문 키는 로그에 남기지 않는다). */
    internal fun availableCredentials(ctx: Context): List<Pair<GeminiEndpoint, String>> {
        ensureLoaded(ctx)
        val now = SystemClock.elapsedRealtime()
        val states = keyPool.states(now)
        if (states.isEmpty()) return emptyList()
        val activeIdx = states.indexOfFirst { it.active }.coerceAtLeast(0)
        val ordered = (0 until states.size).map { states[(activeIdx + it) % states.size] }
        val usable = ordered.filter { it.coolingMs == 0L }.ifEmpty { ordered }
        val out = ArrayList<Pair<GeminiEndpoint, String>>(usable.size)
        for (s in usable) {
            val plain = unsealKey(ctx, s.id) ?: continue
            out += s.endpoint to plain
        }
        return out
    }

    fun hasKey(ctx: Context): Boolean {
        ensureLoaded(ctx)
        return !keyPool.isEmpty()
    }

    fun keyCount(ctx: Context): Int {
        ensureLoaded(ctx)
        return keyPool.size()
    }

    fun activeKeyTail(ctx: Context): String? {
        ensureLoaded(ctx)
        return keyPool.activeMeta()?.tail
    }

    fun activeKeyEndpoint(ctx: Context): GeminiEndpoint? {
        ensureLoaded(ctx)
        return keyPool.activeMeta()?.endpoint
    }

    fun keyStates(ctx: Context): List<GeminiKeyState> {
        ensureLoaded(ctx)
        return keyPool.states(SystemClock.elapsedRealtime())
    }

    /** 하나 이상의 키를 추가한다(줄바꿈·쉼표 구분 지원). 중복 키는 건너뛰고 새 키가 들어가면 Gemini 를 켠다. */
    fun addKeys(ctx: Context, raw: String, endpoint: GeminiEndpoint = GeminiEndpoint.AI_STUDIO): AddKeysResult {
        ensureLoaded(ctx)
        val parsed = GeminiKeyPool.parseInput(raw)
        if (parsed.valid.isEmpty()) return AddKeysResult(emptyList(), 0, parsed.invalid)
        val addedTails = ArrayList<String>()
        var duplicated = 0
        synchronized(keyLock) {
            val existingPlain = HashSet<String>()
            for (sealed in sealedKeys.values) {
                runCatching { Vault.unseal(KEY_ALIAS, sealed) }.getOrNull()?.let { existingPlain += it }
            }
            val metas = keyPool.states(SystemClock.elapsedRealtime()).map { GeminiKeyMeta(it.id, it.tail, it.endpoint) }.toMutableList()
            for (plain in parsed.valid) {
                if (plain in existingPlain) {
                    duplicated++
                    continue
                }
                val id = "k-${System.currentTimeMillis()}-${keySeq.incrementAndGet()}"
                val tail = GeminiKeyPool.tailOf(plain)
                sealedKeys[id] = Vault.seal(KEY_ALIAS, plain)
                metas += GeminiKeyMeta(id, tail, endpoint)
                existingPlain += plain
                addedTails += tail
            }
            if (addedTails.isNotEmpty()) {
                persistLocked(ctx, metas)
                keyPool.replaceAll(metas)
                prefs(ctx).edit().putBoolean("on", true).apply()
                networkCoolUntil = 0L
                lastFallback = null
            }
        }
        if (addedTails.isNotEmpty()) {
            clearCache(ctx)
            notifyStatus()
        }
        return AddKeysResult(addedTails, duplicated, parsed.invalid)
    }

    /** 키 하나를 추가한다(기존 호출 호환). 키 원문은 로그에 남기지 않는다. */
    fun saveKey(ctx: Context, key: String, endpoint: GeminiEndpoint = GeminiEndpoint.AI_STUDIO) {
        addKeys(ctx, key, endpoint)
    }

    /** 등록된 키 하나의 API 경로(AI Studio ↔ Vertex AI)를 바꾸고 쿨다운을 푼다. */
    fun setKeyEndpoint(ctx: Context, id: String, endpoint: GeminiEndpoint): Boolean {
        ensureLoaded(ctx)
        var changed = false
        synchronized(keyLock) {
            val metas = keyPool.states(SystemClock.elapsedRealtime()).map {
                if (it.id == id) {
                    changed = it.endpoint != endpoint
                    GeminiKeyMeta(it.id, it.tail, endpoint)
                } else {
                    GeminiKeyMeta(it.id, it.tail, it.endpoint)
                }
            }
            if (changed) {
                keyPool.replaceAll(metas)
                keyPool.prioritize(id)
                persistLocked(ctx, keyPool.orderedMetas())
                networkCoolUntil = 0L
                lastFallback = null
            }
        }
        if (changed) {
            clearCache(ctx)
            notifyStatus()
        }
        return changed
    }

    /** 특정 키 하나만 지운다. 남은 키가 없으면 Gemini 도 끈다. */
    fun removeKey(ctx: Context, id: String): String? {
        ensureLoaded(ctx)
        var removedTail: String? = null
        synchronized(keyLock) {
            val metas = keyPool.states(SystemClock.elapsedRealtime()).map { GeminiKeyMeta(it.id, it.tail, it.endpoint) }.toMutableList()
            val idx = metas.indexOfFirst { it.id == id }
            if (idx >= 0) {
                removedTail = metas.removeAt(idx).tail
                sealedKeys.remove(id)
                persistLocked(ctx, metas)
                keyPool.replaceAll(metas)
                if (metas.isEmpty()) prefs(ctx).edit().putBoolean("on", false).apply()
            }
        }
        if (removedTail != null) notifyStatus()
        return removedTail
    }

    /** 저장된 모든 키를 지우고 끈다. */
    fun forgetKey(ctx: Context) {
        synchronized(keyLock) {
            sealedKeys.clear()
            keyPool.replaceAll(emptyList())
            keysLoaded = true
            prefs(ctx).edit().remove(PREF_KEYS).remove(PREF_LEGACY_KEY).putBoolean("on", false).apply()
            networkCoolUntil = 0L
            lastFallback = null
        }
        notifyStatus()
    }

    /** 선택한 키를 먼저 쓰도록 맨 앞으로 올리고 디스크에도 저장해 앱 재시작 후에도 유지한다. */
    fun prioritizeKey(ctx: Context, id: String): Boolean {
        ensureLoaded(ctx)
        val ok = synchronized(keyLock) {
            keyPool.prioritize(id).also { moved ->
                if (moved) {
                    persistLocked(ctx, keyPool.orderedMetas())
                    networkCoolUntil = 0L
                    lastFallback = null
                }
            }
        }
        if (ok) {
            clearCache(ctx)
            notifyStatus()
        }
        return ok
    }

    /** 디스크에 저장된 짧은 음성 PCM 캐시를 비운다(키 교체·우선순위 변경 시 구 캐시 잔류 방지). */
    fun clearCache(ctx: Context) {
        runCatching { File(ctx.applicationContext.cacheDir, "gemini-voice").listFiles()?.forEach { it.delete() } }
    }

    fun isOn(ctx: Context): Boolean {
        ensureLoaded(ctx)
        return prefs(ctx).getBoolean("on", false) && !keyPool.isEmpty()
    }

    fun setOn(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("on", on).apply()
        if (on) {
            networkCoolUntil = 0L
            keyPool.clearCooldowns()
        }
        notifyStatus()
    }

    fun customPresets(ctx: Context): List<GeminiPreset> =
        GeminiTts.parseCustomPresets(prefs(ctx).getString(PREF_CUSTOM_PRESETS, null))

    /** 사용자 등록 커스텀 보이스를 상단에, 공개 프리빌트 보이스를 아래에 합쳐 돌려준다. */
    fun allPresets(ctx: Context): List<GeminiPreset> = customPresets(ctx) + GeminiTts.PRESETS

    /** 본인 프로젝트의 Gemini 커스텀 보이스 ID(`voice_...`)를 추가·갱신하고 바로 선택한다. */
    fun addCustomPreset(ctx: Context, voiceId: String, label: String?, defaultDsp: VoiceDspMode): GeminiPreset? {
        val added = GeminiTts.customPreset(voiceId, label, defaultDsp) ?: return null
        val updated = customPresets(ctx).filterNot { it.voice == added.voice } + added
        prefs(ctx).edit()
            .putString(PREF_CUSTOM_PRESETS, GeminiTts.serializeCustomPresets(updated))
            .putString("preset", added.id)
            .putString("dsp", added.defaultDsp.id)
            .apply()
        networkCoolUntil = 0L
        notifyStatus()
        return added
    }

    /** 등록해 둔 커스텀 보이스 하나를 삭제한다. 현재 선택 중이면 기본 프리셋으로 돌아간다. */
    fun removeCustomPreset(ctx: Context, id: String): Boolean {
        val current = customPresets(ctx)
        val updated = current.filterNot { it.id == id }
        if (updated.size == current.size) return false
        val editor = prefs(ctx).edit().putString(PREF_CUSTOM_PRESETS, GeminiTts.serializeCustomPresets(updated))
        if (prefs(ctx).getString("preset", null) == id) {
            editor.putString("preset", GeminiTts.DEFAULT_PRESET.id)
            editor.putString("dsp", GeminiTts.DEFAULT_PRESET.defaultDsp.id)
        }
        editor.apply()
        notifyStatus()
        return true
    }

    fun preset(ctx: Context): GeminiPreset = GeminiTts.preset(prefs(ctx).getString("preset", null), customPresets(ctx))

    fun setPreset(ctx: Context, id: String) {
        val p = GeminiTts.preset(id, customPresets(ctx))
        // 프리셋을 바꿀 때는 그 프리셋에 맞춰 둔 기본 DSP(원음 / HUD Light / HUD Full)도 함께 맞춘다.
        prefs(ctx).edit().putString("preset", p.id).putString("dsp", p.defaultDsp.id).apply()
        networkCoolUntil = 0L
        notifyStatus()
    }

    fun dspMode(ctx: Context): VoiceDspMode {
        val saved = prefs(ctx).getString("dsp", null)
        return if (saved != null) VoiceDspMode.of(saved) else preset(ctx).defaultDsp
    }

    fun setDspMode(ctx: Context, mode: VoiceDspMode) {
        prefs(ctx).edit().putString("dsp", mode.id).apply()
        notifyStatus()
    }

    fun model(ctx: Context): GeminiModel = GeminiModel.of(prefs(ctx).getString("model", null))

    fun setModel(ctx: Context, model: GeminiModel) {
        prefs(ctx).edit().putString("model", model.id).apply()
        networkCoolUntil = 0L
        notifyStatus()
    }

    /** Gemini TTS 샘플링 온도(기본 1.0, 0.0~2.0). 낮을수록 높낮이·억양 편차가 줄어든다. */
    fun temperature(ctx: Context): Float =
        GeminiTts.clampTemperature(prefs(ctx).getFloat(PREF_TEMPERATURE, GeminiTts.TEMPERATURE_DEFAULT))

    fun setTemperature(ctx: Context, value: Float): Float {
        val clamped = GeminiTts.clampTemperature(value)
        prefs(ctx).edit().putFloat(PREF_TEMPERATURE, clamped).apply()
        networkCoolUntil = 0L
        notifyStatus()
        return clamped
    }

    /** 지금 Gemini 로 말할지: 켜져 있고, 네트워크 쿨다운이 아니며, 쓸 수 있는 키가 하나 이상 남아 있다. */
    fun ready(ctx: Context): Boolean {
        ensureLoaded(ctx)
        val now = SystemClock.elapsedRealtime()
        return isOn(ctx) && now >= networkCoolUntil && keyPool.hasAvailable(now)
    }

    /** 키 문제가 아닌 네트워크·서버 장애 시 잠시 쉬는 시각. */
    @Volatile private var networkCoolUntil = 0L

    /** 사용자가 직접 들어 보겠다고 했다: 모든 키와 네트워크 쿨다운을 풀어 다시 시도한다. */
    fun retryNow() {
        networkCoolUntil = 0L
        keyPool.clearCooldowns()
        setFallback(null)
    }

    private fun prefs(ctx: Context) = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ── 말하기 ────────────────────────────────────────────

    private class Item(
        val text: String,
        val lead: Earcon?,
        val onDone: ((Boolean) -> Unit)?,
        val deferOnFocusBusy: Boolean = false,
        val onDeferred: ((android.media.AudioFocusRequest?) -> Unit)? = null,
        val transient: Boolean = false,
        val queuedAt: Long = SystemClock.elapsedRealtime(),
    )

    /** 지금 하는 말 하나. [Speaker.stop] 이 끊을 수 있게 연결·스트림·재생기를 들고 있다. */
    private class Job {
        @Volatile var cancelled = false
        @Volatile var deferred = false
        @Volatile var deferredFocus: android.media.AudioFocusRequest? = null
        @Volatile var track: AudioTrack? = null
        val connections: MutableSet<HttpURLConnection> = Collections.synchronizedSet(HashSet())
        val streams: MutableSet<PcmStreamBuffer> = Collections.synchronizedSet(HashSet())

        /** 만들던 요청을 끊는다(남은 말은 기기 목소리로 넘길 수 있게 [cancelled] 는 그대로). */
        fun hangUp() = synchronized(connections) { connections.toList() }.forEach { runCatching { it.disconnect() } }

        fun cancel() {
            cancelled = true
            hangUp()
            synchronized(streams) { streams.toList() }.forEach { it.cancel() }
            // 멈추고 비운 뒤 stop: stop 은 쓰기에서 막혀 있는 재생 스레드를 풀어 준다.
            track?.let { runCatching { it.pause(); it.flush(); it.stop() } }
        }
    }

    private val items = LinkedBlockingQueue<Item>()
    private val pending = AtomicInteger()
    private val cacheWrites = AtomicInteger()
    /** 완료된 스트리밍 조각의 실측 속도를 학습해 다음 조각의 자막 추정 오차를 줄인다. */
    private val speechRateTracker = SpeechRateTracker()
    /** 매 발화마다 스레드 풀을 만들고 파괴하지 않고 고정 크기 데몬 풀을 재사용한다. */
    private val synthPool = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "gemini-synth").apply { isDaemon = true } }
    @Volatile private var current: Job? = null
    private var worker: Thread? = null

    /** 할 말이 남아 있는지(만드는 중, 말하는 중, 차례를 기다리는 중). */
    val busy: Boolean get() = pending.get() > 0

    /** [text] 를 Gemini 목소리로. 메인 스레드에서 부른다. [onDone] 은 다 말했거나 끊겼을 때 메인 스레드에서 한 번. */
    fun say(
        ctx: Context,
        text: String,
        lead: Earcon?,
        onDone: ((Boolean) -> Unit)?,
        deferOnFocusBusy: Boolean = false,
        onDeferred: ((android.media.AudioFocusRequest?) -> Unit)? = null,
        transient: Boolean = false,
    ) {
        val app = ctx.applicationContext
        pending.incrementAndGet()
        items += Item(text, lead, onDone, deferOnFocusBusy, onDeferred, transient)
        if (worker?.isAlive != true) worker = thread(name = "gemini-voice", isDaemon = true) { loop(app) }
    }

    /** 하던 말과 밀린 말을 끊는다. 끊긴 말의 onDone 도 불린다(completed=false). */
    fun stop() {
        val dropped = ArrayList<Item>()
        items.drainTo(dropped)
        dropped.forEach { finish(it, false) }
        current?.cancel()
    }

    private fun finish(item: Item, completed: Boolean, decrement: Boolean = true) {
        if (decrement) pending.decrementAndGet()
        item.onDone?.let { main.post { it(completed) } }
    }

    private fun loop(app: Context) {
        while (true) {
            val item = items.take()
            val job = Job()
            current = job
            val lock = app.getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:speak").apply { acquire(5 * 60_000L) }
            var completed = false
            try {
                completed = speak(app, item, job)
            } catch (e: Exception) {
                Diagnostics.log(app, "· Gemini: 예상하지 못한 오류 ${e.javaClass.simpleName}")
            } finally {
                current = null
                lock.takeIf { it.isHeld }?.release()
                // Hud.silent() 가 깨우는 리스너(WakeWordService 등)가 Speaker.busy == false 를 보도록 먼저 줄인다.
                if (pending.decrementAndGet() <= 0) Hud.silent()
                if (job.deferred && !job.cancelled && item.onDeferred != null) {
                    val req = job.deferredFocus
                    main.post { item.onDeferred.invoke(req) }
                } else {
                    finish(item, completed && !job.cancelled, decrement = false)
                }
            }
        }
    }

    private class Clip(
        val pcm: ByteArray,
        val rate: Int,
        val firstMs: Long,
        val totalMs: Long,
        val saved: Boolean = false,
        val fallback: Boolean = false,
        val endpoint: GeminiEndpoint? = null,
    )

    private class StreamCommittedException(cause: Throwable) : Exception(cause)

    /** 스트리밍 한 조각의 프레임 범위와 화면 자막 구간 매핑. */
    private class PieceSpan(
        val startFrame: Long,
        @Volatile var frames: Long,
        val charStart: Int,
        val charEnd: Int,
        val timeline: CaptionTimeline,
    )

    /**
     * 재생 중인 [AudioTrack] 의 실제 출력 위치(AudioTimestamp 지연 보정)를 일정 주기(33ms)로 읽어
     * 자막 하이라이트(단조 증가·가중치 매핑)와 코어 파형(실시간 PCM RMS)을 함께 동기화한다.
     */
    private class PlaybackSync(private val displayLength: Int) {
        val pieces = CopyOnWriteArrayList<PieceSpan>()
        @Volatile private var envelope: PcmEnvelopeTrack? = null
        @Volatile private var stopped = false
        private val cursor = MonotonicCaptionCursor(displayLength)
        private val timestamp = AudioTimestamp()

        fun ensureEnvelope(sampleRate: Int): PcmEnvelopeTrack {
            val cur = envelope
            if (cur != null && cur.sampleRate == sampleRate) return cur
            return PcmEnvelopeTrack(sampleRate).also { envelope = it }
        }

        fun resetForNewTrack(sampleRate: Int) {
            pieces.clear()
            envelope = PcmEnvelopeTrack(sampleRate)
        }

        fun recordPcm(startFrame: Long, pcm: ByteArray) {
            envelope?.append(startFrame, pcm)
        }

        fun startTicker(job: Job) {
            thread(name = "gemini-caption-sync", isDaemon = true) {
                var lastMs = SystemClock.elapsedRealtime()
                while (!stopped && !job.cancelled) {
                    val now = SystemClock.elapsedRealtime()
                    val dt = ((now - lastMs).coerceIn(1L, 200L)) / 1_000f
                    lastMs = now
                    tick(job.track, dt, snapToEnd = false)
                    try {
                        Thread.sleep(33L)
                    } catch (_: InterruptedException) {
                        break
                    }
                }
            }
        }

        fun stopTicker() {
            stopped = true
            Hud.speakingLevel(-1f)
        }

        /** HAL·블루투스 A2DP 출력 지연을 반영해 현재 귀에 들리는 프레임 위치를 구한다. */
        private fun heardFrame(track: AudioTrack): Long {
            val rawHead = track.playbackHeadPosition.toLong() and 0xffffffffL
            val got = runCatching { track.getTimestamp(timestamp) }.getOrDefault(false)
            if (got && timestamp.framePosition > 0L) {
                val ageNs = System.nanoTime() - timestamp.nanoTime
                if (ageNs in 0L..2_000_000_000L) {
                    val presented = timestamp.framePosition + (ageNs * track.sampleRate / 1_000_000_000L)
                    return presented.coerceIn(0L, rawHead)
                }
            }
            return rawHead
        }

        fun tick(track: AudioTrack?, dtSec: Float, snapToEnd: Boolean) {
            track ?: return
            val head = heardFrame(track)
            envelope?.let { Hud.speakingLevel(it.levelAt(head)) }
            val piece = pieces.lastOrNull { it.startFrame <= head } ?: return
            val fraction = if (snapToEnd) 1.0 else ((head - piece.startFrame).toDouble() / piece.frames.coerceAtLeast(1L)).coerceIn(0.0, 1.0)
            val localPos = piece.timeline.charPositionAt(fraction)
            val spanLen = (piece.charEnd - piece.charStart).coerceAtLeast(0)
            val targetChars = if (piece.timeline.text.isEmpty()) {
                piece.charEnd.toDouble()
            } else {
                piece.charStart + (localPos / piece.timeline.text.length) * spanLen
            }
            Hud.spoken(cursor.step(targetChars, dtSec, snapToEnd))
        }
    }

    private fun speak(app: Context, item: Item, job: Job): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        ensureLoaded(app)
        if (keyPool.isEmpty()) return onDevice(app, item.text, item.lead, job, "키가 없음", item.deferOnFocusBusy, item.transient)
        val preset = preset(app)
        val model = model(app)
        val dsp = dspMode(app)
        val temperature = temperature(app)
        val parts = GeminiTts.pieces(item.text)
        if (parts.isEmpty()) return false
        val spans = CaptionSync.alignPieces(item.text, parts)
        val timelines = parts.map { CaptionTimeline(it) }
        val sync = PlaybackSync(item.text.length)
        var track: AudioTrack? = null
        var focusReq: android.media.AudioFocusRequest? = null
        val buffers = ArrayList<PcmStreamBuffer>(parts.size)
        val tasks = ArrayList<Future<*>>(parts.size)
        for (p in parts) {
            val buf = PcmStreamBuffer(
                prebufferMs = PcmStreamBuffer.DEFAULT_PREBUFFER_MS,
                collectForCache = p.length <= CACHE_CHARS,
            )
            buffers += buf
            job.streams += buf
            tasks += synthPool.submit {
                try {
                    val hit = cached(app, p, preset, model, temperature)
                    if (hit != null) {
                        buf.push(hit.pcm, hit.rate, firstMs = 0L, endpoint = null, saved = true, fallback = false)
                        buf.finish(0L)
                    } else {
                        synthWithFailoverToStream(app, p, preset, model, temperature, job, buf)
                        buf.collectedPcm()?.let { pcm ->
                            remember(app, p, preset, model, temperature, Clip(pcm, buf.sampleRate, 0L, buf.totalMs))
                        }
                    }
                } catch (e: Throwable) {
                    buf.fail(e)
                }
            }
        }
        try {
            if (item.lead != null) {
                main.post { Speaker.earcon(app, item.lead) }
                Thread.sleep(Earcons.durationMs(item.lead) + 80L)
            }
            var frames = 0L
            var firstSound = -1L
            var firstPieceTotalMs = -1L
            var audioMs = 0L
            var prewarmed = false
            // 신호음이 없고 유휴 상태에서 네트워크 합성을 기다리는 동안 오디오·블루투스 A2DP 경로를 미리 깨워 둔다.
            if (item.lead == null && !buffers[0].isFinished && !job.cancelled) {
                Speaker.awaitBluetoothA2dpReady(app) { job.cancelled }
                if (job.cancelled) return false
                if (item.deferOnFocusBusy && ExternalAudio.busyReason(app) != null) {
                    job.deferred = true
                    job.deferredFocus = null
                    return false
                }
                val focus = Speaker.acquireFocusResult(
                    app,
                    deferOnBusy = item.deferOnFocusBusy,
                    onDelayedGain = ExternalAudio::onDelayedFocusGranted,
                )
                if (item.deferOnFocusBusy && !focus.granted) {
                    job.deferred = true
                    job.deferredFocus = if (focus.delayed) focus.request else null
                    return false
                }
                focusReq = focus.request
                val t = newTrack(GeminiTts.DEFAULT_RATE).also { track = it; job.track = it }
                sync.ensureEnvelope(GeminiTts.DEFAULT_RATE)
                val warm = GeminiTts.warmUpPcm(GeminiTts.DEFAULT_RATE, LEAD_IN_IDLE_MS)
                if (warm.isNotEmpty()) {
                    write(t, warm, job)
                    frames += warm.size / 2
                }
                prewarmed = true
            }
            for ((i, buf) in buffers.withIndex()) {
                val header = try {
                    buf.awaitStart(PIECE_LIMIT_MS)
                } catch (e: Throwable) {
                    if (job.cancelled) return false
                    // 아직 실제 음성 출력 전(선행 워밍업만 나간 상태)이면 워밍업 종료를 기다리지 않고 곧바로 폴백한다.
                    val drainFrames = if (firstSound < 0) 0L else frames
                    return fallbackToOnDevice(
                        app, parts, i, tasks, buffers, job, track, drainFrames, sync, e,
                        deferOnFocusBusy = item.deferOnFocusBusy && firstSound < 0,
                        transient = item.transient,
                    )
                }
                if (job.cancelled) return false
                // 합성 첫 조각을 기다리는 사이 다른 앱이 통화·음성 통신(수화기)·마이크를 점유했으면 재생 대신 보류한다.
                if (firstSound < 0 && item.deferOnFocusBusy && ExternalAudio.busyReason(app) != null) {
                    job.deferred = true
                    job.deferredFocus = null
                    return false
                }
                if (track != null && track!!.sampleRate != header.sampleRate) {
                    // 조각마다 높이가 다르면(그럴 일은 없어야 한다) 앞의 것을 다 내보내고 새 재생기로.
                    if (firstSound >= 0) drain(track, frames, job, sync, snapToEnd = false)
                    track!!.release()
                    track = null
                    frames = 0
                    sync.resetForNewTrack(header.sampleRate)
                    prewarmed = false
                }
                val isNewTrack = track == null
                if (isNewTrack) {
                    Speaker.awaitBluetoothA2dpReady(app) { job.cancelled }
                    if (job.cancelled) return false
                    if (focusReq == null) {
                        val focus = Speaker.acquireFocusResult(
                            app,
                            deferOnBusy = item.deferOnFocusBusy,
                            onDelayedGain = ExternalAudio::onDelayedFocusGranted,
                        )
                        if (item.deferOnFocusBusy && !focus.granted) {
                            job.deferred = true
                            job.deferredFocus = if (focus.delayed) focus.request else null
                            return false
                        }
                        focusReq = focus.request
                    }
                }
                val t = track ?: newTrack(header.sampleRate).also { track = it; job.track = it }
                sync.ensureEnvelope(header.sampleRate)
                if (isNewTrack || (i == 0 && prewarmed)) {
                    val leadMs = when {
                        !isNewTrack && prewarmed -> LEAD_IN_PREWARM_TAIL_MS
                        item.lead != null -> LEAD_IN_AFTER_EARCON_MS
                        else -> LEAD_IN_IDLE_MS
                    }
                    val leadPcm = GeminiTts.warmUpPcm(header.sampleRate, leadMs)
                    if (leadPcm.isNotEmpty()) {
                        write(t, leadPcm, job)
                        frames += leadPcm.size / 2
                    }
                    if (job.cancelled) return false
                }
                if (firstSound < 0) {
                    firstSound = SystemClock.elapsedRealtime()
                    if (header.fallback) {
                        setFallback("커스텀 보이스 미지원(404) — 기본 목소리(${preset.fallbackVoice ?: GeminiTts.VOICE})로 재생됨 (생성 프로젝트 API 키 필요)")
                    } else {
                        setFallback(null)
                    }
                    Hud.speaking(item.text, externalSync = true, transient = item.transient)
                    sync.startTicker(job)
                    val backendTag = buildString {
                        header.endpoint?.let { append("${it.label}, ") }
                        if (model != GeminiModel.FLASH) append("${model.label}, ")
                    }
                    val detail = when {
                        header.saved -> "저장해 둔 소리"
                        buf.isFinished -> "첫 조각 ${header.firstMs} ms, 다 받음 ${buf.totalMs} ms"
                        else -> "첫 조각 ${header.firstMs} ms, 실시간 스트리밍"
                    }
                    Diagnostics.log(app, "· Gemini: 첫 소리 ${firstSound - startedAt} ms (${backendTag}첫 문장 ${parts[0].length}자, " +
                        "$detail, 대기 ${startedAt - item.queuedAt} ms, ${Speaker.describeAudioRoute(app, t)})")
                }
                val timeline = timelines[i]
                val estimatedFrames = speechRateTracker.estimateFrames(timeline, header.sampleRate)
                val span = spans[i]
                val pieceSpan = PieceSpan(
                    startFrame = frames,
                    frames = estimatedFrames,
                    charStart = span.first,
                    charEnd = if (span.isEmpty()) span.first else span.last + 1,
                    timeline = timeline,
                )
                sync.pieces += pieceSpan
                val dspStream = VoiceDsp.openStream(header.sampleRate, dsp)
                var pieceFrames = 0L
                try {
                    while (!job.cancelled) {
                        val rawChunk = buf.nextChunk(PIECE_LIMIT_MS) ?: break
                        val pcm = dspStream.process(rawChunk)
                        if (pcm.isEmpty()) continue
                        val chunkFrames = pcm.size / 2L
                        sync.recordPcm(frames, pcm)
                        pieceFrames += chunkFrames
                        frames += chunkFrames
                        if (pieceFrames > pieceSpan.frames) pieceSpan.frames = pieceFrames
                        audioMs += chunkFrames * 1000L / header.sampleRate
                        write(t, pcm, job)
                    }
                } catch (e: Throwable) {
                    if (job.cancelled) return false
                    // 이미 이 조각을 일부 소리 내기 시작했으므로 같은 조각은 중복 낭독하지 않고, 남은 다음 조각만 기기 목소리로 넘긴다.
                    if (i + 1 < parts.size) {
                        return fallbackToOnDevice(
                            app, parts, i + 1, tasks, buffers, job, track, frames, sync, e,
                            midStreamPiece = i + 1,
                            transient = item.transient,
                        )
                    }
                    val why = unwrap(e)
                    val brief = (why as? GeminiError)?.let { "${it.status} ${it.brief}" } ?: "${why.javaClass.simpleName} ${why.message.orEmpty().take(80)}"
                    Diagnostics.log(app, "· Gemini: 조각 ${i + 1}/${parts.size} 스트리밍 중간 끊김: $brief")
                    drain(track, frames, job, sync, snapToEnd = true)
                    return false
                }
                if (job.cancelled) return false
                pieceSpan.frames = pieceFrames.coerceAtLeast(1L)
                speechRateTracker.record(timeline, pieceFrames, header.sampleRate)
                if (i == 0 && !header.saved) firstPieceTotalMs = buf.totalMs
            }
            drain(track, frames, job, sync, snapToEnd = true)
            val rxTag = if (firstPieceTotalMs >= 0) ", 첫 조각 수신 ${firstPieceTotalMs} ms" else ""
            Diagnostics.log(app, "· Gemini: 다 말함 — ${parts.size}조각 ${item.text.length}자, 소리 ${audioMs} ms$rxTag, 처음부터 ${SystemClock.elapsedRealtime() - startedAt} ms")
            return !job.cancelled
        } finally {
            sync.stopTicker()
            buffers.forEach { it.cancel() }
            tasks.forEach { it.cancel(true) }
            track?.let { runCatching { it.stop() }; it.release() }
            job.track = null
            Speaker.releaseFocus(app, focusReq)
        }
    }

    private fun unwrap(e: Throwable): Throwable = when (e) {
        is ExecutionException -> unwrap(e.cause ?: e)
        is StreamCommittedException -> unwrap(e.cause ?: e)
        else -> e
    }

    private fun fallbackToOnDevice(
        app: Context,
        parts: List<String>,
        fallbackFromIndex: Int,
        tasks: List<Future<*>>,
        buffers: List<PcmStreamBuffer>,
        job: Job,
        track: AudioTrack?,
        frames: Long,
        sync: PlaybackSync,
        error: Throwable,
        midStreamPiece: Int? = null,
        deferOnFocusBusy: Boolean = false,
        transient: Boolean = false,
    ): Boolean {
        val why = unwrap(error)
        val brief = (why as? GeminiError)?.let { "${it.status} ${it.brief}" } ?: "${why.javaClass.simpleName} ${why.message.orEmpty().take(80)}"
        val count = keyPool.size()
        val keyTag = if (count > 1) ", 키 ${count}개 모두 소진" else ""
        val uiReason = when {
            (why as? GeminiError)?.isDailyQuota == true -> "일일 한도 초과(429$keyTag) — 기기 목소리로 재생됨"
            (why as? GeminiError)?.isQuota == true -> "할당량 초과(429$keyTag) — 기기 목소리로 재생됨"
            why is GeminiError -> "Gemini 오류(${why.status}) — 기기 목소리로 재생됨"
            else -> "네트워크 오류 — 기기 목소리로 재생됨"
        }
        setFallback(uiReason)
        if (why !is GeminiError || !why.isKeyFailure) {
            networkCoolUntil = SystemClock.elapsedRealtime() + COOL_MS
        }
        val rest = parts.drop(fallbackFromIndex).joinToString(" ")
        // 남은 조각 요청을 멈춘다: 모든 키가 한도에 걸렸을 때 더 보내 봐야 또 걸리고, 결과는 쓰지 않는다.
        for (idx in fallbackFromIndex until buffers.size) {
            buffers[idx].cancel()
            tasks[idx].cancel(true)
        }
        job.hangUp()
        drain(track, frames, job, sync, snapToEnd = false)
        sync.stopTicker()
        val waitHint = when {
            (why as? GeminiError)?.isDailyQuota == true -> "일일 한도 15분 쉼"
            (why as? GeminiError)?.isKeyFailure == true -> "키 쿨다운"
            else -> "${COOL_MS / 1000}초 동안 Gemini 쉼"
        }
        val label = if (midStreamPiece != null) "조각 $midStreamPiece/${parts.size} 중간 끊김" else "조각 ${fallbackFromIndex + 1}/${parts.size} 실패"
        // 신호음은 이미 울렸다.
        return onDevice(app, rest, null, job, "$label: $brief ($waitHint)", deferOnFocusBusy, transient)
    }

    /** 조각을 100ms 씩 쓴다: 끊으라는 말에 곧 멈출 수 있게. */
    private fun write(track: AudioTrack, pcm: ByteArray, job: Job) {
        val step = (track.sampleRate / 10) * 2
        var at = 0
        while (at < pcm.size && !job.cancelled) {
            val n = track.write(pcm, at, min(step, pcm.size - at))
            if (n <= 0) break
            at += n
        }
    }

    /** 써 둔 것이 다 나올 때까지 기다린다. */
    private fun drain(track: AudioTrack?, frames: Long, job: Job, sync: PlaybackSync, snapToEnd: Boolean) {
        track ?: return
        val until = SystemClock.elapsedRealtime() + frames * 1000L / track.sampleRate + 2_000
        while (!job.cancelled && played(track) < frames && SystemClock.elapsedRealtime() < until) {
            Thread.sleep(33)
        }
        if (!job.cancelled && snapToEnd) {
            sync.tick(track, 0.05f, snapToEnd = true)
        }
    }

    private fun played(track: AudioTrack) = track.playbackHeadPosition.toLong() and 0xffffffffL

    private fun newTrack(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferBytes = maxOf(min, rate * 2)
        // 실시간 스트리밍 중 SSE 버스트 간격을 흡수할 수 있도록 최소 1초 분량 버퍼를 확보하되,
        // 시작 임계치는 200ms 로 낮춰 워밍업과 첫 음절이 버퍼가 다 찰 때까지 지연되지 않고 즉시 나가게 한다.
        return AudioTrack.Builder()
            .setAudioAttributes(Speaker.attributes)
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .build()
            .also {
                val threshold = (rate / 5).coerceIn(1, it.bufferCapacityInFrames)
                runCatching { it.startThresholdInFrames = threshold }
                it.play()
            }
    }

    /** 기기 목소리로 넘기고 그 말이 끝날 때까지 기다린다(다음 말이 먼저 나오지 않게). */
    private fun onDevice(
        app: Context,
        text: String,
        lead: Earcon?,
        job: Job,
        why: String,
        deferOnFocusBusy: Boolean = false,
        transient: Boolean = false,
    ): Boolean {
        Diagnostics.log(app, "· Gemini: $why — 기기 목소리로")
        if (job.cancelled || text.isBlank()) return false
        val done = CountDownLatch(1)
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        main.post {
            Speaker.sayOnDevice(
                app,
                text,
                lead,
                deferOnFocusBusy = deferOnFocusBusy,
                onDeferred = { delayedReq ->
                    job.deferred = true
                    job.deferredFocus = delayedReq
                    done.countDown()
                },
                transient = transient,
            ) { ok ->
                completed.set(ok)
                done.countDown()
            }
        }
        val until = SystemClock.elapsedRealtime() + text.length * 400L + 20_000
        while (!job.cancelled && SystemClock.elapsedRealtime() < until && !done.await(200, TimeUnit.MILLISECONDS)) Unit
        val ok = completed.get() && !job.cancelled && !job.deferred
        Diagnostics.log(app, "· Gemini: 기기 목소리 폴백 종료 (completed=$ok, deferred=${job.deferred}, cancelled=${job.cancelled})")
        return ok
    }

    /**
     * 가용한 키로 한 조각을 합성해 [out] 스트림으로 실시간 밀어 넣는다.
     * - 첫 PCM 청크를 밀어 넣기 전의 키 오류·429·커스텀 보이스 404 는 기존과 동일하게 다른 키·대체 보이스로 재시도한다.
     * - 이미 첫 청크가 [out] 에 들어간 뒤 네트워크가 끊기면 중복 재생을 막기 위해 재시도 없이 즉시 예외를 전파한다.
     */
    private fun synthWithFailoverToStream(
        app: Context,
        text: String,
        preset: GeminiPreset,
        model: GeminiModel,
        temperature: Float,
        job: Job,
        out: PcmStreamBuffer,
    ) {
        val tried = HashSet<String>()
        val fallbackCandidates = ArrayList<Pair<GeminiKeyMeta, String>>()
        var lastError: Exception? = null
        while (!job.cancelled) {
            val now = SystemClock.elapsedRealtime()
            val meta = keyPool.selectAvailable(now, exclude = tried) ?: break
            tried += meta.id
            val plain = unsealKey(app, meta.id)
            if (plain == null) {
                val next = keyPool.markFailed(meta.id, GeminiKeyPool.AUTH_ERROR_COOL_MS, "키 복호화 실패", now)
                notifyStatus()
                Diagnostics.log(app, "· Gemini: 키 …${meta.tail} 복호화 실패" + (next?.let { " → 다음 키 …${it.tail} 로 전환" } ?: ""))
                lastError = GeminiError(401, "키 복호화 실패")
                continue
            }
            // Vertex AI 는 AI Studio 커스텀 보이스 ID(voice_...)를 공유하지 않으므로 404 왕복 없이 다른 키를 먼저 확인한다.
            if (preset.isCustomVoice && preset.fallbackVoice != null && meta.endpoint == GeminiEndpoint.VERTEX_AI) {
                fallbackCandidates += meta to plain
                val other = keyPool.selectAvailable(SystemClock.elapsedRealtime(), exclude = tried)
                if (other != null) {
                    Diagnostics.log(app, "· Gemini: Vertex AI 키 …${meta.tail} 커스텀 보이스(${preset.voice}) 미지원 → 다른 키 …${other.tail} 확인")
                    continue
                }
                break
            }
            try {
                synthToStream(plain, meta.endpoint, model, text, preset, temperature, job, out, fallback = false)
                if (preset.isCustomVoice && fallbackCandidates.isNotEmpty()) {
                    // 다른 키를 거쳐 커스텀 보이스를 지원하는 키를 찾았으면 다음 발화·재시작부터 바로 이 키를 먼저 쓴다.
                    synchronized(keyLock) {
                        if (keyPool.prioritize(meta.id)) persistLocked(ctx = app, metas = keyPool.orderedMetas())
                    }
                    notifyStatus()
                }
                return
            } catch (e: StreamCommittedException) {
                throw e
            } catch (e: GeminiError) {
                lastError = e
                // 커스텀 보이스는 생성한 프로젝트의 키에서만 동작한다: 400/403/404 시 먼저 다른 가용 키를 확인한다.
                if (preset.isCustomVoice && preset.fallbackVoice != null && e.status in setOf(400, 403, 404)) {
                    fallbackCandidates += meta to plain
                    val other = keyPool.selectAvailable(SystemClock.elapsedRealtime(), exclude = tried)
                    if (other != null) {
                        Diagnostics.log(app, "· Gemini: 키 …${meta.tail} [${meta.endpoint.label}] 커스텀 보이스(${preset.voice}) 미지원(${e.status}) → 다른 키 …${other.tail} 확인")
                        continue
                    }
                    break
                }
                if (e.isKeyFailure) {
                    val (coolMs, label) = GeminiKeyPool.cooldownFor(e)
                    val next = keyPool.markFailed(meta.id, coolMs, label, SystemClock.elapsedRealtime())
                    notifyStatus()
                    if (next != null) {
                        Diagnostics.log(app, "· Gemini: 키 …${meta.tail} [${meta.endpoint.label}] $label → 다음 키 …${next.tail} [${next.endpoint.label}] 로 자동 전환")
                        continue
                    }
                    Diagnostics.log(app, "· Gemini: 키 …${meta.tail} [${meta.endpoint.label}] $label (남은 가용 키 없음)")
                    throw e
                }
                throw e
            }
        }
        // 모든 가용 키에서 커스텀 보이스가 미지원일 때만 대체 프리빌트 보이스로 합성한다(캐시 오염 방지: fallback=true).
        val fallback = preset.fallbackVoice
        if (!job.cancelled && preset.isCustomVoice && fallback != null && fallbackCandidates.isNotEmpty()) {
            val fallbackPreset = preset.copy(voice = fallback, fallbackVoice = null)
            for ((meta, plain) in fallbackCandidates) {
                if (job.cancelled) throw InterruptedException()
                Diagnostics.log(app, "· Gemini: 키 …${meta.tail} [${meta.endpoint.label}] 커스텀 보이스(${preset.voice}) 미지원 → 대체 보이스($fallback)로 재생 (캐시 미저장)")
                try {
                    synthToStream(plain, meta.endpoint, model, text, fallbackPreset, temperature, job, out, fallback = true)
                    return
                } catch (e: StreamCommittedException) {
                    throw e
                } catch (fe: GeminiError) {
                    lastError = fe
                    if (fe.isKeyFailure) {
                        val (coolMs, label) = GeminiKeyPool.cooldownFor(fe)
                        keyPool.markFailed(meta.id, coolMs, label, SystemClock.elapsedRealtime())
                        notifyStatus()
                        Diagnostics.log(app, "· Gemini: 키 …${meta.tail} [${meta.endpoint.label}] 대체 보이스 실패 ($label)")
                        continue
                    }
                    throw fe
                }
            }
        }
        if (job.cancelled) throw InterruptedException()
        throw lastError ?: GeminiError(429, "사용 가능한 키가 모두 쉬는 중")
    }

    /** 한 조각을 SSE 로 받아 도착하는 PCM 청크마다 [out] 에 즉시 밀어 넣는다. */
    private fun synthToStream(
        key: String,
        endpoint: GeminiEndpoint,
        model: GeminiModel,
        text: String,
        preset: GeminiPreset,
        temperature: Float,
        job: Job,
        out: PcmStreamBuffer,
        fallback: Boolean,
    ) {
        if (job.cancelled) throw InterruptedException()
        val started = SystemClock.elapsedRealtime()
        val conn = URL(GeminiTts.endpoint(endpoint, model)).openConnection() as HttpURLConnection
        job.connections += conn
        var pushedAny = false
        try {
            conn.connectTimeout = CONNECT_MS
            conn.readTimeout = SILENCE_MS
            conn.requestMethod = "POST"
            conn.setRequestProperty("x-goog-api-key", key)
            conn.setRequestProperty("content-type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(GeminiTts.body(text, preset, temperature).toByteArray()) }
            val status = conn.responseCode
            if (status != 200) {
                throw GeminiError(status, GeminiTts.describe(status, conn.errorStream?.bufferedReader()?.use { it.readText() }))
            }
            var first = -1L
            conn.inputStream.bufferedReader().use { reader ->
                GeminiTts.readAudio(reader) { pcm, r ->
                    if (job.cancelled) throw InterruptedException()
                    if (first < 0) first = SystemClock.elapsedRealtime() - started
                    pushedAny = true
                    out.push(pcm, r, firstMs = first, endpoint = endpoint, saved = false, fallback = fallback)
                }
            }
            if (!pushedAny) throw GeminiError(status, "소리가 오지 않음")
            out.finish(SystemClock.elapsedRealtime() - started)
        } catch (e: Throwable) {
            if (pushedAny && !job.cancelled) throw StreamCommittedException(e)
            throw e
        } finally {
            job.connections -= conn
            conn.disconnect()
        }
    }

    /** 소리 없는 측정([measure])용으로 한 조각 전체를 받아 [Clip] 으로 모은다. */
    private fun synthWithFailover(
        app: Context,
        text: String,
        preset: GeminiPreset,
        model: GeminiModel,
        temperature: Float,
        job: Job,
    ): Clip {
        val buf = PcmStreamBuffer(prebufferMs = 0, collectForCache = true)
        synthWithFailoverToStream(app, text, preset, model, temperature, job, buf)
        val header = buf.awaitStart(100L)
        val pcm = buf.collectedPcm() ?: ByteArrayOutputStream().apply {
            while (true) write(buf.nextChunk(100L) ?: break)
        }.toByteArray()
        return Clip(
            pcm = pcm,
            rate = header.sampleRate,
            firstMs = header.firstMs,
            totalMs = buf.totalMs,
            saved = header.saved,
            fallback = header.fallback,
            endpoint = header.endpoint,
        )
    }

    private fun cacheFile(app: Context, text: String, preset: GeminiPreset, model: GeminiModel, temperature: Float): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(GeminiTts.cacheKeySeed(text, preset, model, temperature).toByteArray())
            .joinToString("") { "%02x".format(it) }.take(40)
        return File(File(app.cacheDir, "gemini-voice"), "$digest.pcm")
    }

    private fun cached(app: Context, text: String, preset: GeminiPreset, model: GeminiModel, temperature: Float): Clip? {
        if (text.length > CACHE_CHARS) return null
        val bytes = runCatching { cacheFile(app, text, preset, model, temperature).takeIf { it.isFile }?.readBytes() }.getOrNull() ?: return null
        if (bytes.size <= 4) return null
        return Clip(bytes.copyOfRange(4, bytes.size), ByteBuffer.wrap(bytes, 0, 4).int, 0, 0, saved = true)
    }

    private fun remember(app: Context, text: String, preset: GeminiPreset, model: GeminiModel, temperature: Float, clip: Clip) {
        // 대체 보이스로 폴백된 소리는 원래 커스텀 보이스 캐시에 절대 저장하지 않는다.
        if (clip.fallback || text.length > CACHE_CHARS) return
        runCatching {
            val file = cacheFile(app, text, preset, model, temperature)
            val dir = file.parentFile!!.apply { mkdirs() }
            file.writeBytes(ByteBuffer.allocate(4).putInt(clip.rate).array() + clip.pcm)
            // 매 문장마다 디렉터리 전체 stat 을 돌지 않고 16번에 한 번씩 정리한다.
            if (cacheWrites.incrementAndGet() % 16 == 0) {
                val all = dir.listFiles().orEmpty()
                if (all.size > CACHE_FILES) all.sortedBy { it.lastModified() }.take(all.size - CACHE_FILES).forEach { it.delete() }
            }
        }
    }

    /**
     * 시험용(소리 없이): [text] 를 실제와 똑같이 나눠 만들어 보고 걸린 시간만 적는다. 재생하지 않는다.
     * 시험판의 진단 명령(`--ez geminiProbe true`, 정해 둔 문장)에서만 부른다 — 소리 없는 시험 턴의 실제 답은 보내지 않는다
     * (무료 등급에서는 보낸 글이 Google 제품 개선에 쓰인다).
     */
    fun measure(ctx: Context, text: String) {
        val app = ctx.applicationContext
        ensureLoaded(app)
        if (keyPool.isEmpty()) return Diagnostics.log(app, "· Gemini 측정: 키가 없음")
        thread(name = "gemini-measure", isDaemon = true) {
            val parts = GeminiTts.pieces(text)
            val preset = preset(app)
            val model = model(app)
            val temperature = temperature(app)
            val job = Job()
            val started = SystemClock.elapsedRealtime()
            val clips = parts.map { p -> synthPool.submit(Callable { synthWithFailover(app, p, preset, model, temperature, job) }) }
            try {
                val got = clips.mapIndexed { i, f ->
                    runCatching { f.get(PIECE_LIMIT_MS, TimeUnit.MILLISECONDS) }.getOrElse { e ->
                        val why = (e as? ExecutionException)?.cause ?: e
                        val brief = (why as? GeminiError)?.let { "${it.status} ${it.brief}" } ?: "${why.javaClass.simpleName} ${why.message.orEmpty().take(80)}"
                        Diagnostics.log(app, "· Gemini 측정 (소리 없이): 조각 ${i + 1}/${parts.size} 실패: $brief")
                        return@thread
                    }
                }
                val first = got.first()
                // 재생을 흉내 내 본다: 조각 i 는 (앞 조각이 끝나는 때, 조각 i 가 다 만들어진 때) 가운데 늦은 때 나온다.
                var clock = 0L
                var gaps = 0L
                got.forEachIndexed { i, c ->
                    val ready = c.totalMs
                    if (i > 0 && ready > clock) gaps += ready - clock
                    clock = maxOf(clock, ready) + c.pcm.size / 2 * 1000L / c.rate
                }
                val audio = got.sumOf { it.pcm.size / 2 * 1000L / it.rate }
                Diagnostics.log(app, "· Gemini 측정 (소리 없이): ${parts.size}조각 ${text.length}자, 첫 소리 ${first.totalMs} ms " +
                    "(첫 조각 도착 ${first.firstMs} ms), 소리 ${audio} ms, 다 받음 ${SystemClock.elapsedRealtime() - started} ms, " +
                    "문장 사이 기다림 합계 ${gaps} ms, 높이 ${first.rate} Hz")
            } finally {
                clips.forEach { it.cancel(true) }
            }
        }
    }
}
