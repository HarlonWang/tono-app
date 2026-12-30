package com.tono.app.auth

import com.tono.app.core.analytics.AppEvent
import com.tono.app.core.analytics.AuthAction
import com.tono.app.core.analytics.setAnalyticsUser
import com.tono.app.core.analytics.track
import com.tono.app.core.ProCheckout
import com.tono.app.core.billing.StoreBilling
import com.tono.app.core.billing.StoreRestoreResult
import com.tono.app.core.platform.getAppVersion
import com.tono.app.core.platform.getDeviceInfo
import com.tono.app.core.platform.isIosPlatform
import com.tono.app.core.platform.requestLanguage
import com.tono.app.data.local.globalSettingsManager
import com.tono.app.data.remote.API_HOST
import com.tono.app.data.remote.UserRepository
import com.tono.app.data.remote.clearAuthTokenCache
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import wang.harlon.eventbase.Eventbase
import wang.harlon.loginbase.AuthClient
import wang.harlon.loginbase.AuthState as LoginbaseState
import wang.harlon.loginbase.ClientInfo
import wang.harlon.loginbase.ClientPlatform
import wang.harlon.loginbase.RefreshOutcome
import wang.harlon.loginbase.TokenStore

sealed interface AuthState {
    /** 会话尚未从存储恢复，不等于未登录：据此下匿名结论并写进 UI 的地方要先等它落定。 */
    data object Unknown : AuthState
    data object LoggedOut : AuthState

    /**
     * 游客账号：有会话、账号还没有邮箱。未登录用户在商店购买或恢复购买时静默建的（App Store 5.1.1(v)：内购前注册必须可选）。
     * **界面上按未登录对待**（显示登录入口、不出登出与删号），所以判断「已登录」的地方照旧只认 [LoggedIn]；
     * 但请求照常带 token，Pro 也照常同步，要问「有没有会话」用 [hasSession]。
     */
    data object Guest : AuthState
    data object LoggedIn : AuthState
}

/** 有会话可用（邮箱账号或游客账号）：能带 token 请求、要同步 Pro。 */
val AuthState.hasSession: Boolean get() = this is AuthState.LoggedIn || this is AuthState.Guest

interface AuthManager {
    val isSupported: Boolean
    val authState: StateFlow<AuthState>

    /** 请求登录：发布到 [LoginSheetBus]，由 App 根部弹登录面板。[onSuccess] 只在这次登录成功后调用，放弃登录即作废。 */
    fun signIn(source: String, onSuccess: () -> Unit = {})

    fun signOut()

    /**
     * 确保有会话：已有就直接返回，没有就静默建游客账号。只给商店购买 / 恢复购买用，别的地方不该凭空建账号。
     * 返回 false 表示建不出来（断网、限流、本构建不支持）。
     */
    suspend fun ensureSession(): Boolean = false

    /** 业务代码不该调它，鉴权由 [com.tono.app.data.remote.installTonoAuth] 统一处理。 */
    suspend fun getAccessToken(): String?

    suspend fun refreshAccessToken(): String? = null
}

object NoopAuthManager : AuthManager {
    override val isSupported: Boolean = false
    override val authState: StateFlow<AuthState> = MutableStateFlow(AuthState.LoggedOut)
    override fun signIn(source: String, onSuccess: () -> Unit) {}
    override fun signOut() {}
    override suspend fun getAccessToken(): String? = null
}

var globalAuthManager: AuthManager = NoopAuthManager

/** 登录面板请求总线。StateFlow 而非事件流：「当前是否有待处理的登录请求」是状态，重建后收集者能立刻恢复。 */
object LoginSheetBus {
    private val _request = MutableStateFlow<String?>(null)
    val request: StateFlow<String?> = _request

    private var onSuccess: () -> Unit = {}

    fun request(source: String, onSuccess: () -> Unit = {}) {
        this.onSuccess = onSuccess
        _request.value = source
        // 开一条 flow 串起本次登录，终态 auth_finished 用 Eventbase.currentFlow() 接回同一个漏斗
        track(AppEvent.AuthStarted(AuthAction.SIGN_IN, method = "email", source = source), Eventbase.startFlow())
    }

    /** 收起面板；还没登录成功的话，这次请求的 onSuccess 随之作废。 */
    fun clear() {
        _request.value = null
        onSuccess = {}
    }

    /** 登录成功：先收起面板，再接着做被登录打断的事。 */
    fun complete() {
        val resume = onSuccess
        clear()
        resume()
    }
}

/**
 * AuthClient 的单飞刷新锁是实例字段，全进程必须只有一个实例，由 [initLoginbaseAuth] 保证。
 */
class LoginbaseAuthManager(
    val client: AuthClient,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
) : AuthManager {

    override val isSupported: Boolean = true

    private val _authState = MutableStateFlow<AuthState>(AuthState.Unknown)
    override val authState: StateFlow<AuthState> = _authState.asStateFlow()

    // 登出是先清本地档案（含邮箱）再清令牌，中间有一瞬「有会话、没邮箱」。不拦住会被认成游客，
    // 根部随之触发一次 syncMe，把刚清掉的邮箱和 Pro 又写回来
    private val signingOut = MutableStateFlow(false)

    init {
        scope.launch {
            client.restore()
            // 库不区分游客（它没有用户档案）：有会话而本地缓存的邮箱为空即游客。邮箱缓存由 syncMe 按服务端档案写，
            // 登录面板验码成功时也会先写一次（见 onSignedIn），所以两路输入任一变化都要重算
            combine(client.authState, globalSettingsManager.userEmail, signingOut, ::Triple).collect { (state, email, leaving) ->
                if (state is LoginbaseState.SignedOut) {
                    signingOut.value = false
                    // 挂在这里而不是只挂 signOut()：会话被动失效不走那条路，不清 user_id 会一直带在之后的匿名事件上
                    setAnalyticsUser(null)
                    clearAuthTokenCache()
                }
                _authState.value = when (state) {
                    LoginbaseState.Unknown -> AuthState.Unknown
                    is LoginbaseState.SignedOut -> AuthState.LoggedOut
                    // RefreshFailed 不是登出（库文档硬性要求），多半只是弱网
                    LoginbaseState.SignedIn, is LoginbaseState.RefreshFailed -> when {
                        leaving -> AuthState.LoggedOut
                        email.isBlank() -> AuthState.Guest
                        else -> AuthState.LoggedIn
                    }
                }
            }
        }
    }

    override suspend fun ensureSession(): Boolean {
        if (client.accessToken() != null) return true
        // 会话被动失效不走 signOut()，上一个账号的本地档案还留着：邮箱不清，新建的游客会被认成已登录；
        // 商店身份不清，接下来的购买会记到上一个账号名下。聊天模型的选择不属于账号档案，不跟着清
        clearAccountCache()
        return try {
            client.signInAsGuest()
            // 插件可能缓存着「没有 token」，不清的话下一个请求要先吃一次 401 再走刷新
            clearAuthTokenCache()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            true // 并发的另一次调用已经建好会话
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 登录面板验码成功后调用。[guestMayOwnPurchase]：验码前是不是「可能在商店买过的游客」
     * （已是 Pro，或刚付完款还在等 webhook 落库）。
     *
     * 验码时库会带上游客会话，服务端要么把邮箱绑到这个游客账号上（user_id 不变，订阅原地不动），
     * 要么切到该邮箱已有的账号——后一种情况订阅还挂在原游客账号上，要靠恢复购买让 RevenueCat
     * 把它转给当前账号（服务端收 TRANSFER webhook 挪行）。登录后同步一次，user_id 变了就是后一种；
     * 目标账号本身已是 Pro（别的来源）也照样恢复，否则那笔商店订阅会一直留在没人用的游客账号上。
     */
    fun onSignedIn(email: String, guestMayOwnPurchase: Boolean) {
        // 会话从游客换成了邮箱账号却没经过登出，ktor 插件里缓存的还是游客的 token（服务端不吊销旧会话，它仍然有效）
        clearAuthTokenCache()
        val previousUserId = StoreBilling.currentUserId
        globalSettingsManager.setUserEmail(email)
        if (!guestMayOwnPurchase || !StoreBilling.available) return
        scope.launch {
            val users = UserRepository()
            val me = users.syncMe() ?: return@launch
            // 进程刚起、还没同步过时拿不到原 user_id，退回按「Pro 掉了」判断
            val switched = previousUserId?.let { it != me.userId } ?: !globalSettingsManager.currentIsPro()
            if (!switched) return@launch
            if (StoreBilling.restore() == StoreRestoreResult.Restored) {
                ProCheckout.reconcile { users.syncMe() != null && globalSettingsManager.currentIsPro() }
            }
        }
    }

    override fun signIn(source: String, onSuccess: () -> Unit) = LoginSheetBus.request(source, onSuccess)

    override fun signOut() {
        signingOut.value = true
        scope.launch {
            // 本地清理排在 client.signOut() 前：后者要等 DELETE /sessions 返回
            clearLocalUser()
            track(AppEvent.SignedOut)
            setAnalyticsUser(null)
            try {
                client.signOut()
            } finally {
                // 正常情况下收集处见到 SignedOut 就已复位；这里兜住库没走到 SignedOut 的情况，免得之后再登录也一直显示未登录
                signingOut.value = false
            }
        }
    }

    /** 删号第一步：往账号邮箱发删号码。服务端拒删时抛 [wang.harlon.loginbase.AuthError.DELETION_BLOCKED]。 */
    suspend fun sendAccountDeletionCode() = client.sendAccountDeletionCode()

    /**
     * 删号第二步：服务端成功后库已清掉会话（authState 收集处随之清埋点 user），这里补齐 App 自己的本地状态。
     * 失败时抛出、保持登录态，由调用方展示错误。
     */
    suspend fun deleteAccount(code: String) {
        client.deleteAccount(code)
        track(AppEvent.AccountDeleted)
        clearLocalUser()
    }

    private fun clearLocalUser() {
        clearAccountCache()
        globalSettingsManager.followServerDefault()
    }

    /** 只清账号档案（商店身份、邮箱、Pro），不动聊天模型等偏好。 */
    private fun clearAccountCache() {
        StoreBilling.reset()
        globalSettingsManager.setUserEmail(null)
        globalSettingsManager.setIsPro(false)
    }

    override suspend fun getAccessToken(): String? = client.accessToken()

    override suspend fun refreshAccessToken(): String? =
        when (val outcome = client.refresh()) {
            is RefreshOutcome.Success -> outcome.tokens.accessToken
            else -> null
        }
}

private fun loginbaseClientInfo(): ClientInfo? = runCatching {
    ClientInfo(
        appName = "Tono",
        version = getAppVersion(),
        platform = if (isIosPlatform()) ClientPlatform.IOS else ClientPlatform.ANDROID,
        deviceInfo = getDeviceInfo(),
    )
}.getOrNull()

/**
 * 进程级初始化，幂等。传入的 TokenStore 必须同步落盘（服务端「丢回执救活」的配套硬要求），
 * 别改用 App 自己那份异步 apply 的 Settings。
 */
fun initLoginbaseAuth(
    tokenStore: TokenStore,
    httpEngine: () -> HttpClientEngine? = { null },
): LoginbaseAuthManager {
    (globalAuthManager as? LoginbaseAuthManager)?.let { return it }
    val client = AuthClient("$API_HOST/auth", tokenStore) {
        this.httpEngine = httpEngine()
        // 验证码邮件语言：iOS 上 Compose 资源不进 .lproj，库的平台推断恒为 en，故显式给
        localeProvider = { requestLanguage() }
        this.client = loginbaseClientInfo()
    }
    val manager = LoginbaseAuthManager(client)
    globalAuthManager = manager
    return manager
}
