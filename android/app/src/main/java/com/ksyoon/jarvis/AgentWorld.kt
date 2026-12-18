package com.ksyoon.jarvis

import android.content.Context
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** Agent World 한 곳: 주소(`https://호스트:포트`)와 열쇠. 열쇠는 그 PC 의 모든 세션을 조종한다. */
class Link(val origin: String, val key: String) {
    val host: String get() = origin.substringAfter("://")

    companion object {
        private val KEY = Regex("[0-9a-fA-F]{32,}")

        /**
         * 열쇠가 붙은 Agent World 주소(`https://…:4780/#k=열쇠`, Agent World 가 찍어 주는 모양)를 주소와 열쇠로 나눈다.
         * https 가 아니거나 열쇠가 없으면 null — 열쇠를 평문 연결로 보내지 않는다.
         */
        fun parse(pasted: String): Link? {
            val uri = runCatching { URI(pasted.trim()) }.getOrNull() ?: return null
            if (uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank()) return null
            val key = listOfNotNull(uri.rawFragment, uri.rawQuery).flatMap { it.split('&') }
                .firstOrNull { it.startsWith("k=") }?.substring(2)
                ?.takeIf { KEY.matches(it) } ?: return null
            val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
            return Link("https://${uri.host.lowercase()}$port", key)
        }
    }
}

/** 서버가 거절했거나 닿지 못했다. [say] 는 그대로 읽어 줄 수 있는 설명. */
class AgentWorldError(val status: Int, val code: String?, val say: String) : IOException("$status ${code ?: ""} $say")

/** Agent World 의 HTTP API. 모든 호출은 네트워크를 쓰므로 메인 스레드 밖에서 부른다. */
object AgentWorld {
    private const val PREFS = "agent-world"
    private const val PREF_TARGET_SESSION = "targetSession"
    private const val PREF_TWIN_EFFORT = "twinEffort"
    const val TWIN_EFFORT_DEFAULT = "low"
    private val EMPTY = JSONObject()
    private const val KEY_ALIAS = "agent-world-link"

    /** 프롬프트는 입력창에 들어간 것을 확인하고 Enter 까지 누르느라 20초 넘게 걸릴 수 있다. */
    private const val PROMPT_TIMEOUT_MS = 50_000

    /** 스트림에는 기본 15초마다 keepalive 가 온다. 이만큼 조용하면 끊긴 것으로 본다. */
    const val STREAM_SILENCE_MS = 40_000

    /** 보고 모드 등 장기 대기에 요청하는 keepalive 간격(초). 서버가 미지원이면 15초로 하위 호환된다. */
    const val WATCH_KEEPALIVE_SEC = 45

    /** 모바일(셀룰러) 망 대기 시 5G 모뎀 깨움 횟수를 줄이기 위해 요청하는 keepalive 간격(초). */
    const val WATCH_KEEPALIVE_MOBILE_SEC = 90

    /** 자비스 보고 모드 전용 경량 SSE 스트림 모드(구버전 서버는 알 수 없는 쿼리를 무시해 하위 호환). */
    const val STREAM_MODE_WATCH = "watch"

    internal fun watchKeepaliveSec(isCellular: Boolean): Int =
        if (isCellular) WATCH_KEEPALIVE_MOBILE_SEC else WATCH_KEEPALIVE_SEC

    internal fun eventsPath(keepaliveSec: Int? = null, mode: String? = null): String {
        val params = ArrayList<String>(2)
        if (keepaliveSec != null) params += "keepalive=$keepaliveSec"
        if (!mode.isNullOrBlank()) params += "mode=$mode"
        return if (params.isEmpty()) "/api/events" else "/api/events?${params.joinToString("&")}"
    }

    fun load(ctx: Context): Link? {
        val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val origin = p.getString("origin", null) ?: return null
        val sealed = p.getString("key", null) ?: return null
        return runCatching { Link(origin, Vault.unseal(KEY_ALIAS, sealed)) }.getOrNull()
    }

    fun save(ctx: Context, link: Link) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("origin", link.origin).putString("key", Vault.seal(KEY_ALIAS, link.key)).apply()
    }

    fun forget(ctx: Context) {
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .remove("origin").remove("key").apply()
    }

    /** 폰이 말을 보내고 답을 기다릴 PC 상주 세션 이름(기본값 `jarvis`). Claude·AGY·Codex 어느 하네스든 이름으로 연결된다. */
    fun targetSession(ctx: Context): String = Turn.normalizeName(
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_TARGET_SESSION, null),
    )

    fun setTargetSession(ctx: Context, name: String?): String {
        val normalized = Turn.normalizeName(name)
        val editor = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (normalized == Turn.NAME) editor.remove(PREF_TARGET_SESSION) else editor.putString(PREF_TARGET_SESSION, normalized)
        editor.apply()
        return normalized
    }

    fun normalizeTwinEffort(raw: String?): String = when (val v = raw?.trim()?.lowercase()) {
        "low", "medium", "high", "default" -> v
        else -> TWIN_EFFORT_DEFAULT
    }

    /** Twin 모드(`twin == true`) 세션에만 적용되는 사고 수준(기본값 `low`, 선택지 `low`/`medium`/`high`/`default`). */
    fun twinEffort(ctx: Context): String = normalizeTwinEffort(
        ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_TWIN_EFFORT, null),
    )

    fun setTwinEffort(ctx: Context, effort: String?): String {
        val normalized = normalizeTwinEffort(effort)
        val editor = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (normalized == TWIN_EFFORT_DEFAULT) editor.remove(PREF_TWIN_EFFORT) else editor.putString(PREF_TWIN_EFFORT, normalized)
        editor.apply()
        return normalized
    }

    fun snapshot(link: Link): JSONObject = JSONObject(request(link, "GET", "/api/snapshot", null, 15_000))

    /** 세션의 입력창에 글을 넣고 보낸다. 실패는 [AgentWorldError] — 504 는 "닿았을 수도 있음"이라 다시 보내면 안 된다. */
    fun prompt(link: Link, paneId: String, text: String) {
        request(link, "POST", "/api/prompt", JSONObject().put("paneId", paneId).put("text", text).toString(), PROMPT_TIMEOUT_MS)
    }

    /** 세션이 하던 일을 끊는다(Esc). 하는 일이 없으면 409 `not_working`, 끊겼는지 못 봤으면 504 `stop_unconfirmed`. */
    fun stop(link: Link, paneId: String) {
        request(link, "POST", "/api/stop", JSONObject().put("paneId", paneId).toString(), PROMPT_TIMEOUT_MS)
    }

    /**
     * 이벤트 스트림을 읽어 프레임마다 [onFrame] 을 부른다. kind 는 "snapshot"(전체), "patch"(바뀐 것), 또는
     * "keepalive"(빈 줄 — frame 은 비어 있다). [keepaliveSec] 를 주면 서버에 더 긴 핑 간격을 요청해 대기 라디오 소모를 줄이고,
     * [mode] 에 `"watch"` 를 주면 보고 모드에 필요한 최소 필드만 받는 경량 스트림을 연다(구버전 서버와 하위 호환).
     * [onFrame] 이 false 를 돌려주면 끝낸다. 연결이 끊기거나 타임아웃 동안 조용하면 [IOException].
     */
    fun events(
        link: Link,
        keepaliveSec: Int? = null,
        mode: String? = null,
        onConnectionOpen: ((HttpURLConnection) -> Unit)? = null,
        onFrame: (kind: String, frame: JSONObject) -> Boolean,
    ) {
        val path = eventsPath(keepaliveSec, mode)
        val conn = open(link, path)
        onConnectionOpen?.invoke(conn)
        try {
            val silenceMs = if (keepaliveSec != null) maxOf(STREAM_SILENCE_MS, (keepaliveSec * 2 + 15) * 1_000) else STREAM_SILENCE_MS
            conn.readTimeout = silenceMs
            conn.setRequestProperty("accept", "text/event-stream")
            if (conn.responseCode != 200) throw failure(conn)
            conn.inputStream.bufferedReader().use { reader -> readFrames(reader, onFrame) }
        } finally {
            conn.disconnect()
        }
    }

    internal fun readFrames(reader: BufferedReader, onFrame: (kind: String, frame: JSONObject) -> Boolean) {
        var event: String? = null
        val data = StringBuilder()
        while (true) {
            val line = reader.readLine() ?: throw IOException("stream closed")
            when {
                line.startsWith(":") -> if (!onFrame("keepalive", EMPTY)) return
                line.startsWith("event:") -> event = line.substring(6).trim()
                line.startsWith("data:") -> data.append(line.substring(5).trimStart())
                line.isEmpty() && data.isNotEmpty() -> {
                    val frame = JSONObject(data.toString())
                    val kind = event ?: "snapshot"
                    event = null
                    data.setLength(0)
                    if (!onFrame(kind, frame)) return
                }
            }
        }
    }

    private fun request(link: Link, method: String, path: String, body: String?, timeoutMs: Int): String {
        val conn = open(link, path)
        try {
            conn.requestMethod = method
            conn.readTimeout = timeoutMs
            if (body != null) {
                // 상태를 바꾸는 요청은 Origin 이 Host 와 같아야 받는다(다른 사이트의 페이지가 보낸 것이 아니라는 표시).
                conn.setRequestProperty("origin", link.origin)
                conn.setRequestProperty("content-type", "application/json")
                conn.doOutput = true
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            if (conn.responseCode !in 200..299) throw failure(conn)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun open(link: Link, path: String): HttpURLConnection =
        (URL(link.origin + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            setRequestProperty("x-agent-world-key", link.key)
        }

    private fun failure(conn: HttpURLConnection): AgentWorldError {
        val status = conn.responseCode
        val json = runCatching { JSONObject(conn.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()) }.getOrNull()
        val code = json?.optString("code")?.ifEmpty { null }
        val say = when {
            status == 401 -> "접속 열쇠가 맞지 않습니다. 설정에서 다시 넣어 주세요."
            status == 403 -> "PC 서버가 이 폰의 요청을 받지 않습니다."
            code == "prompt_unconfirmed" -> "전달됐는지 확인하지 못했습니다. 두 번 가지 않도록 다시 보내지는 않았습니다."
            else -> json?.optString("error")?.ifBlank { null } ?: "PC 서버 오류, $status."
        }
        return AgentWorldError(status, code, say)
    }
}
