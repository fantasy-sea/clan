package com.fantaysea.clan.media

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 通话期间的音频焦点状态；系统来电等场景会临时或永久夺走焦点。 */
enum class CallAudioFocus {
    NONE,
    GRANTED,
    TRANSIENT_LOSS,
    LOST,
}

/**
 * 语音通话的音频焦点与输出路由。
 *
 * 首版固定听筒输出，不提供扬声器/听筒切换 UI；蓝牙/USB 设备由系统默认路由决定。
 * 所有调用都在 CallManager 的协程上下文中发生，StateFlow 供其观察焦点变化。
 */
class AudioRouteManager(context: Context) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _focusState = MutableStateFlow(CallAudioFocus.NONE)
    val focusState: StateFlow<CallAudioFocus> = _focusState.asStateFlow()

    private var focusRequest: AudioFocusRequest? = null
    private var originalMode: Int = AudioManager.MODE_NORMAL
    private var originalSpeaker: Boolean = false
    private var started = false

    /** 申请焦点并切到通信模式；失败时不改变已有状态。 */
    fun start(): Boolean {
        if (started) return true
        // 真实语音通话语义：长时间持有且不与媒体提示音同级，避免后台被系统误判为临时焦点。
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setOnAudioFocusChangeListener { change ->
                when (change) {
                    AudioManager.AUDIOFOCUS_GAIN -> _focusState.value = CallAudioFocus.GRANTED
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK,
                    -> _focusState.value = CallAudioFocus.TRANSIENT_LOSS

                    AudioManager.AUDIOFOCUS_LOSS -> _focusState.value = CallAudioFocus.LOST
                }
            }
            .build()
        val granted = audioManager.requestAudioFocus(request)
        if (granted != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            Log.w(TAG, "request audio focus failed: $granted")
            return false
        }
        originalMode = audioManager.mode
        originalSpeaker = audioManager.isSpeakerphoneOn
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        runCatching { audioManager.isSpeakerphoneOn = false }
        focusRequest = request
        started = true
        _focusState.value = CallAudioFocus.GRANTED
        return true
    }

    /** 释放焦点并恢复通话前的模式/外放状态。 */
    fun stop() {
        if (!started) return
        runCatching { audioManager.isSpeakerphoneOn = originalSpeaker }
        audioManager.mode = originalMode
        focusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        focusRequest = null
        started = false
        _focusState.value = CallAudioFocus.NONE
    }

    private companion object {
        const val TAG = "ClanCall"
    }
}
