package com.tono.app.core

import com.tono.app.core.analytics.AppEvent
import com.tono.app.core.analytics.CheckoutStepKind
import com.tono.app.core.analytics.UpsellTarget
import com.tono.app.core.analytics.track
import com.tono.app.core.billing.StoreBilling
import com.tono.app.data.local.globalSettingsManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** 订阅页统一入口。chat 库没有导航栈，只能靠总线，由根部 App 收集 [requests] 进订阅页。 */
object ProPaywall {
    const val SOURCE_SETTINGS = "settings"

    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val requests: SharedFlow<String> = _requests.asSharedFlow()

    fun open(source: String) {
        track(AppEvent.UpsellClicked(source = source, target = UpsellTarget.PRO))
        _requests.tryEmit(source)
    }
}

/** 下单埋点 + 权益回流对账。权益要等 webhook 落库，必须轮询而不是查一次。 */
object ProCheckout {
    private val RECONCILE_WINDOW = 30.minutes
    private val RETRY_DELAYS = listOf(0.seconds, 3.seconds, 8.seconds, 15.seconds)

    /** Paddle：收银台已外跳。付没付款客户端不知道，所以同时打开对账窗口。 */
    fun markOpened(plan: String) {
        track(AppEvent.CheckoutStep(CheckoutStepKind.OPENED, plan = plan))
        startReconcileWindow()
    }

    /** 商店：付款已成功、等 webhook 落库时才开窗口；窗口还被登录面板当作「游客可能买过」的依据，取消和失败不能开。 */
    fun startReconcileWindow() {
        globalSettingsManager.setCheckoutOpenedAt(Clock.System.now().toEpochMilliseconds())
    }

    fun shouldReconcile(): Boolean {
        val openedAt = globalSettingsManager.currentCheckoutOpenedAt()
        return openedAt > 0 &&
            Clock.System.now().toEpochMilliseconds() - openedAt < RECONCILE_WINDOW.inWholeMilliseconds
    }

    /** 返回第几次尝试拿到权益（1 起）；未到账返回 null，此时窗口刻意不清，付款可能只是没走完。 */
    suspend fun reconcile(refreshPro: suspend () -> Boolean): Int? {
        RETRY_DELAYS.forEachIndexed { index, wait ->
            if (wait > 0.seconds) delay(wait)
            val pro = try {
                refreshPro()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (pro) return index + 1
        }
        return null
    }

    fun markActivated(attempt: Int) {
        val store = StoreBilling.storeName.takeIf { StoreBilling.available }
        track(AppEvent.CheckoutStep(CheckoutStepKind.RECONCILED, attempt = attempt, store = store))
        globalSettingsManager.clearCheckoutOpenedAt()
        _activated.tryEmit(Unit)
    }

    private val _activated = MutableSharedFlow<Unit>(replay = 1, extraBufferCapacity = 1)
    val activated: SharedFlow<Unit> = _activated.asSharedFlow()

    fun consumeActivated() {
        _activated.resetReplayCache()
    }
}
