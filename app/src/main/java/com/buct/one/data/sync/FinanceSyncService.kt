package com.buct.one.data.sync

import android.content.Context
import com.buct.course.manager.UserManager
import com.buct.one.data.model.DomainSlice
import com.buct.one.data.model.FinanceSnapshot
import com.buct.one.data.session.SidPortalSessionVault
import com.buct.one.data.source.finance.FinanceClient
import com.buct.one.data.source.finance.FinanceParser
import com.buct.one.data.store.FinanceStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 北化财务系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）同步服务。
 *
 * 包结构约束：sync -> source, store, session, model；严禁依赖 ui。
 * 复用统一身份认证根凭证（SidPortalSessionVault）并在会话过期时自动触发 SsoSilentRelogin。
 */
class FinanceSyncService private constructor(
    private val appContext: Context,
    private val store: FinanceStore,
    private val client: FinanceClient
) {
    private val syncMutex = Mutex()

    @Volatile
    private var lastRestoredSidCookie: String = ""

    private val _financeState = MutableStateFlow(store.read(FinanceParser.PARSER_VERSION))
    val financeState: StateFlow<DomainSlice<FinanceSnapshot>> = _financeState.asStateFlow()

    private val _syncing = MutableStateFlow(false)
    val syncing: StateFlow<Boolean> = _syncing.asStateFlow()

    init {
        restoreSidPortalCookies()
    }

    fun hasSavedSsoSession(): Boolean = SidPortalSessionVault.hasAnyCookie(appContext)

    fun canAutoSync(): Boolean = hasSavedSsoSession() || SsoSilentRelogin.hasSavedCredentials(appContext)

    fun needsParserUpgrade(): Boolean {
        val current = _financeState.value
        return current.data != null && current.provenance.parserVersion < FinanceParser.PARSER_VERSION
    }

    private fun resolveFallbackUserId(): String = runCatching {
        val um = UserManager.getInstance().apply { init(appContext) }
        um.studentId?.trim().takeIf { !it.isNullOrBlank() } ?: um.username.trim()
    }.getOrDefault("")

    private fun restoreSidPortalCookies() {
        val (sidCookies, _) = SidPortalSessionVault.readCookies(appContext)
        if (sidCookies.isNotBlank() && sidCookies != lastRestoredSidCookie) {
            client.importSidPortalCookies(sidCookies)
            client.invalidateSession()
            lastRestoredSidCookie = sidCookies
        }
    }

    private fun persistSidPortalCookies() {
        val currentSid = client.exportSidPortalCookieHeader()
        if (currentSid.isNotBlank() && currentSid != lastRestoredSidCookie) {
            SidPortalSessionVault.saveSidPortalCookies(appContext, currentSid)
            lastRestoredSidCookie = currentSid
        }
    }

    suspend fun refresh(userInitiated: Boolean = false): Result<DomainSlice<FinanceSnapshot>> =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                _syncing.value = true
                try {
                    val sidBefore = SidPortalSessionVault.readCookies(appContext).first
                    val fallbackUid = resolveFallbackUserId()
                    restoreSidPortalCookies()
                    val snapshot = try {
                        client.fetchFullSnapshot(fallbackUserId = fallbackUid)
                    } catch (e: Exception) {
                        if (!SsoSilentRelogin.isAuthFailure(e)) throw e
                        val relogined = SsoSilentRelogin.attemptRelogin(
                            context = appContext,
                            sidSnapshotBefore = sidBefore,
                            bypassCooldown = userInitiated
                        ) { username, passwordChars ->
                            val ok = client.loginWithSidCredentials(username, passwordChars).isSuccess
                            if (ok) persistSidPortalCookies()
                            ok
                        }
                        if (!relogined) throw e
                        restoreSidPortalCookies()
                        client.fetchFullSnapshot(fallbackUserId = fallbackUid)
                    }
                    persistSidPortalCookies()
                    val committed = store.commitSuccess(
                        snapshot = snapshot,
                        parserVersion = FinanceParser.PARSER_VERSION
                    )
                    _financeState.value = committed
                    Result.success(committed)
                } catch (e: Exception) {
                    val failed = store.commitFailure(
                        errorMessage = e.message ?: "财务数据同步失败",
                        parserVersion = FinanceParser.PARSER_VERSION
                    )
                    _financeState.value = failed
                    Result.failure(e)
                } finally {
                    _syncing.value = false
                }
            }
        }

    suspend fun loginAndSync(username: String, passwordChars: CharArray): Result<DomainSlice<FinanceSnapshot>> =
        withContext(Dispatchers.IO) {
            syncMutex.withLock {
                _syncing.value = true
                try {
                    val cleanUser = username.trim()
                    val loginRes = client.loginWithSidCredentials(cleanUser, passwordChars)
                    if (loginRes.isFailure) {
                        val msg = loginRes.exceptionOrNull()?.message ?: "统一身份认证登录失败"
                        val failed = store.commitFailure(msg, FinanceParser.PARSER_VERSION)
                        _financeState.value = failed
                        return@withContext Result.failure(loginRes.exceptionOrNull() ?: IllegalStateException(msg))
                    }
                    SsoSilentRelogin.resetCooldown()
                    persistSidPortalCookies()
                    val snapshot = client.fetchFullSnapshot(fallbackUserId = cleanUser)
                    val committed = store.commitSuccess(
                        snapshot = snapshot,
                        parserVersion = FinanceParser.PARSER_VERSION
                    )
                    _financeState.value = committed
                    Result.success(committed)
                } catch (e: Exception) {
                    val failed = store.commitFailure(
                        errorMessage = e.message ?: "财务数据同步失败",
                        parserVersion = FinanceParser.PARSER_VERSION
                    )
                    _financeState.value = failed
                    Result.failure(e)
                } finally {
                    passwordChars.fill('\u0000')
                    _syncing.value = false
                }
            }
        }

    suspend fun clearCache() = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            client.invalidateSession()
            _financeState.value = store.clear(FinanceParser.PARSER_VERSION)
        }
    }

    companion object {
        @Volatile
        private var instance: FinanceSyncService? = null

        fun getInstance(context: Context): FinanceSyncService {
            return instance ?: synchronized(this) {
                instance ?: FinanceSyncService(
                    appContext = context.applicationContext,
                    store = FinanceStore(context.applicationContext),
                    client = FinanceClient()
                ).also { instance = it }
            }
        }
    }
}
