package com.buct.one.data.source.finance

import com.buct.one.data.model.FinanceFeeRecord
import com.buct.one.data.model.FinancePayoutRecord
import com.buct.one.data.model.FinanceProfile
import com.buct.one.data.model.cleanFinanceFeeItemName
import com.buct.one.data.model.maskBankAccount
import okhttp3.HttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale

/**
 * 北化财务查询系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）纯函数响应解析器。
 *
 * 安全与真实性约束：
 * - 显式忽略学生档案及发放流水中返回的 `sfzh`（身份证号）字段，绝不读取、存储或透传；
 * - 所有银行卡号（`yhzh` / `yhzh_`）在解析入口即脱敏为 `****XXXX`；
 * - 严格按财务系统真实 `ffxmmc` / `sfxmmc` 展示，过滤 `iszj` 总计行，不做任何主观分类猜测；
 * - 金额统一采用 [BigDecimal] 精确转换为分（Long）。
 */
internal object FinanceParser {
    const val PARSER_VERSION = 3

    data class SidPortalPageParams(
        val execution: String,
        val croypto: String,
        val errorCode: String,
        val second: String
    )

    data class CwcxLaunchParams(
        val userId: String,
        val iCypt: String,
        val iStamp: String,
        val yzm: String
    )

    data class PagedResult<T>(
        val items: List<T>,
        val total: Int
    )

    data class ApiStatus(
        val ok: Boolean,
        val unauthorized: Boolean,
        val message: String
    )

    fun parseSidPortalPage(html: String): SidPortalPageParams {
        val doc = Jsoup.parse(html)
        val execution = doc.selectFirst("#login-page-flowkey")?.text()?.trim().orEmpty()
        val croypto = doc.selectFirst("#login-croypto")?.text()?.trim().orEmpty()
        val errorCode = doc.selectFirst("#login-error-msg")?.text()?.trim().orEmpty()
            .ifEmpty { doc.selectFirst("#login-error-code")?.text()?.trim().orEmpty() }
        val second = doc.selectFirst("#sso-second")?.text()?.trim().orEmpty()
        return SidPortalPageParams(execution, croypto, errorCode, second)
    }

    /**
     * 从财务门户跳转目标 URL 提取查询系统一次性登录凭据（Userid / iCypt / iStamp / yzm）。
     * 兼容标准查询串以及前端哈希路由（如 `/#/gxzhcxzhb/login?Userid=...`）。
     */
    fun parseCwcxLaunchParams(url: HttpUrl): CwcxLaunchParams? {
        if (!url.host.equals("cwcx.buct.edu.cn", ignoreCase = true)) return null
        val params = LinkedHashMap<String, String>()
        for (i in 0 until url.querySize) {
            val name = url.queryParameterName(i).trim().lowercase(Locale.ROOT)
            val value = url.queryParameterValue(i)?.trim().orEmpty()
            if (name.isNotEmpty() && value.isNotEmpty()) {
                params[name] = value
            }
        }
        val fragment = url.fragment.orEmpty()
        val fragQueryIdx = fragment.indexOf('?')
        if (fragQueryIdx >= 0 && fragQueryIdx + 1 < fragment.length) {
            val fragQuery = fragment.substring(fragQueryIdx + 1)
            for (part in fragQuery.split('&')) {
                val eq = part.indexOf('=')
                if (eq <= 0) continue
                val name = part.substring(0, eq).trim().lowercase(Locale.ROOT)
                val rawVal = part.substring(eq + 1).trim()
                val value = runCatching { java.net.URLDecoder.decode(rawVal, "UTF-8") }.getOrDefault(rawVal)
                if (name.isNotEmpty() && value.isNotEmpty() && !params.containsKey(name)) {
                    params[name] = value
                }
            }
        }
        val userId = params["userid"] ?: params["username"] ?: params["xh"] ?: ""
        val iCypt = params["icypt"] ?: params["password"] ?: ""
        val iStamp = params["istamp"] ?: params["stamp"] ?: ""
        val yzm = params["yzm"]?.ifBlank { "yzm" } ?: "yzm"
        if (iCypt.isBlank() || iStamp.isBlank()) return null
        return CwcxLaunchParams(
            userId = userId,
            iCypt = iCypt,
            iStamp = iStamp,
            yzm = yzm
        )
    }

    /**
     * 兜底从 jump.aspx 返回的 HTML 中提取 JS/Meta 跳转地址。
     */
    fun extractJumpUrlFromHtml(html: String): String {
        if (html.isBlank()) return ""
        val patterns = listOf(
            Regex("""(?:window\.)?location(?:\.href)?\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE),
            Regex("""location\.replace\(\s*['"]([^'"]+)['"]\s*\)""", RegexOption.IGNORE_CASE),
            Regex("""content\s*=\s*['"][^'"]*url\s*=\s*([^'";\s]+)['"]""", RegexOption.IGNORE_CASE)
        )
        for (pattern in patterns) {
            val match = pattern.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            if (match.isNotBlank()) return match
        }
        return ""
    }

    fun inspectApiStatus(rawJson: String): ApiStatus {
        val obj = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return ApiStatus(ok = false, unauthorized = false, message = "财务接口返回非 JSON 数据")
        val hasCode = obj.has("code") && !obj.isNull("code")
        val codeInt = if (hasCode) obj.optInt("code", Int.MIN_VALUE) else Int.MIN_VALUE
        val codeStr = if (hasCode) obj.optString("code", "").trim() else ""
        val successFlag = if (obj.has("success")) obj.optBoolean("success", false) else null
        val message = obj.optString("msg", "").trim()
            .ifEmpty { obj.optString("message", "").trim() }

        val unauthorized = isUnauthorized(codeInt, codeStr, message)
        if (unauthorized) {
            return ApiStatus(ok = false, unauthorized = true, message = message.ifBlank { "财务查询会话已过期" })
        }
        val ok = when {
            successFlag == true -> true
            codeInt in setOf(0, 200, 1) -> true
            codeStr.equals("200", ignoreCase = true) || codeStr.equals("0", ignoreCase = true) -> true
            !hasCode && successFlag == null && obj.has("data") -> true
            else -> false
        }
        return ApiStatus(ok = ok, unauthorized = false, message = message)
    }

    fun isUnauthorized(codeInt: Int, codeStr: String, message: String): Boolean {
        if (codeInt in setOf(401, 403, 4010, 4011)) return true
        if (codeStr in setOf("401", "403")) return true
        val lower = message.lowercase(Locale.ROOT)
        return lower.contains("token") ||
            lower.contains("未登录") ||
            lower.contains("登录失效") ||
            lower.contains("登录过期") ||
            lower.contains("会话过期") ||
            lower.contains("身份失效") ||
            lower.contains("认证失败") ||
            lower.contains("unauthorized")
    }

    fun parseLoginToken(rawJson: String): String {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return ""
        val dataObj = root.optJSONObject("data")
        if (dataObj != null) {
            val nested = dataObj.optString("token", "").trim()
                .ifEmpty { dataObj.optString("accessToken", "").trim() }
                .ifEmpty { dataObj.optString("access_token", "").trim() }
            if (nested.isNotBlank()) return nested
        }
        val dataStr = root.optString("data", "").trim()
        if (dataStr.isNotBlank() && !dataStr.startsWith("{") && !dataStr.startsWith("[")) {
            return dataStr
        }
        return root.optString("token", "").trim()
    }

    fun parseStudentProfile(rawJson: String): FinanceProfile {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return FinanceProfile()
        val dataObj = extractSingleObject(root) ?: return FinanceProfile()
        // 严格禁止读取 sfzh（身份证号），仅提取脱敏后的学习与收款卡信息
        return FinanceProfile(
            name = cleanField(dataObj.optString("xm", "")),
            studentId = cleanField(dataObj.optString("xh", "")),
            gender = cleanField(dataObj.optString("xb", "")),
            department = cleanField(dataObj.optString("bmmc", "")),
            major = cleanField(dataObj.optString("zymc", "")),
            className = cleanField(dataObj.optString("bjmc", "")),
            studentStatus = cleanField(dataObj.optString("xsztmc", "")),
            maskedBankAccount = maskBankAccount(cleanField(dataObj.optString("yhzh", "")))
        )
    }

    /**
     * 解析 `getStudentSRCX`（学生收入查询）与 `getStudentLWFFXX`（劳务发放信息）分页响应。
     */
    fun parsePayoutPage(rawJson: String): PagedResult<FinancePayoutRecord> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return PagedResult(emptyList(), 0)
        val (arr, total) = extractArrayAndTotal(root)
        val result = ArrayList<FinancePayoutRecord>(arr.length())
        val baseIdCounts = HashMap<String, Int>()
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (isTotalSummaryRow(item)) continue

            val projectName = cleanField(item.optString("xmmc", ""))
            val itemName = cleanField(item.optString("ffxmmc", ""))
                .ifEmpty { cleanField(item.optString("ffxm", "")) }
                .ifEmpty { projectName }
            val serialNo = cleanField(item.optString("lsh", ""))
            val recordDate = cleanDateField(
                cleanField(item.optString("lrrq", ""))
                    .ifEmpty { cleanField(item.optString("ffrq", "")) }
            )
            val voucherDate = cleanDateField(cleanField(item.optString("pzrq", "")))
            val summaryText = cleanField(item.optString("zy", ""))
            val departmentName = cleanField(item.optString("bmmc", ""))
            val remark = cleanField(item.optString("bz", ""))

            val parsedYear = parseIntFlexible(item.opt("nian"))
                .takeIf { it > 1900 }
                ?: extractYearFromDate(recordDate).takeIf { it > 1900 }
                ?: extractYearFromDate(voucherDate)
            val parsedMonth = parseIntFlexible(item.opt("yue"))
                .takeIf { it in 1..12 }
                ?: extractMonthFromDate(recordDate).takeIf { it in 1..12 }
                ?: extractMonthFromDate(voucherDate)

            val grossFen = parseYuanToFen(item.opt("je"))
            val taxFen = parseYuanToFen(item.opt("se"))
            val rawNet = item.opt("sfje")
            val netFen = if (rawNet != null && rawNet != JSONObject.NULL && rawNet.toString().isNotBlank()) {
                parseYuanToFen(rawNet)
            } else {
                grossFen - taxFen
            }
            // 严禁读取 sfzh；卡号优先取能解析出真实末 4 位数字的 yhzh / yhzh_，并脱敏为 ****XXXX
            val rawCardPrimary = cleanField(item.optString("yhzh", ""))
            val rawCardSecondary = cleanField(item.optString("yhzh_", ""))
            val maskedPrimary = maskBankAccount(rawCardPrimary)
            val maskedSecondary = maskBankAccount(rawCardSecondary)
            val maskedCard = maskedPrimary.takeIf { it.length >= 4 && it.takeLast(4).all { ch -> ch.isDigit() } }
                ?: maskedSecondary.takeIf { it.length >= 4 && it.takeLast(4).all { ch -> ch.isDigit() } }
                ?: maskedPrimary.ifBlank { maskedSecondary }
            if (itemName.isBlank() && grossFen == 0L && netFen == 0L && serialNo.isBlank()) {
                continue
            }
            val displayName = itemName.ifBlank { "财务发放" }
            val baseId = buildString {
                append(parsedYear).append('-')
                append(parsedMonth).append('-')
                append(serialNo.ifBlank { "idx$i" }).append('-')
                append(displayName).append('-')
                append(netFen)
            }
            val occ = (baseIdCounts[baseId] ?: 0) + 1
            baseIdCounts[baseId] = occ
            val stableId = if (occ == 1) baseId else "$baseId#$occ"
            result.add(
                FinancePayoutRecord(
                    id = stableId,
                    year = parsedYear,
                    month = parsedMonth,
                    serialNo = serialNo,
                    itemName = displayName,
                    grossAmountFen = grossFen,
                    taxFen = taxFen,
                    netAmountFen = netFen,
                    recordDate = recordDate,
                    maskedBankAccount = maskedCard,
                    summaryText = summaryText,
                    departmentName = departmentName,
                    projectName = if (projectName == displayName) "" else projectName,
                    voucherDate = voucherDate,
                    remark = remark
                )
            )
        }
        return PagedResult(result, maxOf(total, result.size))
    }

    fun parseFeePage(rawJson: String): PagedResult<FinanceFeeRecord> {
        val root = runCatching { JSONObject(rawJson) }.getOrNull()
            ?: return PagedResult(emptyList(), 0)
        val (arr, total) = extractArrayAndTotal(root)
        val result = ArrayList<FinanceFeeRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.optJSONObject(i) ?: continue
            if (isTotalSummaryRow(item)) continue

            val periodName = cleanField(item.optString("sfqjmc", ""))
                .ifEmpty { cleanField(item.optString("xn", "")) }
            val rawItemName = cleanField(item.optString("sfxmmc", ""))
                .ifEmpty { cleanField(item.optString("xmmc", "")) }
            val itemName = cleanFinanceFeeItemName(rawItemName)
            val shouldPayFen = parseYuanToFen(item.opt("yjje"))
            val paidFen = parseYuanToFen(item.opt("sjje"))
            val refundFen = parseYuanToFen(item.opt("tfje"))
            val waivedFen = parseYuanToFen(item.opt("jmje"))
            val rawUnpaid = item.opt("qfje")
            val unpaidFen = if (rawUnpaid != null && rawUnpaid != JSONObject.NULL && rawUnpaid.toString().isNotBlank()) {
                parseYuanToFen(rawUnpaid)
            } else {
                (shouldPayFen - paidFen - waivedFen + refundFen).coerceAtLeast(0L)
            }
            if (periodName.isBlank() && itemName.isBlank() && shouldPayFen == 0L && paidFen == 0L) {
                continue
            }
            result.add(
                FinanceFeeRecord(
                    periodName = periodName.ifBlank { "未知学年" },
                    itemName = itemName.ifBlank { "收费项目" },
                    shouldPayFen = shouldPayFen,
                    paidFen = paidFen,
                    waivedFen = waivedFen,
                    unpaidFen = unpaidFen,
                    refundFen = refundFen
                )
            )
        }
        return PagedResult(result, maxOf(total, result.size))
    }

    fun sortAndDedupePayouts(items: List<FinancePayoutRecord>): List<FinancePayoutRecord> {
        val seen = LinkedHashSet<String>()
        val deduped = ArrayList<FinancePayoutRecord>(items.size)
        for (item in items) {
            if (seen.add(item.id)) {
                deduped.add(item)
            }
        }
        return deduped.sortedWith(
            compareByDescending<FinancePayoutRecord> { it.year }
                .thenByDescending { it.month }
                .thenByDescending { it.recordDate }
                .thenByDescending { it.serialNo }
        )
    }

    fun sortFees(items: List<FinanceFeeRecord>): List<FinanceFeeRecord> {
        return items.sortedWith(
            compareByDescending<FinanceFeeRecord> { extractYearFromDate(it.periodName) }
                .thenByDescending { it.periodName }
                .thenByDescending { it.unpaidFen > 0L }
                .thenBy { it.itemName }
        )
    }

    fun parseYuanToFen(raw: Any?): Long {
        if (raw == null || raw == JSONObject.NULL) return 0L
        val cleaned = raw.toString()
            .trim()
            .replace(",", "")
            .replace("¥", "")
            .replace("￥", "")
            .replace("元", "")
        if (cleaned.isEmpty() || cleaned.equals("null", ignoreCase = true) || cleaned == "--") {
            return 0L
        }
        return runCatching {
            BigDecimal(cleaned)
                .multiply(BigDecimal(100))
                .setScale(0, RoundingMode.HALF_UP)
                .longValueExact()
        }.getOrDefault(0L)
    }

    /**
     * 过滤财务查询接口可能夹带的合计行（`iszj == 1` 或项目名为「合计/总计」），避免金额重复统计。
     */
    private fun isTotalSummaryRow(item: JSONObject): Boolean {
        if (item.has("iszj") && !item.isNull("iszj")) {
            val raw = item.opt("iszj")
            when (raw) {
                is Boolean -> if (raw) return true
                is Number -> if (raw.toInt() != 0) return true
                else -> {
                    val text = raw?.toString()?.trim().orEmpty()
                    if (text == "1" || text.equals("true", ignoreCase = true)) return true
                }
            }
        }
        val label = cleanField(item.optString("ffxmmc", ""))
            .ifEmpty { cleanField(item.optString("sfxmmc", "")) }
            .ifEmpty { cleanField(item.optString("sfqjmc", "")) }
        return label == "合计" || label == "总计"
    }

    private fun extractSingleObject(root: JSONObject): JSONObject? {
        val dataObj = root.optJSONObject("data")
        if (dataObj != null) {
            for (listKey in listOf("records", "list", "rows")) {
                val arr = dataObj.optJSONArray(listKey)
                if (arr != null && arr.length() > 0) {
                    return arr.optJSONObject(0)
                }
            }
            return dataObj
        }
        val dataArr = root.optJSONArray("data")
        if (dataArr != null && dataArr.length() > 0) {
            return dataArr.optJSONObject(0)
        }
        return null
    }

    private fun extractArrayAndTotal(root: JSONObject): Pair<JSONArray, Int> {
        val dataArr = root.optJSONArray("data")
        if (dataArr != null) {
            val total = root.optInt("total", dataArr.length())
            return dataArr to total
        }
        val dataObj = root.optJSONObject("data")
        if (dataObj != null) {
            val total = listOf("total", "totalCount", "count")
                .firstNotNullOfOrNull { key ->
                    if (dataObj.has(key) && !dataObj.isNull(key)) dataObj.optInt(key, -1).takeIf { it >= 0 } else null
                } ?: 0
            for (listKey in listOf("records", "list", "rows", "data")) {
                val arr = dataObj.optJSONArray(listKey)
                if (arr != null) {
                    return arr to maxOf(total, arr.length())
                }
            }
        }
        for (listKey in listOf("records", "list", "rows")) {
            val arr = root.optJSONArray(listKey)
            if (arr != null) {
                return arr to maxOf(root.optInt("total", arr.length()), arr.length())
            }
        }
        return JSONArray() to 0
    }

    private fun parseIntFlexible(raw: Any?): Int {
        if (raw == null || raw == JSONObject.NULL) return 0
        val text = raw.toString().trim()
        if (text.isEmpty() || text.equals("null", ignoreCase = true)) return 0
        return text.toIntOrNull()
            ?: text.toDoubleOrNull()?.toInt()
            ?: Regex("""\d+""").find(text)?.value?.toIntOrNull()
            ?: 0
    }

    private fun extractYearFromDate(dateText: String): Int {
        val match = Regex("""(20\d{2}|19\d{2})""").find(dateText) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    private fun extractMonthFromDate(dateText: String): Int {
        val match = Regex("""(?:20\d{2}|19\d{2})[-/.年](\d{1,2})""").find(dateText) ?: return 0
        return match.groupValues[1].toIntOrNull()?.takeIf { it in 1..12 } ?: 0
    }

    private fun cleanField(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.equals("null", ignoreCase = true)) "" else trimmed
    }

    private fun cleanDateField(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace(Regex("""[T\s]00:00:00(?:\.0+)?$"""), "").trim()
    }
}
