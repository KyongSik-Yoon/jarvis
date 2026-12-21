package com.ksyoon.jarvis

/**
 * 대화 흐름의 순수 판단 규칙(안드로이드 의존 없음).
 * - 답이 끝난 뒤 이어서 들을지([shouldFollowUp])
 * - 듣기가 말 없이 끝났을 때 어떻게 반응할지([notHeardAction])
 * - 같은 말을 연달아 읽지 않는 간격이 실패 안내까지 삼키지 않게 가른다([shouldSuppressDuplicate])
 */
object TurnPolicy {
    enum class NotHeardAction {
        /** 방금 보내려던 말을 취소했고 아무 말도 안 했다: "취소했습니다."만 알린다. */
        CANCELLED,
        /** 답 뒤 자동 이어 듣기에서 아무 말도 없었다: 오류음 없이 조용히 대기로 돌아간다. */
        SILENT,
        /** 사용자가 직접 불렀거나 실제 마이크·인식 오류다: 경고 표시와 오류음을 낸다. */
        ERROR,
    }

    enum class CoreTapAction {
        /** 대기 또는 답 기다리는 중: 새로 듣기를 시작한다. */
        START,
        /** 듣기·호출 응답·전송 대기·말하기 중: 코어를 한 번 더 누르면 즉시 취소한다. */
        CANCEL,
        /** 방금 코어로 말을 끊었다: 남은 소리를 듣고 한 번 더 누른 것이므로 듣기를 시작하지 않는다. */
        ALREADY_STOPPED,
        /** 이미 전송 중: 되돌릴 수 없으므로 무시한다. */
        IGNORE,
    }

    /**
     * 보고 모드 알림을 지금 바로 읽지 않고 큐에 보류해야 하는지 판단한다.
     * 듣기(직접·이어 듣기), 호출 응답("네, 보스."), 전송 대기·전송 중, 답 대기 중,
     * 답 끝→이어 듣기 사이의 짧은 대기([followUpPending]), 말하기 중([speakerBusy]) 중 하나라도 해당하면 보류한다.
     */
    fun shouldDeferAnnouncement(
        listening: Boolean,
        ackPending: Boolean,
        userTurn: UserTurn,
        awaiting: Int,
        followUpPending: Boolean,
        speakerBusy: Boolean,
    ): Boolean = listening || ackPending || userTurn != UserTurn.NONE || awaiting > 0 || followUpPending || speakerBusy

    /**
     * 보류돼 있던 보고 알림을 요약하거나 읽기 직전에 세션의 현재 라이브 상태와 대조해 이미 묵은 알림인지 판단한다.
     * - 라이브 상태를 알 수 없으면([liveStateKnown] == false: 연결 끊김·스냅샷 미도착) 오탐을 막기 위해 폐기하지 않는다.
     * - 세션이 목록에서 사라졌거나([sessionPresent] == false) 이미 새 작업(`WORKING`)에 돌입했으면 폐기 사유를 돌려준다.
     * - 확인 대기(`BLOCKED`) 알림은 현재 상태가 더 이상 `BLOCKED`가 아니면 폐기한다.
     * - 유효한 알림이면 null.
     */
    fun staleAnnouncementReason(
        kind: Notice.Kind,
        liveStatus: HudSession.Status?,
        sessionPresent: Boolean,
        liveStateKnown: Boolean,
    ): String? {
        if (!liveStateKnown) return null
        if (!sessionPresent) return "세션 종료"
        if (liveStatus == HudSession.Status.WORKING) return "세션 작업 재개"
        if (kind == Notice.Kind.BLOCKED && liveStatus != HudSession.Status.BLOCKED) {
            return "확인 대기 해제(${liveStatus?.name ?: "UNKNOWN"})"
        }
        return null
    }

    /**
     * 화면 자동 꺼짐을 막아야 하는지 판단한다.
     * 듣기([listening]), 전송 대기·전송 중([userTurn] != [UserTurn.NONE]), 답 기다림([awaiting] > 0),
     * 낭독([speaking]), 이어 듣기 대기([followUpPending]) 등 활성 대화 진행 중이거나
     * 사용자가 메인 HUD 포그라운드 상시 유지([alwaysOn])를 켠 경우 true 를 돌려준다.
     */
    fun shouldKeepScreenOn(
        listening: Boolean,
        followUpPending: Boolean,
        speaking: Boolean = false,
        userTurn: UserTurn = UserTurn.NONE,
        awaiting: Int = 0,
        alwaysOn: Boolean = false,
    ): Boolean = alwaysOn || listening || followUpPending || speaking || userTurn != UserTurn.NONE || awaiting > 0

    /** 전송 실패 시 사용자에게 읽어 줄 짧은 사유를 구분한다(타임아웃·네트워크·일반 오류). */
    fun sendFailureMessage(timeout: Boolean, ioFailure: Boolean): String = when {
        timeout -> "PC 응답이 늦어 전송을 확인하지 못했습니다."
        ioFailure -> "PC에 닿지 못했습니다."
        else -> "예상하지 못한 오류가 났습니다."
    }

    /** 전송이 일정 시간 이상 걸릴 때 지연 안내를 말해도 되는지 판단한다. */
    fun shouldSpeakSlowSend(
        sending: Boolean,
        sent: Boolean,
        stopped: Boolean,
        quiet: Boolean,
    ): Boolean = sending && !sent && !stopped && !quiet

    /**
     * HUD·오버레이 코어를 터치했을 때의 동작을 결정한다.
     * [sinceSpeechCutMs] 는 코어로 말을 끊은 뒤 지난 시간(끊은 적이 없으면 음수). 블루투스는 이미 보낸 소리가
     * 끊은 뒤에도 잠깐 나오므로, 그동안의 터치는 "다시 부르기"가 아니라 "그만"으로 읽는다.
     */
    fun coreTapAction(
        listening: Boolean,
        ackPending: Boolean,
        userTurn: UserTurn,
        speakerBusy: Boolean,
        sinceSpeechCutMs: Long = -1L,
        bluetoothAudio: Boolean = false,
    ): CoreTapAction = when {
        userTurn == UserTurn.SENDING -> CoreTapAction.IGNORE
        listening || ackPending || userTurn == UserTurn.CONFIRMING || speakerBusy -> CoreTapAction.CANCEL
        sinceSpeechCutMs in 0 until (if (bluetoothAudio) CUT_TAIL_BLUETOOTH_MS else CUT_TAIL_SPEAKER_MS) -> CoreTapAction.ALREADY_STOPPED
        else -> CoreTapAction.START
    }

    /** 말을 끊은 뒤에도 소리가 남아 들릴 수 있는 시간. */
    const val CUT_TAIL_BLUETOOTH_MS = 1_500L
    const val CUT_TAIL_SPEAKER_MS = 500L

    private val ALWAYS_HANDS_FREE_TRIGGERS = setOf(
        "voice-command",
        "wake-word-bt",
        "wake-word",
        "headset",
        "assist-keyguard",
    )

    private val TOUCH_TRIGGERS = setOf(
        "hud",
        "overlay",
        "assist",
        "notification",
        "button",
    )

    /**
     * 이 호출 경로가 화면이 꺼지거나 다른 앱으로 가려져도 답 뒤 이어 듣기를 허용할 핸즈프리 턴인지.
     * 이어폰·호출어·잠금화면 호출은 항상 허용하고, 폰 터치 호출(`hud`, `overlay`, `assist`, `notification`, `button`)은
     * 차량 블루투스나 블루투스 이어폰 등 블루투스 오디오가 연결된 상태일 때 허용한다.
     */
    fun isHandsFreeTrigger(trigger: String, bluetoothAudioConnected: Boolean): Boolean =
        trigger in ALWAYS_HANDS_FREE_TRIGGERS || (bluetoothAudioConnected && trigger in TOUCH_TRIGGERS)

    /**
     * 답을 다 말한 뒤 자동으로 다시 들을지.
     * 옵션이 켜져 있고, 카드나 HUD 화면이 보이거나 핸즈프리 턴([handsFree])인 상태에서,
     * 대화를 닫는 맺음말 표시([closing])가 없으며 소리 있는 정상 답이 중단 없이 끝났고,
     * 다른 작업(듣기·전송·남은 답 기다리기·남은 말하기)이 없을 때만 true.
     * 호출어 대기 모드가 꺼져 있어 질문형 응답만 이어 들어야 하면([requireQuestion] == true) [isQuestion] 도 참이어야 한다.
     * 이어 듣기 옵션이 꺼져 있더라도([enabled] == false) [allowQuestionWhenDisabled] 가 참이고 질문형 응답([isQuestion])이면 허용한다.
     */
    fun shouldFollowUp(
        enabled: Boolean,
        uiVisible: Boolean,
        isReply: Boolean,
        silent: Boolean,
        completed: Boolean,
        listening: Boolean,
        userTurn: UserTurn,
        awaiting: Int,
        speakerBusy: Boolean,
        handsFree: Boolean = false,
        closing: Boolean = false,
        requireQuestion: Boolean = false,
        isQuestion: Boolean = true,
        allowQuestionWhenDisabled: Boolean = false,
    ): Boolean = followUpBlockReason(
        enabled = enabled,
        uiVisible = uiVisible,
        isReply = isReply,
        silent = silent,
        completed = completed,
        listening = listening,
        userTurn = userTurn,
        awaiting = awaiting,
        speakerBusy = speakerBusy,
        handsFree = handsFree,
        closing = closing,
        requireQuestion = requireQuestion,
        isQuestion = isQuestion,
        allowQuestionWhenDisabled = allowQuestionWhenDisabled,
    ) == null

    /** 이어 듣기를 건너뛸 사유(통과하면 null). 진단 로그에 막힌 조건을 그대로 남기기 위해 쓴다. */
    fun followUpBlockReason(
        enabled: Boolean,
        uiVisible: Boolean,
        isReply: Boolean,
        silent: Boolean,
        completed: Boolean,
        listening: Boolean,
        userTurn: UserTurn,
        awaiting: Int,
        speakerBusy: Boolean,
        handsFree: Boolean = false,
        closing: Boolean = false,
        requireQuestion: Boolean = false,
        isQuestion: Boolean = true,
        allowQuestionWhenDisabled: Boolean = false,
    ): String? {
        val reasons = ArrayList<String>(4)
        if (closing) reasons += "closing marker"
        if (!closing && requireQuestion && !isQuestion) reasons += "wakeWordOff, notQuestion"
        if (!enabled && !(allowQuestionWhenDisabled && isQuestion)) {
            reasons += if (allowQuestionWhenDisabled) "enabled=false, notQuestion" else "enabled=false"
        }
        if (!uiVisible && !handsFree) reasons += "uiVisible=false, handsFree=false"
        if (!isReply) reasons += "isReply=false"
        if (silent) reasons += "silent=true"
        if (!completed) reasons += "completed=false"
        if (listening) reasons += "listening=true"
        if (userTurn != UserTurn.NONE) reasons += "userTurn=${userTurn.name}"
        if (awaiting != 0) reasons += "awaiting=$awaiting"
        if (speakerBusy) reasons += "speakerBusy=true"
        return if (reasons.isEmpty()) null else reasons.joinToString(", ")
    }

    fun notHeardAction(cancelled: Boolean, autoListening: Boolean, nothingSaid: Boolean): NotHeardAction = when {
        cancelled && nothingSaid -> NotHeardAction.CANCELLED
        autoListening && nothingSaid -> NotHeardAction.SILENT
        else -> NotHeardAction.ERROR
    }

    /**
     * 같은 말을 [windowMs] 안에 또 읽지 않는다(두 턴이 한 답으로 끝났을 때의 중복 방지).
     * 단, 실패 안내는 매 턴의 결과라 연속으로 실패해도 삼키지 않는다.
     */
    fun shouldSuppressDuplicate(
        text: String,
        lastSaid: String,
        elapsedMs: Long,
        windowMs: Long,
        isError: Boolean,
    ): Boolean = !isError && text == lastSaid && elapsedMs in 0 until windowMs

    private val TRAILING_CLOSERS = Regex("""[\s"'”’)\]」』]+$""")
    private val TRAILING_PUNCT = Regex("""[.!。…\s"'”’)\]」』]+$""")
    private val QUESTION_ENDINGS = Regex(
        """(?:까요|습니까|합니까|입니까|됩니까|있습니까|없습니까|맞습니까|괜찮습니까|시겠어요|인가요|건가요|맞나요|괜찮나요|괜찮으신가요|가능한가요|되나요|있나요|없나요|필요하나요|원하시나요|원하세요|어떠세요|어떠신가요|말씀하(?:십시오|세요)|(?:알려|말씀해|확인해|선택해|결정해|답해|골라)\s*(?:주세요|주십시오)|(?:확인|답변|선택|결정)\s*부탁드립니다)$""",
    )
    private val CLOSING_MARKER_REGEX = Regex("""<!--\s*end\s*-->""", RegexOption.IGNORE_CASE)
    private val FENCED_CODE_REGEX = Regex("```.*?(```|\\z)", RegexOption.DOT_MATCHES_ALL)
    private val HORIZONTAL_RULE_REGEX = Regex("""^\s*(?:[-*_]\s*){3,}$""")
    private val TABLE_SEP_REGEX = Regex("""^\s*\|?[\s:|-]{3,}\|?\s*$""")
    private val HEADING_OR_TABLE_REGEX = Regex("""^\s*(?:#{1,6}\s+|\|)""")
    private val LIST_ITEM_REGEX = Regex("""^\s*(?:[-*+]|\d+\.)\s+""")
    private val INDENTED_LINE_REGEX = Regex("""^\s+""")
    private val BLOCKQUOTE_PREFIX_REGEX = Regex("""^\s*(?:> ?)+""")
    private val SENTENCE_SPLIT = Regex("(?<=[.?!…。])\\s+")
    private val SENTENCE_END_PUNCT = Regex("""[.?!…。:]\s*$""")
    private val TRAILING_PAREN_NOTE_REGEX = Regex("""\s*\([^()]{1,180}\)\s*$""")
    private val RHETORICAL_LEAD_REGEX = Regex("""(?:^|\s)(?:왜|어째서)\s""")
    private val RHETORICAL_END_REGEX = Regex("""(?:일까요|(?:인|는)\s*걸까요)$""")
    private const val MAX_TRAILING_NOTE_CHARS = 90
    private const val MAX_OPTION_LIST_ITEMS = 5

    /** 문장이 질문이나 사용자 확인 요청으로 끝나는지 판단한다. */
    fun looksLikeQuestion(text: String): Boolean {
        val stripped = text.trim().replace(TRAILING_CLOSERS, "")
        if (stripped.isEmpty()) return false
        if (stripped.endsWith('?') || stripped.endsWith('？')) return true
        val noPunct = stripped.replace(TRAILING_PUNCT, "")
        if (noPunct.isEmpty()) return false
        return QUESTION_ENDINGS.containsMatchIn(noPunct)
    }

    private fun sanitizeForTrailingExtraction(rawText: String): String = rawText
        .replace(CLOSING_MARKER_REGEX, "")
        .replace(FENCED_CODE_REGEX, "\n코드 생략.\n")
        .replace(Speakable.CONVERSATION_META_LINE_REGEX, "")
        .replace(Speakable.REMOTE_META_LINE_REGEX, "")
        .replace(Speakable.CONVERSATION_ID_REGEX, "")

    /**
     * 원문 응답(마크다운·코드 블록 포함 가능)의 마지막 문단을 음성용으로 다듬어 추출한다.
     * 의미 있는 문장이 없으면 null.
     */
    private fun extractTrailingParagraph(rawText: String): String? {
        if (rawText.isBlank()) return null
        val sanitized = sanitizeForTrailingExtraction(rawText)
        val lines = sanitized.lines()
        var end = lines.lastIndex
        while (end >= 0 && isIgnorableTrailingLine(lines[end])) end--
        if (end < 0) return null

        val lastLine = lines[end]
        val endQuoteDepth = blockquoteDepth(lastLine)
        val lastBody = stripBlockquote(lastLine)
        val collected = ArrayList<String>()
        collected += lastLine

        // 마지막 줄만 다듬었을 때 짧은 꼬리("진행할까요?")이거나 들여쓴 이어쓰기 줄이면 직전 문맥 줄을 함께 묶는다.
        val lastClean = Speakable.clean(lastLine, maxChars = Int.MAX_VALUE)
        val isStandaloneBlockStart = HEADING_OR_TABLE_REGEX.containsMatchIn(lastBody) ||
            LIST_ITEM_REGEX.containsMatchIn(lastBody)
        val wantPrev = !isStandaloneBlockStart &&
            (INDENTED_LINE_REGEX.containsMatchIn(lastBody) || lastClean.length < 12)

        if (wantPrev) {
            var i = end - 1
            while (i >= 0 && collected.size < 4) {
                val prev = lines[i]
                if (isIgnorableTrailingLine(prev)) break
                if (blockquoteDepth(prev) != endQuoteDepth) break
                val prevBody = stripBlockquote(prev)
                if (HEADING_OR_TABLE_REGEX.containsMatchIn(prevBody)) break
                if (SENTENCE_END_PUNCT.containsMatchIn(prevBody.trimEnd())) break
                val nextBody = stripBlockquote(lines[i + 1])
                if (LIST_ITEM_REGEX.containsMatchIn(prevBody)) {
                    if (INDENTED_LINE_REGEX.containsMatchIn(nextBody)) collected += prev
                    break
                }
                collected += prev
                i--
            }
        }

        val block = collected.asReversed().joinToString("\n")
        return Speakable.clean(block, maxChars = Int.MAX_VALUE).ifBlank { null }
    }

    /**
     * 원문 응답(마크다운·코드 블록 포함 가능)의 마지막 문장을 앞부분 잘림 없이 추출해 음성용으로 다듬는다.
     * 의미 있는 문장이 없으면 null.
     */
    fun extractTrailingSentence(rawText: String): String? {
        val cleaned = extractTrailingParagraph(rawText) ?: return null
        return cleaned.split(SENTENCE_SPLIT)
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() }
    }

    /**
     * 원문 응답(마크다운·코드 블록 포함 가능)의 마지막 문단이 질문이나 확인 요청으로 끝나는지 검사해,
     * 질문이면 음성으로 읽을 수 있게 다듬은 마지막 질문 문장을 돌려준다(아니면 null).
     * - 끝의 `/twin` 메타데이터 줄(`conversation_id=...`)은 사전 제거한다.
     * - 질문 바로 뒤에 괄호 참고문(`(참고: …)`)이나 짧은 부연 평서문 1문장이 붙은 경우에도 원문 질문을 유지한다.
     * - 앞부분의 수사적 질문("왜 실패했을까요? 원인은 …")은 오탐하지 않는다.
     */
    fun extractTrailingQuestion(rawText: String): String? {
        val paragraph = extractTrailingParagraph(rawText) ?: return null
        val sentences = paragraph.split(SENTENCE_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
        val last = sentences.lastOrNull() ?: return null
        if (looksLikeQuestion(last)) return last

        // 1) 질문 바로 뒤에 괄호 참고문("…푸시할까요? (참고: …)")이 붙은 경우 괄호 꼬리를 떼고 직전 질문을 확인한다.
        val withoutParen = paragraph.replace(TRAILING_PAREN_NOTE_REGEX, "").trim()
        if (withoutParen.isNotEmpty() && withoutParen != paragraph) {
            val beforeParen = withoutParen.split(SENTENCE_SPLIT).map { it.trim() }.lastOrNull { it.isNotEmpty() }
            if (beforeParen != null && looksLikeQuestion(beforeParen)) return beforeParen
        }

        // 2) 행동·결정 질문 바로 뒤에 짧은 부연 설명 평서문 1문장("…시작할까요? 내용은 …입니다.")이 붙은 경우.
        if (sentences.size >= 2 && last.length <= MAX_TRAILING_NOTE_CHARS) {
            val prev = sentences[sentences.lastIndex - 1]
            if (isActionableQuestion(prev)) return prev
        }
        // 3) 행동·결정 질문 바로 뒤에 짧은 선택지 목록(1~5개)이 이어진 경우.
        return extractQuestionBeforeTrailingList(rawText)
    }

    /**
     * 응답이 짧은 선택지 목록(불릿·번호 1~5개)으로 끝나고 그 직전 문단이 행동·결정 질문이면 그 질문을 돌려준다.
     * 평서문+목록, 수사적 질문+목록, 6개 초과 장문 목록은 오탐 방지를 위해 null 을 돌려준다.
     */
    private fun extractQuestionBeforeTrailingList(rawText: String): String? {
        if (rawText.isBlank()) return null
        val lines = sanitizeForTrailingExtraction(rawText).lines()
        var end = lines.lastIndex
        while (end >= 0 && isIgnorableTrailingLine(lines[end])) end--
        if (end < 0) return null
        val lastBody = stripBlockquote(lines[end])
        if (!LIST_ITEM_REGEX.containsMatchIn(lastBody) && !INDENTED_LINE_REGEX.containsMatchIn(lastBody)) {
            return null
        }

        var i = end
        var itemCount = 0
        var blankRun = 0
        var sawListItem = false
        while (i >= 0) {
            val raw = lines[i]
            if (isIgnorableTrailingLine(raw)) {
                blankRun++
                if (blankRun > 1) break
                i--
                continue
            }
            val body = stripBlockquote(raw)
            if (HEADING_OR_TABLE_REGEX.containsMatchIn(body)) return null
            if (LIST_ITEM_REGEX.containsMatchIn(body)) {
                sawListItem = true
                blankRun = 0
                itemCount++
                if (itemCount > MAX_OPTION_LIST_ITEMS) return null
                i--
                continue
            }
            if (INDENTED_LINE_REGEX.containsMatchIn(body)) {
                blankRun = 0
                i--
                continue
            }
            break
        }
        if (!sawListItem || itemCount !in 1..MAX_OPTION_LIST_ITEMS || i < 0) return null

        val qLines = ArrayList<String>()
        val quoteDepth = blockquoteDepth(lines[i])
        var j = i
        while (j >= 0 && qLines.size < 4) {
            val prev = lines[j]
            if (isIgnorableTrailingLine(prev)) break
            if (blockquoteDepth(prev) != quoteDepth) break
            val prevBody = stripBlockquote(prev)
            if (HEADING_OR_TABLE_REGEX.containsMatchIn(prevBody) || LIST_ITEM_REGEX.containsMatchIn(prevBody)) break
            if (j < i && SENTENCE_END_PUNCT.containsMatchIn(prevBody.trimEnd())) break
            qLines += prev
            j--
        }
        val qParagraph = Speakable.clean(qLines.asReversed().joinToString("\n"), maxChars = Int.MAX_VALUE).ifBlank { return null }
        val qSentence = qParagraph.split(SENTENCE_SPLIT).map { it.trim() }.lastOrNull { it.isNotEmpty() } ?: return null
        return qSentence.takeIf { isActionableQuestion(it) }
    }

    /** 스스로 묻고 답하는 수사적 질문이 아니라 사용자에게 결정·진행 여부를 묻는 질문인지 판별한다. */
    private fun isActionableQuestion(sentence: String): Boolean {
        if (!looksLikeQuestion(sentence)) return false
        val core = sentence.trim().replace(TRAILING_CLOSERS, "").replace(TRAILING_PUNCT, "").trimEnd('?', '？')
        if (RHETORICAL_LEAD_REGEX.containsMatchIn(core)) return false
        if (RHETORICAL_END_REGEX.containsMatchIn(core)) return false
        // 과거·원인 추측형("~했을까요", "~달라졌을까요", "~고쳤을까요"): "을까요" 앞 글자의 종성이 'ㅆ'(20)이면 자문자답으로 제외한다.
        val idx = core.lastIndexOf("을까요")
        if (idx > 0) {
            val prev = core[idx - 1]
            if (prev in '\uAC00'..'\uD7A3' && (prev.code - 0xAC00) % 28 == 20) return false
        }
        return true
    }

    private fun isIgnorableTrailingLine(line: String): Boolean =
        line.isBlank() || HORIZONTAL_RULE_REGEX.matches(line) || TABLE_SEP_REGEX.matches(line)

    private fun blockquoteDepth(line: String): Int =
        BLOCKQUOTE_PREFIX_REGEX.find(line)?.value?.count { it == '>' } ?: 0

    private fun stripBlockquote(line: String): String =
        line.replace(BLOCKQUOTE_PREFIX_REGEX, "")

    /**
     * 단일 보고 알림이 사용자의 답이나 확인을 기다리는 성격인지 판단한다.
     * - 확인 대기([Notice.Kind.BLOCKED])는 항상 true.
     * - 완료 보고([Notice.Kind.DONE])에 원문([rawDetail])이 있으면 원문 끝 문장을 단일 기준으로 판정해,
     *   요약 모델이 비질문 원문을 질문형으로 오변환해도 이어 듣기가 잘못 열리지 않게 한다.
     * - 원문이 없을 때만 실제 읽는 문구([spokenText])로 폴백 판정한다.
     */
    fun isQuestionAnnouncement(
        kind: Notice.Kind,
        spokenText: String,
        rawDetail: String? = null,
    ): Boolean = when {
        kind == Notice.Kind.BLOCKED -> true
        !rawDetail.isNullOrBlank() -> extractTrailingQuestion(rawDetail) != null
        else -> looksLikeQuestion(spokenText)
    }

    /**
     * 보고 알림을 읽은 뒤 이어 듣기를 열 후보인지 판단한다.
     * - 옵션([optionEnabled])이 켜져 있고 소리 있는 보고([silent] == false)여야 한다.
     * - 이번 보고가 확인 대기([Notice.Kind.BLOCKED])이거나 읽는 문구·원문([rawDetail])이 질문·확인으로 끝나면
     *   대기 중인 다른 보고가 있더라도 먼저 이어 듣기를 연다(남은 보고는 이어 듣기·대화가 끝난 뒤 재생).
     * 실제 마이크 열기 여부는 기존 이어 듣기 게이트([followUpBlockReason])를 그대로 따른다.
     */
    fun shouldFollowUpAnnouncement(
        optionEnabled: Boolean,
        silent: Boolean,
        kind: Notice.Kind,
        spokenText: String,
        rawDetail: String? = null,
    ): Boolean {
        if (!optionEnabled || silent) return false
        return isQuestionAnnouncement(kind, spokenText, rawDetail)
    }

    /**
     * 호출어·이어폰 버튼 등 직접 호출 시 하단 어시스턴트 오버레이 카드를 띄울지 판단한다.
     * - 무음 시험([quiet])이 아니고, 화면이 켜져 있으며 잠금이 풀린 상태([screenInteractiveUnlocked])여야 한다.
     * - 메인 앱 HUD([hudVisible])가 이미 포그라운드에 열려 있으면 같은 상태 UI가 중복 표시되므로 띄우지 않는다.
     */
    fun shouldShowAssistantOverlay(
        screenInteractiveUnlocked: Boolean,
        hudVisible: Boolean,
        quiet: Boolean = false,
    ): Boolean = !quiet && screenInteractiveUnlocked && !hudVisible

    /**
     * 질문형·확인 대기 보고 알림을 내장 스피커로 읽을 때 이어 듣기 표시용 오버레이를 띄울지 판단한다.
     * - 이미 HUD 나 오버레이가 보이면([uiVisible]) 별도로 띄우지 않는다.
     * - 블루투스 오디오가 연결돼 있으면([bluetoothAudioConnected]) 핸즈프리 경로를 타므로 띄우지 않는다.
     * - 화면이 켜져 있고 잠금이 풀려 있으면([screenInteractiveUnlocked]) 오버레이를 띄워 이어 듣기를 허용한다.
     */
    fun shouldShowPassiveOverlayForAnnouncement(
        candidateFollowUp: Boolean,
        uiVisible: Boolean,
        bluetoothAudioConnected: Boolean,
        screenInteractiveUnlocked: Boolean,
    ): Boolean = candidateFollowUp && !uiVisible && !bluetoothAudioConnected && screenInteractiveUnlocked

    /**
     * 질문형·확인 대기 보고 알림의 이어 듣기를 화면 가시성([uiVisible]) 없이 핸즈프리(`handsFree=true`)로 허용할지 판단한다.
     * 패시브 오버레이는 시각 보조 UI로 띄우되, 낭독 도중 오버레이가 시스템 숨김(`onHide`)이나 탭으로 내려가더라도
     * 질문·확인 보고를 끝까지 들은 사용자가 바로 답할 수 있도록 질문·확인 보고([candidateFollowUp])는 항상 허용한다.
     */
    fun shouldHandsFreeFollowUpAnnouncement(
        candidateFollowUp: Boolean,
        uiVisible: Boolean,
        bluetoothAudioConnected: Boolean,
        screenInteractiveUnlocked: Boolean,
        passiveOverlayRequested: Boolean = false,
    ): Boolean = candidateFollowUp

    /**
     * 낭독이 끝난 시점(또는 유예 대기 종료 시점)에 최종 핸즈프리 이어 듣기 여부를 확정한다.
     * 질문·확인 보고([fromAnnouncement] && [isQuestion])는 낭독 도중 오버레이가 숨겨지거나 화면이 꺼져도
     * 끝까지 낭독됐다면(`completed=true`) 핸즈프리 이어 듣기를 허용한다.
     * 일반 대화 응답(`fromAnnouncement=false`)이나 비질문 보고(`isQuestion=false`)는 [initialHandsFree] 를 유지한다.
     */
    fun resolveFollowUpHandsFree(
        initialHandsFree: Boolean,
        fromAnnouncement: Boolean,
        isQuestion: Boolean,
        bluetoothAudioConnected: Boolean,
        screenInteractiveUnlocked: Boolean,
    ): Boolean {
        if (initialHandsFree) return true
        return fromAnnouncement && isQuestion
    }
}
