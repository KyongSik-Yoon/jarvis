package com.ksyoon.jarvis

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class SpeakerAudioTest {
    @Test
    fun 응답_오디오_속성은_차량_HFP_전환을_막기_위해_USAGE_MEDIA와_CONTENT_TYPE_SPEECH를_쓴다() {
        assertEquals(AudioAttributes.USAGE_MEDIA, SpeakerAudio.RESPONSE_USAGE)
        assertEquals(AudioAttributes.CONTENT_TYPE_SPEECH, SpeakerAudio.RESPONSE_CONTENT_TYPE)
        assertEquals(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK, SpeakerAudio.RESPONSE_FOCUS_GAIN)
        assertNotEquals(AudioAttributes.USAGE_ASSISTANT, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION, SpeakerAudio.RESPONSE_USAGE)
        assertNotEquals(AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING, SpeakerAudio.RESPONSE_USAGE)
    }

    @Test
    fun 오디오_모드와_라우팅_장치_타입_이름을_진단용으로_변환한다() {
        assertEquals("NORMAL", SpeakerAudio.audioModeName(AudioManager.MODE_NORMAL))
        assertEquals("IN_COMMUNICATION", SpeakerAudio.audioModeName(AudioManager.MODE_IN_COMMUNICATION))
        assertEquals("IN_CALL", SpeakerAudio.audioModeName(AudioManager.MODE_IN_CALL))
        assertEquals("BLUETOOTH_A2DP", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertEquals("BLUETOOTH_SCO", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BLUETOOTH_SCO))
        assertEquals("BUILTIN_SPEAKER", SpeakerAudio.deviceTypeName(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
    }

    @Test
    fun 기기_TTS_재연결_재시도는_재생_시작_전_첫_실패에서만_1회_허용한다() {
        assertEquals(true, SpeakerAudio.shouldRetryTts(started = false, retried = false))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = true, retried = false))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = false, retried = true))
        assertEquals(false, SpeakerAudio.shouldRetryTts(started = true, retried = true))
    }
}
