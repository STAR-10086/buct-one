package com.buct.one.data.model

/**
 * 北化财务系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）领域数据模型。
 *
 * 严格遵循包依赖规范：model/ 零 import，绝不包含身份证号（sfzh）等高敏原始字段；
 * 所有金额统一以「分」（Long）表示，避免浮点精度误差；银行卡号仅保留末 4 位脱敏展示；
 * 所有发放项目均按财务系统原始 `ffxmmc` 名称真实聚合展示，不做主观关键词猜测分类。
 */
data class FinanceProfile(
    val name: String = "",
    val studentId: String = "",
    val gender: String = "",
    val department: String = "",
    val major: String = "",
    val className: String = "",
    val studentStatus: String = "",
    val maskedBankAccount: String = ""
)

data class FinancePayoutRecord(
    val id: String,
    val year: Int,
    val month: Int,
    val serialNo: String,
    val itemName: String,
    val grossAmountFen: Long,
    val taxFen: Long,
    val netAmountFen: Long,
    val recordDate: String,
    val maskedBankAccount: String = "",
    val summaryText: String = "",
    val departmentName: String = "",
    val projectName: String = "",
    val voucherDate: String = "",
    val remark: String = ""
)

data class FinanceFeeRecord(
    val periodName: String,
    val itemName: String,
    val shouldPayFen: Long,
    val paidFen: Long,
    val waivedFen: Long,
    val unpaidFen: Long,
    val refundFen: Long = 0L
)

data class FinanceSnapshot(
    val profile: FinanceProfile = FinanceProfile(),
    val payouts: List<FinancePayoutRecord> = emptyList(),
    val fees: List<FinanceFeeRecord> = emptyList(),
    val payoutTotalCount: Int = payouts.size,
    val feeTotalCount: Int = fees.size,
    val payoutTruncated: Boolean = false,
    val feeTruncated: Boolean = false
) {
    val isEmpty: Boolean
        get() = payouts.isEmpty() && fees.isEmpty() &&
            profile.studentId.isBlank() && profile.name.isBlank()
}

data class FinanceItemGroupStat(
    val itemName: String,
    val count: Int,
    val totalNetFen: Long
)

data class FinanceSummaryStats(
    val totalNetFen: Long,
    val totalCount: Int,
    val itemGroups: List<FinanceItemGroupStat>,
    val unpaidFeeFen: Long,
    val unpaidFeeCount: Int,
    val totalPaidFeeFen: Long,
    val totalRefundFeeFen: Long
)

fun cleanFinanceFeeItemName(raw: String): String {
    val trimmed = raw.trim()
    val slashIdx = trimmed.indexOf('/')
    if (slashIdx in 1..6) {
        val prefix = trimmed.substring(0, slashIdx)
        val rest = trimmed.substring(slashIdx + 1).trim()
        if (prefix.all { it.isDigit() } && rest.isNotEmpty()) {
            return rest
        }
    }
    return trimmed
}

fun maskBankAccount(raw: String): String {
    val trimmed = raw.trim().replace(" ", "")
    if (trimmed.isEmpty()) return ""
    // 兼容完整卡号、服务端前置打码（如 ************5678 / ****5678）及前四中星后四（6222****5678）
    if (trimmed.length > 4) {
        val trailingDigits = trimmed.takeLastWhile { it.isDigit() }
        if (trailingDigits.length >= 4) {
            return "****${trailingDigits.takeLast(4)}"
        }
    }
    // 服务端已打码但末尾为星号（如 622202**********）：保留已有脱敏形态，全星号则隐藏
    if (trimmed.contains('*')) {
        return if (trimmed.any { it.isDigit() }) trimmed else ""
    }
    val digits = trimmed.filter { it.isDigit() }
    if (digits.isEmpty()) return ""
    return if (digits.length > 4) "****${digits.takeLast(4)}" else "****"
}

fun formatFinanceFen(fen: Long): String {
    val negative = fen < 0L
    val absVal = if (fen == Long.MIN_VALUE) Long.MAX_VALUE else if (negative) -fen else fen
    val yuan = absVal / 100L
    val cents = absVal % 100L
    val centsText = if (cents < 10L) "0$cents" else cents.toString()
    return if (negative) "-$yuan.$centsText" else "$yuan.$centsText"
}

fun formatFinanceRecordTime(year: Int, month: Int, recordDate: String): String {
    val cleanDate = recordDate.trim()
        .replace(Regex("""[T\s]00:00:00(?:\.0+)?$"""), "")
    val ymText = when {
        year > 0 && month > 0 -> "${year}年${month}月"
        year > 0 -> "${year}年"
        else -> ""
    }
    if (cleanDate.isBlank()) return ymText.ifBlank { "发放记录" }
    if (ymText.isBlank()) return cleanDate

    val dateMatch = Regex("""(20\d{2}|19\d{2})[-/.年](\d{1,2})""").find(cleanDate)
    val dateYear = dateMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
    val dateMonth = dateMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
    return if (dateYear == year && (month <= 0 || dateMonth == month)) {
        cleanDate
    } else {
        "$ymText · 入账 $cleanDate"
    }
}

fun computeFinanceSummary(
    snapshot: FinanceSnapshot,
    yearFilter: Int? = null
): FinanceSummaryStats {
    val filteredPayouts = if (yearFilter == null) {
        snapshot.payouts
    } else {
        snapshot.payouts.filter { it.year == yearFilter }
    }

    var totalNet = 0L
    val groupCounts = LinkedHashMap<String, Int>()
    val groupAmounts = LinkedHashMap<String, Long>()

    for (rec in filteredPayouts) {
        val amount = rec.netAmountFen
        totalNet += amount
        val key = rec.itemName.ifBlank { "财务发放" }
        groupCounts[key] = (groupCounts[key] ?: 0) + 1
        groupAmounts[key] = (groupAmounts[key] ?: 0L) + amount
    }

    val itemGroups = groupCounts.keys.map { name ->
        FinanceItemGroupStat(
            itemName = name,
            count = groupCounts[name] ?: 0,
            totalNetFen = groupAmounts[name] ?: 0L
        )
    }.sortedWith(
        compareByDescending<FinanceItemGroupStat> { it.totalNetFen }
            .thenByDescending { it.count }
            .thenBy { it.itemName }
    )

    var unpaidFen = 0L
    var unpaidCount = 0
    var paidFeeFen = 0L
    var refundFeeFen = 0L
    for (fee in snapshot.fees) {
        if (fee.unpaidFen > 0L) {
            unpaidFen += fee.unpaidFen
            unpaidCount++
        }
        if (fee.paidFen > 0L) {
            paidFeeFen += fee.paidFen
        }
        if (fee.refundFen > 0L) {
            refundFeeFen += fee.refundFen
        }
    }

    return FinanceSummaryStats(
        totalNetFen = totalNet,
        totalCount = filteredPayouts.size,
        itemGroups = itemGroups,
        unpaidFeeFen = unpaidFen,
        unpaidFeeCount = unpaidCount,
        totalPaidFeeFen = paidFeeFen,
        totalRefundFeeFen = refundFeeFen
    )
}
