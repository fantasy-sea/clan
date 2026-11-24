package com.fantaysea.clan

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.fantaysea.clan.core.di.LocalAppPreferences
import com.fantaysea.clan.core.di.LocalCallManager
import com.fantaysea.clan.core.di.LocalClanRepository
import com.fantaysea.clan.core.di.LocalScreenCaptureManager
import com.fantaysea.clan.core.di.LocalSelfDevice
import com.fantaysea.clan.core.di.LocalSessionTerminationCoordinator
import com.fantaysea.clan.core.di.LocalWebRtcManager
import com.fantaysea.clan.core.navigation.AppNavigation
import com.fantaysea.clan.data.AndroidDeviceIdentity
import com.fantaysea.clan.data.AppPreferences
import com.fantaysea.clan.data.repository.ClanRepository
import com.fantaysea.clan.data.repository.DeviceRegistration
import com.fantaysea.clan.media.CallManager
import com.fantaysea.clan.media.ScreenCaptureManager
import com.fantaysea.clan.media.WebRtcManager
import com.fantaysea.clan.session.SessionTerminationCoordinator
import com.fantaysea.clan.ui.screens.consent.PrivacyConsentScreen
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private sealed interface IdentityState {
    data object Loading : IdentityState
    data object Ready : IdentityState
    data class Error(val message: String) : IdentityState
}

@Composable
fun App(
    appPreferences: AppPreferences,
    clanRepository: ClanRepository,
    screenCaptureManager: ScreenCaptureManager,
    webRtcManager: WebRtcManager,
    callManager: CallManager,
    sessionTerminationCoordinator: SessionTerminationCoordinator,
    deviceIdentity: AndroidDeviceIdentity,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var identityState by remember { mutableStateOf<IdentityState>(IdentityState.Loading) }
    var privacyConsent by remember { mutableStateOf<Boolean?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current

    // 先读一次隐私同意状态；未读取完成时显示加载，避免先初始化身份再问用户同意。
    LaunchedEffect(Unit) {
        privacyConsent = runCatching { appPreferences.privacyConsentCompleted.first() }.getOrDefault(false)
    }

    when (privacyConsent) {
        null -> IdentityLoading()
        false -> PrivacyConsentScreen(
            onAgree = {
                scope.launch {
                    appPreferences.setPrivacyConsentCompleted(true)
                    privacyConsent = true
                }
            },
            onDecline = { (context as? Activity)?.finish() },
        )
        true -> {
            LaunchedEffect(attempt) {
                identityState = IdentityState.Loading
                identityState = try {
                    // OAID 只在用户同意后读取；读取失败会自动降级到 ANDROID_ID。
                    val identifiers = deviceIdentity.identifiers(allowOaid = true)
                    clanRepository.initializeSelf(
                        DeviceRegistration(
                            deviceName = Build.MODEL,
                            model = Build.MODEL,
                            androidVersion = Build.VERSION.RELEASE,
                            identifiers = identifiers,
                        ),
                    )
                    IdentityState.Ready
                } catch (error: Exception) {
                    IdentityState.Error(error.message ?: "无法连接服务端")
                }
            }
            when (val state = identityState) {
                IdentityState.Loading -> IdentityLoading()
                IdentityState.Ready -> {
                    val selfDevice by clanRepository.self.collectAsState()
                    // 身份初始化完成即补发上次进程遗留的待结束会话（前移到 WS Ready 之前）。
                    LaunchedEffect(Unit) { sessionTerminationCoordinator.drainPendingEnds() }
                    //传入的值会传递给其下的所有子Composable
                    //其中所有Composable都能够访问LocalAppPreferences
                    CompositionLocalProvider(
                        //在其中提供共享变量，其下的所有Composable都能够访问到声明的一个或多个共享变量
                        LocalAppPreferences provides appPreferences,
                        LocalClanRepository provides clanRepository,
                        LocalSelfDevice provides selfDevice,
                        LocalScreenCaptureManager provides screenCaptureManager,
                        LocalWebRtcManager provides webRtcManager,
                        LocalCallManager provides callManager,
                        LocalSessionTerminationCoordinator provides sessionTerminationCoordinator,
                    ) {
                        AppNavigation()
                    }
                }
                is IdentityState.Error -> IdentityError(state.message, onRetry = { attempt++ })
            }
        }
    }
}

@Composable
private fun IdentityLoading() {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        CircularProgressIndicator()
        Text("正在连接服务端", modifier = Modifier.padding(top = 16.dp))
    }
}

@Composable
private fun IdentityError(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("连接服务端失败", style = MaterialTheme.typography.titleLarge)
        Text(message, modifier = Modifier.padding(vertical = 12.dp))
        Button(onClick = onRetry) { Text("重试") }
    }
}
