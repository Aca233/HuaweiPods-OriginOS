package moe.chenxy.huaweipods.utils

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioManager
import android.os.SystemClock
import android.view.KeyEvent

@SuppressLint("StaticFieldLeak")
object MediaControl {
    var mContext: Context? = null
    private val audioManager: AudioManager? by lazy {
        mContext?.getSystemService(AudioManager::class.java)
    }

    val isPlaying: Boolean?
        get() = audioManager?.isMusicActive

    @Synchronized
    fun sendPlay() {
        sendKey(KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    @Synchronized
    fun sendPause() {
        sendKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
    }

    @Synchronized
    fun sendPlayPause() {
        if (isPlaying == true) {
            sendPause()
        } else {
            sendPlay()
        }
    }

    fun isMusicActive(context: Context): Boolean = runCatching {
        context.getSystemService(AudioManager::class.java)?.isMusicActive == true
    }.getOrDefault(false)

    @Synchronized
    fun sendPlay(context: Context) {
        sendKey(context.getSystemService(AudioManager::class.java), KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    @Synchronized
    fun sendPause(context: Context) {
        sendKey(context.getSystemService(AudioManager::class.java), KeyEvent.KEYCODE_MEDIA_PAUSE)
    }

    private fun sendKey(keyCode: Int) {
        sendKey(audioManager, keyCode)
    }

    private fun sendKey(manager: AudioManager?, keyCode: Int) {
        val eventTime = SystemClock.uptimeMillis()
        manager?.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, keyCode, 0)
        )
        manager?.dispatchMediaKeyEvent(
            KeyEvent(eventTime, eventTime, KeyEvent.ACTION_UP, keyCode, 0)
        )
    }
}
