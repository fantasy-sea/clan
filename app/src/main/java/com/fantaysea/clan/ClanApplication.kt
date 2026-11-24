package com.fantaysea.clan

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import com.fantaysea.clan.data.AndroidDeviceCredentialStore
import com.fantaysea.clan.data.AndroidDeviceIdentity
import com.fantaysea.clan.data.AppPreferences
import com.fantaysea.clan.data.PendingSessionStore
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.RealClanRepository
import com.fantaysea.clan.media.AudioRouteManager
import com.fantaysea.clan.media.CallManager
import com.fantaysea.clan.media.CallWakeLock
import com.fantaysea.clan.media.ScreenCaptureManager
import com.fantaysea.clan.media.WebRtcManager
import com.fantaysea.clan.session.SessionTerminationCoordinator

/**
 * 进程级依赖容器。
 *
 * WebSocket 连接、设备凭证和 WebRTC 媒体需要跨 Activity 重建存活；repository 放在 Application 中
 * 可避免旋转屏幕后旧 ViewModel 持有已关闭仓库、或新旧连接互相替换的问题。媒体管理器同理：
 * 旋转/重建时会话页只重新绑定渲染器，不能重建 PeerConnection。
 *
 * 此外作为进程级钩子的挂载点：崩溃兜底落盘、前后台切换补发待结束会话。
 */
class ClanApplication : Application() {

    /** 待结束会话的写前日志；进程被强杀后靠它在新进程补发 endSession。 */
    val pendingSessionStore: PendingSessionStore by lazy { PendingSessionStore(this) }

    val repository: ClanRepository by lazy {
        RealClanRepository.create(
            baseUrl = BuildConfig.CLAN_API_BASE_URL,
            credentialStore = AndroidDeviceCredentialStore(this),
            pendingSessions = pendingSessionStore,
        )
    }
    /**
     * 设备级稳定标识（OAID + ANDROID_ID）。
     * OAID 只在用户同意隐私提示后由 App 读取；读取失败时自动降级到 ANDROID_ID。
     */
    val deviceIdentity: AndroidDeviceIdentity by lazy { AndroidDeviceIdentity(this) }
    val appPreferences by lazy { AppPreferences(applicationContext) }
    /** 屏幕捕获授权与前台服务共享的进程级状态。 */
    val screenCaptureManager: ScreenCaptureManager by lazy { ScreenCaptureManager(this) }
    /** WebRTC 媒体链路；构造时即开始订阅仓库事件，避免页面进入前丢失 offer/ICE。 */
    val webRtcManager: WebRtcManager by lazy {
        WebRtcManager(this, repository, screenCaptureManager)
    }
    /** 通话音频焦点与路由；与 CallManager 同为进程级，避免页面重建时丢失。 */
    val audioRouteManager: AudioRouteManager by lazy { AudioRouteManager(this) }
    val callWakeLock: CallWakeLock by lazy { CallWakeLock(this) }
    val callManager: CallManager by lazy {
        CallManager(repository, webRtcManager, audioRouteManager, callWakeLock)
    }

    /** 会话结束统一收口：正常结束、异常兜底、冷启动/重连补发。 */
    val sessionTerminationCoordinator: SessionTerminationCoordinator by lazy {
        SessionTerminationCoordinator(
            repository = repository,
            webRtc = webRtcManager,
            callManager = callManager,
            pending = pendingSessionStore,
        )
    }

    override fun onCreate() {
        super.onCreate()

        // 崩溃兜底：保存并链式调用原有 handler；仅在崩溃线程做同步落盘，不做网络调用。
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { sessionTerminationCoordinator.onFatalCrash(error) }
            previous?.uncaughtException(thread, error)
        }

        // 回到前台：补发上次进程遗留的待结束会话。onStop 不结束会话（后台保活本身是需求）。
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                sessionTerminationCoordinator.onAppForeground()
                // 后台期间前台服务类型切换可能被系统拒绝；回前台后补偿确认。
                webRtcManager.ensureCallAudioForegroundType()
            }
        })

        // 订阅 RealtimeReady：冷启动认证完成 / 重连后扫描待结束队列。
        sessionTerminationCoordinator.startObserving()
    }
}
