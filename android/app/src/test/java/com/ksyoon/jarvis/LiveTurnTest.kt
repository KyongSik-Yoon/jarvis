package com.ksyoon.jarvis

import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * 진짜 Agent World 에 프롬프트 하나를 보내고 답을 받는다 — 폰 없이 PC 에서 통신과 턴 판정을 한 번에 본다.
 * 자비스 세션이 실제로 일하므로 평소에는 돌지 않는다:
 *
 *     JARVIS_LIVE=http://127.0.0.1:4780 JARVIS_LIVE_KEY_FILE=~/.local/state/agent-world/key \
 *       ./gradlew :app:testDebugUnitTest --tests '*LiveTurnTest*' --rerun-tasks
 */
class LiveTurnTest {
    @Test
    fun aPromptComesBackAsAReply() {
        val origin = System.getenv("JARVIS_LIVE")
        assumeTrue(!origin.isNullOrBlank())
        // PC 의 자바는 Origin 머리말을 조용히 빼 버린다(브라우저 흉내를 막는 제한 머리말). 안드로이드에는 이 제한이 없다.
        System.setProperty("sun.net.http.allowRestrictedHeaders", "true")
        val link = Link(origin!!, File(System.getenv("JARVIS_LIVE_KEY_FILE")).readText().trim())
        val text = System.getenv("JARVIS_LIVE_PROMPT") ?: "지금 몇 시인지 한 문장으로 말해줘"

        val agents = AgentWorld.snapshot(link).getJSONArray("agents")
        val pick = Turn.pick((0 until agents.length()).map(agents::getJSONObject))
        assertTrue("jarvis session: $pick", pick is Turn.Pick.Found)
        val session = SessionView.from((pick as Turn.Pick.Found).agent)
        println("before: status ${session.status}")

        val startedAt = System.currentTimeMillis()
        AgentWorld.prompt(link, session.id, text)
        println("sent in ${System.currentTimeMillis() - startedAt} ms")

        val follower = Follower(Baseline(text, session.logUpdatedAt), session.id, 3_000)
        var outcome: Outcome? = null
        var keepalives = 0
        AgentWorld.events(link) { kind, frame ->
            if (kind == "keepalive") keepalives++
            outcome = follower.feed(kind, frame, System.currentTimeMillis())
            outcome == null && System.currentTimeMillis() - startedAt < 180_000
        }
        println("outcome after ${System.currentTimeMillis() - startedAt} ms, ${follower.frames} frames, $keepalives keepalives: $outcome")
        assertTrue("$outcome", outcome is Outcome.Reply)
        println("spoken: ${Speakable.clean((outcome as Outcome.Reply).text)}")
    }
}
