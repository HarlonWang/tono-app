package com.tono.app.core.analytics

import wang.harlon.eventbase.Event

/**
 * 事件词汇，本文件即唯一权威：加事件加在这里，不要在调用点就地发明。
 * 命名与 TrendingAI 对齐（规范见 eventbase 仓 `docs/telemetry-design.md`），两边看板的 SQL 可以通用。
 *
 * `app_opened` / `app_backgrounded` 由 eventbase-kmp 自动上报；`quota_blocked` 与成单的
 * `checkout_step(step = completed)` 由 tono-api 服务端补发，都不在这里。
 *
 * 枚举值经库的 props 归一化输出为小写名；null 属性在归一化时丢弃，调用点无需判空。
 */
sealed class AppEvent(
    override val name: String,
    override val props: Map<String, Any?> = emptyMap(),
) : Event {

    data class AiRequested(val kind: AiKind, val from: String, val imageCount: Int? = null) :
        AppEvent("ai_requested", mapOf("kind" to kind, "from" to from, "image_count" to imageCount))

    /** 与 [AiRequested] 成对，一次请求恰好一条。 */
    data class AiCompleted(
        val kind: AiKind,
        val outcome: AiOutcome,
        val durationMs: Long? = null,
        val reason: String? = null,
        val tier: String? = null,
    ) : AppEvent(
        "ai_completed",
        mapOf("kind" to kind, "outcome" to outcome, "duration_ms" to durationMs, "reason" to reason, "tier" to tier),
    )

    /** 语音录入转写前的漏斗，一次按住恰好一条；转写成功后的发送另走 [AiRequested]（from = voice）。 */
    data class VoiceInput(val outcome: VoiceInputOutcome, val durationMs: Long? = null) :
        AppEvent("voice_input", mapOf("outcome" to outcome, "duration_ms" to durationMs))

    /** Pro 月度额度的三个节点：提示快用完 / 请求因用完被拦 / 点了「用默认模型继续」；被拦那次的 [AiCompleted] 照发 */
    data class AllowanceNotice(val step: AllowanceStep) :
        AppEvent("allowance_notice", mapOf("step" to step))

    data class AuthStarted(val action: AuthAction, val method: String, val source: String) :
        AppEvent("auth_started", mapOf("action" to action, "method" to method, "source" to source))

    /** 登录面板被直接关掉不发：没有终态的 auth_started 即为放弃。 */
    data class AuthFinished(
        val action: AuthAction,
        val outcome: AuthOutcome,
        val method: String,
        val reason: String? = null,
    ) : AppEvent(
        "auth_finished",
        mapOf("action" to action, "outcome" to outcome, "method" to method, "reason" to reason),
    )

    data object SignedOut : AppEvent("signed_out")

    /** 删号成功；服务端随即把该用户的历史事件匿名化 */
    data object AccountDeleted : AppEvent("account_deleted")

    data class UpsellClicked(val source: String, val target: UpsellTarget) :
        AppEvent("upsell_clicked", mapOf("source" to source, "target" to target))

    /**
     * 订阅漏斗。[store]（app_store / play_store）只在商店结算时带，Paddle 不带，两条路分开读。
     * 商店路的 opened 记在调起系统付款层之前，之后跟一条 canceled / failed，或由服务端补发 completed（付款途中离开订阅页或 App 被杀则没有下文）；
     * failed 也可能没有前置的 opened：[reason] 为 session（建不了会话）/ product（商品没加载到）时付款层根本没弹出。
     * [code] 是 RevenueCat 的错误码名，只在 reason = store 时有。
     */
    data class CheckoutStep(
        val step: CheckoutStepKind,
        val plan: String? = null,
        val attempt: Int? = null,
        val store: String? = null,
        val reason: String? = null,
        val code: String? = null,
    ) : AppEvent(
        "checkout_step",
        mapOf("step" to step, "plan" to plan, "attempt" to attempt, "store" to store, "reason" to reason, "code" to code),
    )

    /** 恢复购买，一次点击至多一条：等待途中离开订阅页就没有。[reason] 与 [code] 只在 outcome = error 时有，取值同 [CheckoutStep]。 */
    data class RestoreFinished(
        val outcome: RestoreOutcome,
        val store: String,
        val reason: String? = null,
        val code: String? = null,
    ) : AppEvent("restore_finished", mapOf("outcome" to outcome, "store" to store, "reason" to reason, "code" to code))
}

enum class AiKind { CHAT }

enum class AiOutcome { OK, ERROR, INTERRUPTED }

enum class VoiceInputOutcome { SENT, CANCELLED, TOO_SHORT, EMPTY, ERROR, PERMISSION_DENIED, PRO_GATE }

enum class AllowanceStep { LOW, EXHAUSTED, SWITCHED_TO_DEFAULT }

enum class AuthAction { SIGN_IN }

enum class AuthOutcome { SUCCESS, ERROR }

enum class UpsellTarget { PRO }

/** completed 由服务端在 webhook 落库时补发，不在这里。canceled / failed 只有商店结算会发，Paddle 收银台在网页上，客户端看不到。 */
enum class CheckoutStepKind { OPENED, CANCELED, FAILED, RECONCILED }

/** none = 恢复流程走完，但这个商店账号下没有可恢复的订阅。 */
enum class RestoreOutcome { RESTORED, NONE, ERROR }
