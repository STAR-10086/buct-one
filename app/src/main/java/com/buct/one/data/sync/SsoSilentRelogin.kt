package com.buct.one.data.sync

import android.content.Context
import android.os.SystemClock
import com.buct.course.manager.SyncSettings
import com.buct.course.manager.UserManager
import com.buct.one.data.session.DiagnosticLog
import com.buct.one.data.session.SidPortalSessionVault
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 统一身份认证（sidportal）跨模块单飞静默重登协调器。
 *
 * 当任一接入统一身份认证的模块（北化在线 / 实践教学 / 第二课堂 / 体测平台）遇到会话过期或无有效 TGT 时，
 * 若本地开启了「在线同步」且已安全保存学号密码，则加锁尝试重登一次并更新 [SidPortalSessionVault]，
 * 并发到达的其它模块可直接复用已刷新的根凭证，避免弹出“请重新登录”打断用户。
 *
 * 包结构约束：sync -> source, store, session, model；严禁依赖 ui。
 */
internal object SsoSilentRelogin {

    private val reloginMutex = Mutex()
    private const val FAILURE_COOLDOWN_MS = 30_000L
    private const val USER_FAILURE_COOLDOWN_MS = 5_000L
    private const val SUCCESS_DEDUP_MS = 3_000L
    private const val TAG = "SsoSilentRelogin"
    private val HTTP_5XX_REGEX = Regex("""HTTP\s*5\d\d""", RegexOption.IGNORE_CASE)
    private val HTTP_5XX_CODES = listOf("500", "502", "503", "504")

    @Volatile
    private var lastFailureAtMs: Long = 0L

    @Volatile
    private var lastSuccessAtMs: Long = 0L

    fun resetCooldown() {
        lastFailureAtMs = 0L
        lastSuccessAtMs = 0L
    }

    fun isAuthFailure(error: Throwable?): Boolean = isAuthFailureMessage(error?.message)

    fun isAuthFailureMessage(message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty()) return false
        // 服务端 5xx / 服务异常不是认证失败，禁止据此触发静默重登
        if (HTTP_5XX_REGEX.containsMatchIn(text)) return false
        if (text.contains("服务异常") || text.contains("服务端异常")) return false
        if (text.contains("HTTP", ignoreCase = true) && HTTP_5XX_CODES.any { text.contains(it) }) return false
        return listOf("登录", "过期", "失效", "会话", "未建立", "认证", "票据", "401", "403")
            .any { keyword -> text.contains(keyword, ignoreCase = true) }
    }

    fun hasSavedCredentials(context: Context): Boolean {
        val app = context.applicationContext
        if (!SyncSettings.enabled(app)) return false
        val user = UserManager.getInstance().apply { init(app) }
        if (user.isDemoMode) return false
        val username = user.username.ifBlank { user.studentId.orEmpty() }
        return username.isNotBlank() && !user.accountPassword.isNullOrEmpty()
    }

    suspend fun attemptRelogin(
        context: Context,
        sidSnapshotBefore: String,
        bypassCooldown: Boolean = false,
        performLogin: suspend (username: String, passwordChars: CharArray) -> Boolean
    ): Boolean = reloginMutex.withLock {
        val app = context.applicationContext
        val latestSid = SidPortalSessionVault.readCookies(app).first
        if (latestSid.isNotBlank() && latestSid != sidSnapshotBefore) {
            DiagnosticLog.i(TAG, "统一身份认证 sid 已由其他流程刷新，跳过静默重登")
            lastFailureAtMs = 0L
            return@withLock true
        }
        val now = SystemClock.elapsedRealtime()
        if (latestSid.isNotBlank() && lastSuccessAtMs > 0L && now - lastSuccessAtMs in 0L until SUCCESS_DEDUP_MS) {
            DiagnosticLog.i(TAG, "静默重登刚成功完成，跳过重复尝试")
            return@withLock true
        }
        if (lastFailureAtMs > 0L) {
            val cooldownMs = if (bypassCooldown) USER_FAILURE_COOLDOWN_MS else FAILURE_COOLDOWN_MS
            val elapsedMs = now - lastFailureAtMs
            if (elapsedMs in 0L until cooldownMs) {
                val remainingMs = cooldownMs - elapsedMs
                if (bypassCooldown) {
                    DiagnosticLog.w(TAG, "静默重登处于短冷却期，跳过本次尝试（剩余 ${remainingMs}ms）")
                } else {
                    DiagnosticLog.w(TAG, "静默重登处于失败冷却期，跳过本次尝试（剩余 ${remainingMs}ms）")
                }
                return@withLock false
            }
        }
        if (!SyncSettings.enabled(app)) {
            DiagnosticLog.i(TAG, "在线同步已关闭，跳过静默重登")
            return@withLock false
        }
        val user = UserManager.getInstance().apply { init(app) }
        if (user.isDemoMode) {
            DiagnosticLog.i(TAG, "演示模式跳过静默重登")
            return@withLock false
        }
        val username = user.username.ifBlank { user.studentId.orEmpty() }
        val password = user.accountPassword
        if (username.isBlank() || password.isNullOrEmpty()) {
            DiagnosticLog.w(TAG, "缺少已保存的账号或密码，无法静默重登")
            return@withLock false
        }

        DiagnosticLog.i(TAG, "开始静默重登统一身份认证")
        val passwordChars = password.toCharArray()
        val ok = try {
            runCatching { performLogin(username, passwordChars) }
                .onFailure { DiagnosticLog.e(TAG, "静默重登抛出异常", it) }
                .getOrDefault(false)
        } finally {
            passwordChars.fill('\u0000')
        }
        if (ok) {
            DiagnosticLog.i(TAG, "静默重登成功")
            lastFailureAtMs = 0L
            lastSuccessAtMs = SystemClock.elapsedRealtime()
        } else {
            DiagnosticLog.w(TAG, "静默重登失败")
            lastFailureAtMs = SystemClock.elapsedRealtime()
            lastSuccessAtMs = 0L
        }
        ok
    }
}
