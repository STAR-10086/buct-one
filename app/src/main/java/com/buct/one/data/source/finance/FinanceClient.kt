package com.buct.one.data.source.finance

import android.os.SystemClock
import com.buct.course.login.BuctAesCrypto
import com.buct.course.login.BuctDns
import com.buct.course.login.BuctTlsTrustManager
import com.buct.course.login.BuctWebVpn
import com.buct.course.login.BuctWebVpnAuthRequiredException
import com.buct.course.login.BuctWebVpnInterceptor
import com.buct.course.login.BuctWebVpnNetworkInterceptor
import com.buct.course.login.MatchingMemoryCookieJar
import com.buct.one.data.model.FinanceFeeRecord
import com.buct.one.data.model.FinancePayoutRecord
import com.buct.one.data.model.FinanceProfile
import com.buct.one.data.model.FinanceSnapshot
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.net.UnknownHostException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 北化财务系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）原生 HTTP 客户端。
 *
 * 完整认证与协议链路：
 * 1. 携带统一身份认证（sidportal.buct.edu.cn）TGT 访问
 *    `https://sidportal.buct.edu.cn/login?service=https://cwmh.buct.edu.cn/dlpt/caslogin.aspx`
 *    获取一次性 ST 票据并建立财务门户会话（ASP.NET_SessionId / yhbh）；
 * 2. 请求 `https://cwmh.buct.edu.cn/dlpt/jump.aspx?sysid=yssb`（含备选 sysid），
 *    从 302 跳转目标 `https://cwcx.buct.edu.cn/gxzhcxzhb/login?Userid=...&iCypt=...&iStamp=...`
 *    提取动态一次性认证参数；
 * 3. `POST https://cwcx.buct.edu.cn/api-zhcx/login` 换取 Bearer JWT 与 JSESSIONID；
 * 4. 查询学生财务档案（忽略 sfzh）、发放/补助/奖助学金流水（getStudentSRCX）与学费缴纳（getStudentCost）。
 *
 * 网络与安全：
 * - 强制走 [BuctTlsTrustManager]、[BuctDns] 与 [BuctWebVpnInterceptor]（校内直连、校外自动 WebVPN）；
 * - 显式管理 cwmh/cwcx 会话 Cookie，避免 WebVPN 路径改写造成 Cookie Path/Domain 失配。
 */
internal class FinanceClient {
    private val sidCookieJar = MatchingMemoryCookieJar()
    private val sessionLock = Any()

    private val cwmhCookies = LinkedHashMap<String, String>()
    private val cwcxCookies = LinkedHashMap<String, String>()

    @Volatile
    private var jwtToken: String = ""

    @Volatile
    private var tokenExpiresAtMs: Long = 0L

    @Volatile
    private var activeUserId: String = ""

    private val httpClient: OkHttpClient by lazy {
        val trustManager = BuctTlsTrustManager()
        OkHttpClient.Builder()
            .cookieJar(sidCookieJar)
            .followRedirects(false)
            .followSslRedirects(false)
            .sslSocketFactory(trustManager.sslSocketFactory(), trustManager)
            .dns(BuctDns)
            .addInterceptor(BuctWebVpnInterceptor())
            .addNetworkInterceptor(BuctWebVpnNetworkInterceptor())
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    companion object {
        private const val SID_PORTAL_BASE = "https://sidportal.buct.edu.cn"
        private const val CWMH_HOST = "cwmh.buct.edu.cn"
        private const val CWMH_BASE = "https://cwmh.buct.edu.cn"
        private const val CWMH_CAS_SERVICE = "https://cwmh.buct.edu.cn/dlpt/caslogin.aspx"
        private const val CWMH_INDEX_URL = "https://cwmh.buct.edu.cn/dlpt/Newindex.aspx"
        private const val CWCX_HOST = "cwcx.buct.edu.cn"
        private const val CWCX_BASE = "https://cwcx.buct.edu.cn"
        private const val CWCX_API_BASE = "https://cwcx.buct.edu.cn/api-zhcx"
        private const val CWCX_REFERER = "https://cwcx.buct.edu.cn/zl/tjtb"
        private const val CWCX_LOGIN_REFERER = "https://cwcx.buct.edu.cn/gxzhcxzhb/login"

        private val JUMP_SYS_IDS = listOf("yssb", "cwcx", "cwcxf", "yscx", "cwcxx")
        private const val PAGE_LIMIT = 50
        private const val MAX_PAYOUT_PAGES = 10
        private const val MAX_FEE_PAGES = 6
        private const val TOKEN_SOFT_TTL_MS = 20 * 60_000L

        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    fun importSidPortalCookies(rawCookieHeader: String) {
        if (rawCookieHeader.isBlank()) return
        val url = "$SID_PORTAL_BASE/login".toHttpUrl()
        val parsed = rawCookieHeader.split(';').mapNotNull { segment ->
            val trimmed = segment.trim()
            val eq = trimmed.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val name = trimmed.substring(0, eq).trim()
            val value = trimmed.substring(eq + 1).trim()
            if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
            val domain = if (name == "_zte_cid_") "buct.edu.cn" else "sidportal.buct.edu.cn"
            Cookie.Builder()
                .name(name)
                .value(value)
                .domain(domain)
                .path("/")
                .secure()
                .expiresAt(Long.MAX_VALUE)
                .build()
        }
        if (parsed.isNotEmpty()) {
            sidCookieJar.saveFromResponse(url, parsed)
        }
    }

    fun exportSidPortalCookieHeader(): String {
        val probeUrl = "$SID_PORTAL_BASE/login".toHttpUrl()
        val merged = LinkedHashMap<String, String>()
        sidCookieJar.loadForRequest(probeUrl).forEach { c ->
            merged[c.name] = c.value
        }
        sidCookieJar.cookiesSetBy("sidportal.buct.edu.cn", 443).forEach { c ->
            if (!merged.containsKey(c.name) && c.value.isNotBlank()) {
                merged[c.name] = c.value
            }
        }
        return merged.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun invalidateSession() {
        synchronized(sessionLock) {
            jwtToken = ""
            tokenExpiresAtMs = 0L
            cwmhCookies.clear()
            cwcxCookies.clear()
        }
    }

    fun hasActiveToken(): Boolean {
        val token = jwtToken
        return token.isNotBlank() && SystemClock.elapsedRealtime() < tokenExpiresAtMs
    }

    /**
     * 使用学号和密码（CharArray，用完立即清零）原生登录 sidportal 并换取财务查询 JWT。
     */
    fun loginWithSidCredentials(username: String, passwordChars: CharArray): Result<Unit> {
        return try {
            val cleanUser = username.trim()
            val encodedService = URLEncoder.encode(CWMH_CAS_SERVICE, "UTF-8")
            val loginEntry = "$SID_PORTAL_BASE/login?service=$encodedService"

            val entryReq = Request.Builder()
                .url(loginEntry)
                .header("User-Agent", BuctWebVpn.SID_PORTAL_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .get()
                .build()

            var entryHtml = httpClient.newCall(entryReq).execute().use { resp ->
                if (resp.code in 300..399) {
                    val resolved = resolveLocation(resp)
                    if (resolved != null && establishFromCasUrl(resolved, fallbackUserId = cleanUser)) {
                        return Result.success(Unit)
                    }
                }
                if (!resp.isSuccessful) {
                    return Result.failure(IOException("统一身份认证响应异常（HTTP ${resp.code}）"))
                }
                resp.body?.string().orEmpty()
            }

            var parsed = FinanceParser.parseSidPortalPage(entryHtml)
            if (parsed.errorCode.isEmpty() && (parsed.execution.isEmpty() || parsed.croypto.isEmpty())) {
                sidCookieJar.clear()
                entryHtml = httpClient.newCall(entryReq).execute().use { retryResp ->
                    if (retryResp.code in 300..399) {
                        val resolved = resolveLocation(retryResp)
                        if (resolved != null && establishFromCasUrl(resolved, fallbackUserId = cleanUser)) {
                            return Result.success(Unit)
                        }
                    }
                    if (!retryResp.isSuccessful) {
                        return Result.failure(IOException("统一身份认证响应异常（HTTP ${retryResp.code}）"))
                    }
                    retryResp.body?.string().orEmpty()
                }
                parsed = FinanceParser.parseSidPortalPage(entryHtml)
            }
            if (parsed.errorCode.isNotEmpty()) {
                return Result.failure(IOException("统一身份认证页面异常（${parsed.errorCode}）"))
            }
            if (parsed.second.equals("true", ignoreCase = true) ||
                (entryHtml.contains("sso-second") && parsed.second.isNotEmpty())
            ) {
                return Result.failure(IOException("统一身份认证需要短信二次验证，请重新登录统一身份认证"))
            }
            if (parsed.execution.isEmpty() || parsed.croypto.isEmpty()) {
                val pageTitle = runCatching { Jsoup.parse(entryHtml).title().trim() }
                    .getOrDefault("")
                    .take(40)
                    .ifBlank { "无" }
                return Result.failure(
                    IOException("认证页面缺少 execution 或 croypto 参数（title=$pageTitle, len=${entryHtml.length}）")
                )
            }

            val encPwd = BuctAesCrypto.encrypt(parsed.croypto, String(passwordChars))
            val encCaptcha = BuctAesCrypto.encrypt(parsed.croypto, "{}")

            val form = FormBody.Builder()
                .add("type", "UsernamePassword")
                .add("_eventId", "submit")
                .add("username", cleanUser)
                .add("password", encPwd)
                .add("croypto", parsed.croypto)
                .add("execution", parsed.execution)
                .add("captcha_code", "")
                .add("captcha_payload", encCaptcha)
                .add("geolocation", "")
                .build()

            val postReq = Request.Builder()
                .url(loginEntry)
                .header("User-Agent", BuctWebVpn.SID_PORTAL_UA)
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Origin", SID_PORTAL_BASE)
                .header("Referer", loginEntry)
                .post(form)
                .build()

            val nextUrl = httpClient.newCall(postReq).execute().use { resp ->
                if (resp.code !in 300..399) {
                    val postBody = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    val postParsed = if (postBody.isNotBlank()) FinanceParser.parseSidPortalPage(postBody) else null
                    val need2fa = postParsed?.second?.equals("true", ignoreCase = true) == true ||
                        (postBody.contains("sso-second") && !postParsed?.second.isNullOrEmpty()) ||
                        postBody.contains("smsNoPhoneloginForm")
                    return Result.failure(
                        IOException(
                            if (need2fa) "统一身份认证需要短信二次验证，请重新登录统一身份认证"
                            else "统一身份认证登录失败，请检查学号或密码"
                        )
                    )
                }
                resolveLocation(resp)
            }

            if (nextUrl == null || !establishFromCasUrl(nextUrl, fallbackUserId = cleanUser)) {
                return Result.failure(IOException("统一认证换取财务系统会话失败"))
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(mapCampusError(e))
        } finally {
            passwordChars.fill('\u0000')
        }
    }

    /**
     * 复用当前已导入的 sidportal Cookie 建立财务查询会话。
     */
    fun authenticateWithSso(fallbackUserId: String = ""): Boolean {
        val encodedService = URLEncoder.encode(CWMH_CAS_SERVICE, "UTF-8")
        val casEntry = "$SID_PORTAL_BASE/login?service=$encodedService".toHttpUrl()
        return establishFromCasUrl(casEntry, fallbackUserId = fallbackUserId)
    }

    /**
     * 拉取财务系统完整快照（财务档案 + 发放流水 + 学费缴纳）。
     */
    fun fetchFullSnapshot(fallbackUserId: String = ""): FinanceSnapshot = runCampusCall {
        if (fallbackUserId.isNotBlank() && activeUserId.isBlank()) {
            activeUserId = fallbackUserId.trim()
        }
        ensureTokenReady(fallbackUserId)

        val profile: FinanceProfile = runCatching {
            val infoJson = executeApiPost("/getStudentInfo", buildUserIdBody())
            FinanceParser.parseStudentProfile(infoJson)
        }.getOrDefault(FinanceProfile())

        if (profile.studentId.isNotBlank() && activeUserId.isBlank()) {
            activeUserId = profile.studentId
        }

        val allPayouts = ArrayList<FinancePayoutRecord>()
        var payoutTotal = 0
        var payoutTruncated = false
        for (page in 1..MAX_PAYOUT_PAGES) {
            val body = buildUserIdBody()
                .put("currentPage", page)
                .put("limit", PAGE_LIMIT)
            val raw = executeApiPost("/getStudentSRCX", body)
            val parsed = FinanceParser.parsePayoutPage(raw)
            if (page == 1) {
                payoutTotal = parsed.total
            } else if (parsed.total > payoutTotal) {
                payoutTotal = parsed.total
            }
            if (parsed.items.isEmpty()) break
            allPayouts.addAll(parsed.items)
            if (allPayouts.size >= payoutTotal || parsed.items.size < PAGE_LIMIT) break
            if (page == MAX_PAYOUT_PAGES && allPayouts.size < payoutTotal) {
                payoutTruncated = true
            }
        }
        // 非阻断拉取劳务发放信息（getStudentLWFFXX），有记录时一并归入发放流水
        runCatching {
            val lwBody = buildUserIdBody()
                .put("currentPage", 1)
                .put("limit", PAGE_LIMIT)
            val lwRaw = executeApiPost("/getStudentLWFFXX", lwBody)
            val lwParsed = FinanceParser.parsePayoutPage(lwRaw)
            if (lwParsed.items.isNotEmpty()) {
                allPayouts.addAll(lwParsed.items)
                payoutTotal += lwParsed.total
            }
        }
        val sortedPayouts = FinanceParser.sortAndDedupePayouts(allPayouts)

        val allFees = ArrayList<FinanceFeeRecord>()
        var feeTotal = 0
        var feeTruncated = false
        runCatching {
            for (page in 1..MAX_FEE_PAGES) {
                val body = buildUserIdBody()
                    .put("currentPage", page)
                    .put("limit", PAGE_LIMIT)
                val raw = executeApiPost("/getStudentCost", body)
                val parsed = FinanceParser.parseFeePage(raw)
                if (page == 1) {
                    feeTotal = parsed.total
                } else if (parsed.total > feeTotal) {
                    feeTotal = parsed.total
                }
                if (parsed.items.isEmpty()) break
                allFees.addAll(parsed.items)
                if (allFees.size >= feeTotal || parsed.items.size < PAGE_LIMIT) break
                if (page == MAX_FEE_PAGES && allFees.size < feeTotal) {
                    feeTruncated = true
                }
            }
        }

        val sortedFees = FinanceParser.sortFees(allFees)

        FinanceSnapshot(
            profile = profile,
            payouts = sortedPayouts,
            fees = sortedFees,
            payoutTotalCount = maxOf(payoutTotal, sortedPayouts.size),
            feeTotalCount = maxOf(feeTotal, sortedFees.size),
            payoutTruncated = payoutTruncated,
            feeTruncated = feeTruncated
        )
    }

    private fun establishFromCasUrl(startUrl: HttpUrl, fallbackUserId: String): Boolean {
        synchronized(sessionLock) {
            cwmhCookies.clear()
            cwcxCookies.clear()
            jwtToken = ""
            tokenExpiresAtMs = 0L
        }

        val cwmhCallbackUrl = followSidToCwmhCallback(startUrl) ?: return false
        BuctWebVpn.updateSidCookies(exportSidPortalCookieHeader())

        if (!completeCwmhCasLogin(cwmhCallbackUrl)) {
            return false
        }

        val launchParams = fetchCwcxLaunchParams() ?: return false
        val effectiveUserId = launchParams.userId.ifBlank { fallbackUserId.trim() }
        if (effectiveUserId.isNotBlank()) {
            activeUserId = effectiveUserId
        }
        return exchangeCwcxJwt(launchParams.copy(userId = effectiveUserId))
    }

    /**
     * 在 sidportal 域内跟随 302 直至拿到带 ticket 的 cwmh 回调 URL。
     */
    private fun followSidToCwmhCallback(startUrl: HttpUrl): HttpUrl? {
        var current = startUrl
        if (isCwmhCallbackWithTicket(current)) return current

        var hops = 0
        while (hops < 8) {
            hops++
            val req = Request.Builder()
                .url(current)
                .header("User-Agent", BuctWebVpn.userAgentFor(current, UA))
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get()
                .build()
            val nextUrl = httpClient.newCall(req).execute().use { resp ->
                if (resp.code in 300..399) {
                    resolveLocation(resp)
                } else {
                    null
                }
            } ?: return null

            if (isCwmhCallbackWithTicket(nextUrl)) return nextUrl
            val host = nextUrl.host.lowercase(Locale.ROOT)
            if (host == CWMH_HOST) {
                return nextUrl
            }
            if (host != "sidportal.buct.edu.cn" && host != "portal.buct.edu.cn") {
                return null
            }
            current = nextUrl
        }
        return null
    }

    private fun isCwmhCallbackWithTicket(url: HttpUrl): Boolean =
        url.host.equals(CWMH_HOST, ignoreCase = true) && !url.queryParameter("ticket").isNullOrBlank()

    /**
     * 访问 cwmh 回调地址并跟随门户内跳转，捕获 ASP.NET_SessionId / yhbh 会话 Cookie。
     */
    private fun completeCwmhCasLogin(callbackUrl: HttpUrl): Boolean {
        var current = callbackUrl
        var hops = 0
        var reachedCwmh = false
        while (hops < 5) {
            hops++
            val reqBuilder = Request.Builder()
                .url(current)
                .header("User-Agent", UA)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .get()
            val cookieHeader = buildDomainCookieHeader(cwmhCookies)
            if (cookieHeader.isNotBlank()) {
                reqBuilder.header("Cookie", cookieHeader)
            }
            val next = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                captureSetCookies(resp.headers("Set-Cookie"), cwmhCookies)
                reachedCwmh = true
                if (resp.code in 300..399) {
                    resolveLocation(resp)
                } else {
                    null
                }
            } ?: break

            val nextHost = next.host.lowercase(Locale.ROOT)
            if (nextHost == "sidportal.buct.edu.cn") {
                return false
            }
            if (nextHost != CWMH_HOST) {
                break
            }
            current = next
        }
        return reachedCwmh
    }

    /**
     * 依次探测财务门户 jump.aspx 的 sysid，提取跳转到 cwcx 的一次性动态凭据。
     */
    private fun fetchCwcxLaunchParams(): FinanceParser.CwcxLaunchParams? {
        for (sysId in JUMP_SYS_IDS) {
            var current: HttpUrl = "$CWMH_BASE/dlpt/jump.aspx?sysid=$sysId".toHttpUrl()
            var hops = 0
            while (hops < 5) {
                hops++
                val isCwmh = current.host.equals(CWMH_HOST, ignoreCase = true)
                val reqBuilder = Request.Builder()
                    .url(current)
                    .header("User-Agent", UA)
                    .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    .header("Referer", CWMH_INDEX_URL)
                    .get()
                if (isCwmh) {
                    val cookieHeader = buildDomainCookieHeader(cwmhCookies)
                    if (cookieHeader.isNotBlank()) {
                        reqBuilder.header("Cookie", cookieHeader)
                    }
                }
                val nextUrl = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (isCwmh) {
                        captureSetCookies(resp.headers("Set-Cookie"), cwmhCookies)
                    } else if (current.host.equals(CWCX_HOST, ignoreCase = true)) {
                        captureSetCookies(resp.headers("Set-Cookie"), cwcxCookies)
                    }
                    when {
                        resp.code in 300..399 -> resolveLocation(resp)
                        resp.isSuccessful -> {
                            val html = resp.body?.string().orEmpty()
                            val jumpRaw = FinanceParser.extractJumpUrlFromHtml(html)
                            if (jumpRaw.isNotBlank()) {
                                unwrapPossibleVpnUrl(current.resolve(jumpRaw))
                            } else {
                                null
                            }
                        }
                        else -> null
                    }
                } ?: break

                FinanceParser.parseCwcxLaunchParams(nextUrl)?.let { return it }

                val nextHost = nextUrl.host.lowercase(Locale.ROOT)
                if (nextHost == "sidportal.buct.edu.cn") {
                    return null
                }
                if (nextHost != CWMH_HOST && nextHost != CWCX_HOST) {
                    break
                }
                current = nextUrl
            }
        }
        return null
    }

    /**
     * 调用 cwcx.buct.edu.cn/api-zhcx/login 换取 JWT 与 JSESSIONID。
     */
    private fun exchangeCwcxJwt(params: FinanceParser.CwcxLaunchParams): Boolean {
        val form = FormBody.Builder()
            .add("username", params.userId)
            .add("password", params.iCypt)
            .add("stamp", params.iStamp)
            .add("yzm", params.yzm.ifBlank { "yzm" })
            .build()

        val reqBuilder = Request.Builder()
            .url("$CWCX_API_BASE/login")
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Origin", CWCX_BASE)
            .header("Referer", CWCX_LOGIN_REFERER)
            .post(form)
        val existingCookie = buildDomainCookieHeader(cwcxCookies)
        if (existingCookie.isNotBlank()) {
            reqBuilder.header("Cookie", existingCookie)
        }

        val token = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            captureSetCookies(resp.headers("Set-Cookie"), cwcxCookies)
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) ""
            else FinanceParser.parseLoginToken(body)
        }
        if (token.isBlank()) return false

        synchronized(sessionLock) {
            jwtToken = token
            tokenExpiresAtMs = SystemClock.elapsedRealtime() + TOKEN_SOFT_TTL_MS
        }
        return true
    }

    private class FinanceTokenExpiredException(msg: String) : IOException(msg)

    private fun ensureTokenReady(fallbackUserId: String = "") {
        if (!hasActiveToken() && !authenticateWithSso(fallbackUserId)) {
            throw IOException("财务系统会话已过期，请重新登录统一身份认证")
        }
    }

    private fun executeApiPost(path: String, jsonBody: JSONObject): String {
        ensureTokenReady()
        return try {
            doApiPost(path, jsonBody)
        } catch (_: FinanceTokenExpiredException) {
            invalidateSession()
            if (!authenticateWithSso(activeUserId)) {
                throw IOException("财务系统会话已过期，请重新登录统一身份认证")
            }
            doApiPost(path, jsonBody)
        }
    }

    private fun doApiPost(path: String, jsonBody: JSONObject): String {
        val body = jsonBody.toString().toRequestBody(JSON_MEDIA_TYPE)
        val reqBuilder = Request.Builder()
            .url("$CWCX_API_BASE$path")
            .header("User-Agent", UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Content-Type", "application/json; charset=utf-8")
            .header("Authorization", "Bearer $jwtToken")
            .header("Origin", CWCX_BASE)
            .header("Referer", CWCX_REFERER)
            .post(body)
        val cookieHeader = buildDomainCookieHeader(cwcxCookies)
        if (cookieHeader.isNotBlank()) {
            reqBuilder.header("Cookie", cookieHeader)
        }

        return httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            captureSetCookies(resp.headers("Set-Cookie"), cwcxCookies)
            val respBody = resp.body?.string().orEmpty()
            if (resp.code == 401 || resp.code == 403) {
                throw FinanceTokenExpiredException("HTTP ${resp.code}")
            }
            if (!resp.isSuccessful) {
                throw IOException("财务查询接口响应异常（HTTP ${resp.code}）")
            }
            val status = FinanceParser.inspectApiStatus(respBody)
            if (status.unauthorized) {
                throw FinanceTokenExpiredException(status.message)
            }
            if (!status.ok) {
                throw IOException(status.message.ifBlank { "财务查询接口返回错误" })
            }
            respBody
        }
    }

    private fun buildUserIdBody(): JSONObject = JSONObject().apply {
        val uid = activeUserId.trim()
        if (uid.isNotBlank()) {
            put("userId", uid)
        }
    }

    private fun resolveLocation(resp: Response): HttpUrl? {
        val rawLoc = resp.header("Location")?.trim().orEmpty()
        if (rawLoc.isEmpty()) return null
        val resolved = resp.request.url.resolve(rawLoc) ?: rawLoc.toHttpUrlOrNull() ?: return null
        return unwrapPossibleVpnUrl(resolved)
    }

    private fun unwrapPossibleVpnUrl(url: HttpUrl?): HttpUrl? {
        if (url == null) return null
        return if (url.host.equals(BuctWebVpn.VPN_HOST, ignoreCase = true)) {
            BuctWebVpn.fromVpnUrl(url) ?: url
        } else {
            url
        }
    }

    private fun captureSetCookies(headers: List<String>, target: LinkedHashMap<String, String>) {
        if (headers.isEmpty()) return
        synchronized(sessionLock) {
            for (header in headers) {
                val pair = header.substringBefore(';').trim()
                val eq = pair.indexOf('=')
                if (eq <= 0) continue
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (name.isEmpty()) continue
                if (name.equals(BuctWebVpn.VPN_COOKIE_NAME, ignoreCase = true)) continue
                if (value.isEmpty() || value.equals("deleteMe", ignoreCase = true)) {
                    target.remove(name)
                } else {
                    target[name] = value
                }
            }
        }
    }

    private fun buildDomainCookieHeader(source: LinkedHashMap<String, String>): String =
        synchronized(sessionLock) {
            source.entries.joinToString("; ") { "${it.key}=${it.value}" }
        }

    private fun mapCampusError(e: Exception): Exception = when (e) {
        is BuctWebVpnAuthRequiredException -> e
        is SocketTimeoutException, is ConnectException, is UnknownHostException,
        is NoRouteToHostException, is SocketException ->
            IOException("无法连接财务系统（cwmh.buct.edu.cn），直连及 WebVPN 均不可达，请检查网络或先登录统一身份认证后重试", e)
        else -> e
    }

    private inline fun <T> runCampusCall(block: () -> T): T {
        return try {
            block()
        } catch (e: Exception) {
            throw mapCampusError(e)
        }
    }
}
