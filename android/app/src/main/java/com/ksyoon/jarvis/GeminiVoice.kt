package com.ksyoon.jarvis

import android.content.Context
import android.media.AudioFormat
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
 * 생성이 실시간과 비슷하게 빨라(AI Studio 에서 16초 분량에 8~18초), 받는 대로 바로 틀면 낱말 사이가 끊긴다.
 * 그래서 말을 문장으로 나눠([GeminiTts.pieces]) 최대 [PARALLEL] 개를 동시에 만들고, 다 만들어진 문장부터 차례로
 * 한 줄기에 이어 쓴다 — 첫 소리는 첫 문장이 다 만들어질 때 나고, 그 뒤 문장은 앞 문장이 나오는 동안 만들어진다.
 *
 * 짧은 조각([CACHE_CHARS] 자 이하 — 폰이 스스로 하는 고정 문구들)은 만든 소리를 저장해 두고 다음부터 바로 쓴다.
 *
 * 한 조각이라도 못 만들면 그 말(아직 못 한 부분)은 기기 목소리로 넘기고, [COOL_MS] 동안은 Gemini 를 부르지 않는다.
 * 말들은 들어온 차례대로 하나씩 한다(기기 목소리로 넘긴 말이 끝나야 다음 말).
 */
object GeminiVoice {
    private const val PREFS = "gemini"
    private const val KEY_ALIAS = "gemini-api-key"
    private const val PREF_KEYS = "keys"
    private const val PREF_LEGACY_KEY = "key"
    private const val PREF_CUSTOM_PRESETS = "custom_presets"
    private const val PARALLEL = 3
    private const val COOL_MS = 60_000L
    private const val CONNECT_MS = 5_000
    /** 이만큼 아무것도 오지 않으면 끊긴 것으로 본다. */
    private const val SILENCE_MS = 15_000
    /** 한 조각을 기다리는 가장 긴 시간. */
    private const val PIECE_LIMIT_MS = 40_000L
    /** 짧은 고정 문구·알림만 디스크에 캐시해 두고, 일회성 긴 답은 저장하지 않는다. */
    private const val CACHE_CHARS = 120
    private const val CACHE_FILES = 300
    /**
     * 새 AudioTrack 시작 시 유휴 상태 블루투스 A2DP·앰프·노이즈 게이트가 완전히 깨어나도록 앞에 붙이는 비가청 워밍업 길이(ms).
     * 직전에 신호음(earcon)이 울려 경로가 이미 열려 있을 때는 짧게 둔다.
     */
    private const val LEAD_IN_IDLE_MS = 500
    private const val LEAD_IN_AFTER_EARCON_MS = 120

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
                persistLocked(ctx, metas)
                keyPool.replaceAll(metas)
                keyPool.prioritize(id)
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

    /** 선택한 키를 먼저 쓰도록 올리고 그 키의 쿨다운을 푼다. */
    fun prioritizeKey(ctx: Context, id: String): Boolean {
        ensureLoaded(ctx)
        val ok = keyPool.prioritize(id)
        if (ok) {
            networkCoolUntil = 0L
            lastFallback = null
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

    private class Item(val text: String, val lead: Earcon?, val onDone: ((Boolean) -> Unit)?, val queuedAt: Long = SystemClock.elapsedRealtime())

    /** 지금 하는 말 하나. [Speaker.stop] 이 끊을 수 있게 연결과 재생기를 들고 있다. */
    private class Job {
        @Volatile var cancelled = false
        @Volatile var track: AudioTrack? = null
        val connections: MutableSet<HttpURLConnection> = Collections.synchronizedSet(HashSet())

        /** 만들던 요청을 끊는다(남은 말은 기기 목소리로 넘길 수 있게 [cancelled] 는 그대로). */
        fun hangUp() = synchronized(connections) { connections.toList() }.forEach { runCatching { it.disconnect() } }

        fun cancel() {
            cancelled = true
            hangUp()
            // 멈추고 비운 뒤 stop: stop 은 쓰기에서 막혀 있는 재생 스레드를 풀어 준다.
            track?.let { runCatching { it.pause(); it.flush(); it.stop() } }
        }
    }

    private val items = LinkedBlockingQueue<Item>()
    private val pending = AtomicInteger()
    private val cacheWrites = AtomicInteger()
    /** 매 발화마다 스레드 풀을 만들고 파괴하지 않고 고정 크기 데몬 풀을 재사용한다. */
    private val synthPool = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "gemini-synth").apply { isDaemon = true } }
    @Volatile private var current: Job? = null
    private var worker: Thread? = null

    /** 할 말이 남아 있는지(만드는 중, 말하는 중, 차례를 기다리는 중). */
    val busy: Boolean get() = pending.get() > 0

    /** [text] 를 Gemini 목소리로. 메인 스레드에서 부른다. [onDone] 은 다 말했거나 끊겼을 때 메인 스레드에서 한 번. */
    fun say(ctx: Context, text: String, lead: Earcon?, onDone: ((Boolean) -> Unit)?) {
        val app = ctx.applicationContext
        pending.incrementAndGet()
        items += Item(text, lead, onDone)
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
                finish(item, completed && !job.cancelled, decrement = false)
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

    private fun speak(app: Context, item: Item, job: Job): Boolean {
        val startedAt = SystemClock.elapsedRealtime()
        ensureLoaded(app)
        if (keyPool.isEmpty()) return onDevice(app, item.text, item.lead, job, "키가 없음")
        val preset = preset(app)
        val model = model(app)
        val dsp = dspMode(app)
        val parts = GeminiTts.pieces(item.text)
        if (parts.isEmpty()) return false
        var track: AudioTrack? = null
        val clips: List<Future<Clip>> = parts.map { p ->
            synthPool.submit(Callable {
                cached(app, p, preset, model) ?: synthWithFailover(app, p, preset, model, job).also { remember(app, p, preset, model, it) }
            })
        }
        try {
            if (item.lead != null) {
                main.post { Speaker.earcon(app, item.lead) }
                Thread.sleep(Earcons.durationMs(item.lead) + 80L)
            }
            // 조각마다 (시작 프레임, 프레임 수, 시작 글자, 글자 수): 재생 위치를 글자 위치로 옮겨 HUD 자막을 따라가게 한다.
            val map = ArrayList<LongArray>()
            var frames = 0L
            var chars = 0
            var firstSound = -1L
            var audioMs = 0L
            for ((i, future) in clips.withIndex()) {
                val clip = try {
                    await(future, job)
                } catch (e: Exception) {
                    if (job.cancelled) return false
                    val why = (e as? ExecutionException)?.cause ?: e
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
                    val rest = parts.drop(i).joinToString(" ")
                    // 남은 조각 요청을 멈춘다: 모든 키가 한도에 걸렸을 때 더 보내 봐야 또 걸리고, 결과는 쓰지 않는다.
                    clips.drop(i + 1).forEach { it.cancel(true) }
                    job.hangUp()
                    drain(track, frames, job, map)
                    val waitHint = when {
                        (why as? GeminiError)?.isDailyQuota == true -> "일일 한도 15분 쉼"
                        (why as? GeminiError)?.isKeyFailure == true -> "키 쿨다운"
                        else -> "${COOL_MS / 1000}초 동안 Gemini 쉼"
                    }
                    // 신호음은 이미 울렸다.
                    return onDevice(app, rest, null, job, "조각 ${i + 1}/${parts.size} 실패: $brief ($waitHint)")
                }
                if (job.cancelled) return false
                if (track != null && track!!.sampleRate != clip.rate) {
                    // 조각마다 높이가 다르면(그럴 일은 없어야 한다) 앞의 것을 다 내보내고 새 재생기로.
                    drain(track, frames, job, map)
                    track!!.release()
                    track = null
                    frames = 0
                    map.clear()
                }
                val isNewTrack = track == null
                val t = track ?: newTrack(clip.rate).also { track = it; job.track = it }
                if (isNewTrack) {
                    val leadMs = if (item.lead != null) LEAD_IN_AFTER_EARCON_MS else LEAD_IN_IDLE_MS
                    val leadPcm = GeminiTts.warmUpPcm(clip.rate, leadMs)
                    if (leadPcm.isNotEmpty()) {
                        write(t, leadPcm, job, map)
                        frames += leadPcm.size / 2
                    }
                    if (job.cancelled) return false
                }
                if (firstSound < 0) {
                    firstSound = SystemClock.elapsedRealtime()
                    if (clip.fallback) {
                        setFallback("커스텀 보이스 미지원(404) — 기본 목소리(${preset.fallbackVoice ?: GeminiTts.VOICE})로 재생됨 (생성 프로젝트 API 키 필요)")
                    } else {
                        setFallback(null)
                    }
                    Hud.speaking(item.text)
                    val backendTag = buildString {
                        clip.endpoint?.let { append("${it.label}, ") }
                        if (model != GeminiModel.FLASH) append("${model.label}, ")
                    }
                    Diagnostics.log(app, "· Gemini: 첫 소리 ${firstSound - startedAt} ms (${backendTag}첫 문장 ${parts[0].length}자, " +
                        (if (clip.saved) "저장해 둔 소리" else "첫 조각 ${clip.firstMs} ms, 다 받음 ${clip.totalMs} ms") +
                        ", 대기 ${startedAt - item.queuedAt} ms, ${Speaker.describeAudioRoute(app, t)})")
                }
                val pcm = VoiceDsp.process(clip.pcm, clip.rate, dsp)
                map += longArrayOf(frames, (pcm.size / 2).toLong(), chars.toLong(), parts[i].length.toLong())
                frames += pcm.size / 2
                chars += parts[i].length + 1
                audioMs += pcm.size / 2 * 1000L / clip.rate
                write(t, pcm, job, map)
                if (job.cancelled) return false
            }
            drain(track, frames, job, map)
            Diagnostics.log(app, "· Gemini: 다 말함 — ${parts.size}조각 ${item.text.length}자, 소리 ${audioMs} ms, 처음부터 ${SystemClock.elapsedRealtime() - startedAt} ms")
            return !job.cancelled
        } finally {
            clips.forEach { it.cancel(true) }
            track?.let { runCatching { it.stop() }; it.release() }
            job.track = null
        }
    }

    /** 조각을 기다린다. 끊으라는 말(연결 중이라 끊기지 않는 때도)에 곧 돌아오도록 잘게 나눠 기다린다. */
    private fun await(future: Future<Clip>, job: Job): Clip {
        val until = SystemClock.elapsedRealtime() + PIECE_LIMIT_MS
        while (true) {
            if (job.cancelled) throw InterruptedException()
            try {
                return future.get(200, TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.TimeoutException) {
                if (SystemClock.elapsedRealtime() >= until) throw e
            }
        }
    }

    /** 조각을 100ms 씩 쓴다: 끊으라는 말에 곧 멈출 수 있게. 쓰는 사이사이 읽는 위치를 HUD 에 알린다. */
    private fun write(track: AudioTrack, pcm: ByteArray, job: Job, map: List<LongArray>) {
        val step = (track.sampleRate / 10) * 2
        var at = 0
        while (at < pcm.size && !job.cancelled) {
            val n = track.write(pcm, at, min(step, pcm.size - at))
            if (n <= 0) break
            at += n
            follow(track, map)
        }
    }

    /** 써 둔 것이 다 나올 때까지 기다린다. */
    private fun drain(track: AudioTrack?, frames: Long, job: Job, map: List<LongArray>) {
        track ?: return
        val until = SystemClock.elapsedRealtime() + frames * 1000L / track.sampleRate + 2_000
        while (!job.cancelled && played(track) < frames && SystemClock.elapsedRealtime() < until) {
            follow(track, map)
            Thread.sleep(50)
        }
    }

    private fun played(track: AudioTrack) = track.playbackHeadPosition.toLong() and 0xffffffffL

    private fun follow(track: AudioTrack, map: List<LongArray>) {
        val head = played(track)
        val piece = map.lastOrNull { it[0] <= head } ?: return
        val into = ((head - piece[0]).toDouble() / piece[1].coerceAtLeast(1)).coerceIn(0.0, 1.0)
        Hud.spoken((piece[2] + into * piece[3]).toInt())
    }

    private fun newTrack(rate: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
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
            .setBufferSizeInBytes(maxOf(min, rate / 2))
            .build()
            .also { it.play() }
    }

    /** 기기 목소리로 넘기고 그 말이 끝날 때까지 기다린다(다음 말이 먼저 나오지 않게). */
    private fun onDevice(app: Context, text: String, lead: Earcon?, job: Job, why: String): Boolean {
        Diagnostics.log(app, "· Gemini: $why — 기기 목소리로")
        if (job.cancelled || text.isBlank()) return false
        val done = CountDownLatch(1)
        val completed = java.util.concurrent.atomic.AtomicBoolean(false)
        main.post {
            Speaker.sayOnDevice(app, text, lead) { ok ->
                completed.set(ok)
                done.countDown()
            }
        }
        val until = SystemClock.elapsedRealtime() + text.length * 400L + 20_000
        while (!job.cancelled && SystemClock.elapsedRealtime() < until && !done.await(200, TimeUnit.MILLISECONDS)) Unit
        val ok = completed.get() && !job.cancelled
        Diagnostics.log(app, "· Gemini: 기기 목소리 폴백 종료 (completed=$ok, cancelled=${job.cancelled})")
        return ok
    }

    /**
     * 가용한 키로 한 조각을 합성한다.
     * - 429(할당량 초과)나 키 오류(400/401/403)가 나면 해당 키에 쿨다운을 걸고 다음 가용 키로 즉시 재시도한다.
     * - 커스텀 보이스 ID(`voice_...`)가 특정 키에서 400/403/404 로 거절되면 먼저 다른 가용 키(보이스를 생성한 프로젝트 키)를
     *   차례로 시도하고, 모든 가용 키에서 미지원일 때만 대체 프리빌트 보이스([GeminiPreset.fallbackVoice])로 합성한다.
     * - 대체 보이스로 합성된 클립은 `fallback=true` 로 표시해 커스텀 보이스 캐시에 오염 저장되지 않게 한다.
     */
    private fun synthWithFailover(app: Context, text: String, preset: GeminiPreset, model: GeminiModel, job: Job): Clip {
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
                val clip = synth(plain, meta.endpoint, model, text, preset, job)
                if (preset.isCustomVoice && fallbackCandidates.isNotEmpty()) {
                    // 다른 키를 거쳐 커스텀 보이스를 지원하는 키를 찾았으면 다음 발화부터 바로 이 키를 먼저 쓴다.
                    keyPool.prioritize(meta.id)
                    notifyStatus()
                }
                return clip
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
                    val raw = synth(plain, meta.endpoint, model, text, fallbackPreset, job)
                    return Clip(raw.pcm, raw.rate, raw.firstMs, raw.totalMs, saved = false, fallback = true, endpoint = meta.endpoint)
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

    /** 한 조각을 만들어 받는다. 실패는 [GeminiError] 나 입출력 오류. */
    private fun synth(
        key: String,
        endpoint: GeminiEndpoint,
        model: GeminiModel,
        text: String,
        preset: GeminiPreset,
        job: Job,
    ): Clip {
        if (job.cancelled) throw InterruptedException()
        val started = SystemClock.elapsedRealtime()
        val conn = URL(GeminiTts.endpoint(endpoint, model)).openConnection() as HttpURLConnection
        job.connections += conn
        try {
            conn.connectTimeout = CONNECT_MS
            conn.readTimeout = SILENCE_MS
            conn.requestMethod = "POST"
            conn.setRequestProperty("x-goog-api-key", key)
            conn.setRequestProperty("content-type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(GeminiTts.body(text, preset).toByteArray()) }
            val status = conn.responseCode
            if (status != 200) {
                throw GeminiError(status, GeminiTts.describe(status, conn.errorStream?.bufferedReader()?.use { it.readText() }))
            }
            val out = ByteArrayOutputStream()
            var rate = GeminiTts.DEFAULT_RATE
            var first = -1L
            conn.inputStream.bufferedReader().use { reader ->
                GeminiTts.readAudio(reader) { pcm, r ->
                    if (first < 0) first = SystemClock.elapsedRealtime() - started
                    rate = r
                    out.write(pcm)
                }
            }
            if (out.size() == 0) throw GeminiError(status, "소리가 오지 않음")
            return Clip(out.toByteArray(), rate, first, SystemClock.elapsedRealtime() - started, endpoint = endpoint)
        } finally {
            job.connections -= conn
            conn.disconnect()
        }
    }

    private fun cacheFile(app: Context, text: String, preset: GeminiPreset, model: GeminiModel): File {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(GeminiTts.cacheKeySeed(text, preset, model).toByteArray())
            .joinToString("") { "%02x".format(it) }.take(40)
        return File(File(app.cacheDir, "gemini-voice"), "$digest.pcm")
    }

    private fun cached(app: Context, text: String, preset: GeminiPreset, model: GeminiModel): Clip? {
        if (text.length > CACHE_CHARS) return null
        val bytes = runCatching { cacheFile(app, text, preset, model).takeIf { it.isFile }?.readBytes() }.getOrNull() ?: return null
        if (bytes.size <= 4) return null
        return Clip(bytes.copyOfRange(4, bytes.size), ByteBuffer.wrap(bytes, 0, 4).int, 0, 0, saved = true)
    }

    private fun remember(app: Context, text: String, preset: GeminiPreset, model: GeminiModel, clip: Clip) {
        // 대체 보이스로 폴백된 소리는 원래 커스텀 보이스 캐시에 절대 저장하지 않는다.
        if (clip.fallback || text.length > CACHE_CHARS) return
        runCatching {
            val file = cacheFile(app, text, preset, model)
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
            val job = Job()
            val started = SystemClock.elapsedRealtime()
            val clips = parts.map { p -> synthPool.submit(Callable { synthWithFailover(app, p, preset, model, job) }) }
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
