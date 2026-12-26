package com.buct.one.data.model

/**
 * 北化财务系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）领域数据模型。
 *
 * 严格遵循包依赖规范：model/ 零 import，绝不包含身份证号等高敏原始字段；
 * 所有金额统一以「分」（Long）表示，避免浮点精度误差；银行卡号仅保留末 4 位脱敏展示。
 */
enum class FinancePayoutCategory(val label: String) {
    MEAL_SUBSIDY("伙食补贴"),
    SCHOLARSHIP("奖学金"),
    GRANT("助学金"),
    WORK_STUDY("勤工助学"),
    OTHER("其他发放")
}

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
    val category: FinancePayoutCategory = classifyFinancePayout(itemName)
)

data class FinanceFeeRecord(
    val periodName: String,
    val itemName: String,
    val shouldPayFen: Long,
    val paidFen: Long,
    val waivedFen: Long,
    val unpaidFen: Long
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

data class FinanceSummaryStats(
    val totalNetFen: Long,
    val totalCount: Int,
    val mealSubsidyFen: Long,
    val mealSubsidyCount: Int,
    val scholarshipAndGrantFen: Long,
    val scholarshipAndGrantCount: Int,
    val workStudyAndOtherFen: Long,
    val workStudyAndOtherCount: Int,
    val unpaidFeeFen: Long,
    val unpaidFeeCount: Int,
    val totalPaidFeeFen: Long
)

fun classifyFinancePayout(itemName: String): FinancePayoutCategory {
    val text = itemName.trim()
    return when {
        text.contains("伙食") || text.contains("餐补") || text.contains("副食") || text.contains("生活补贴") ->
            FinancePayoutCategory.MEAL_SUBSIDY
        text.contains("奖学") || text.contains("奖金") || text.contains("评优") || text.contains("竞赛奖") ->
            FinancePayoutCategory.SCHOLARSHIP
        text.contains("助学") || text.contains("困难") || text.contains("资助") || text.contains("减免") ||
            text.contains("励志") || text.contains("临时补助") || text.contains("路费补助") ->
            FinancePayoutCategory.GRANT
        text.contains("勤工") || text.contains("助管") || text.contains("助研") || text.contains("助教") ||
            text.contains("劳务") || text.contains("津贴") ->
            FinancePayoutCategory.WORK_STUDY
        else -> FinancePayoutCategory.OTHER
    }
}

fun maskBankAccount(raw: String): String {
    val digits = raw.filter { it.isDigit() }
    if (digits.isEmpty()) return ""
    if (digits.length <= 4) return "****"
    return "****${digits.takeLast(4)}"
}

fun formatFinanceFen(fen: Long): String {
    val negative = fen < 0L
    val absVal = if (fen == Long.MIN_VALUE) Long.MAX_VALUE else if (negative) -fen else fen
    val yuan = absVal / 100L
    val cents = absVal % 100L
    val centsText = if (cents < 10L) "0$cents" else cents.toString()
    return if (negative) "-$yuan.$centsText" else "$yuan.$centsText"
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
    var mealFen = 0L
    var mealCount = 0
    var schGrantFen = 0L
    var schGrantCount = 0
    var otherFen = 0L
    var otherCount = 0

    for (rec in filteredPayouts) {
        val amount = rec.netAmountFen
        totalNet += amount
        when (rec.category) {
            FinancePayoutCategory.MEAL_SUBSIDY -> {
                mealFen += amount
                mealCount++
            }
            FinancePayoutCategory.SCHOLARSHIP,
            FinancePayoutCategory.GRANT -> {
                schGrantFen += amount
                schGrantCount++
            }
            FinancePayoutCategory.WORK_STUDY,
            FinancePayoutCategory.OTHER -> {
                otherFen += amount
                otherCount++
            }
        }
    }

    var unpaidFen = 0L
    var unpaidCount = 0
    var paidFeeFen = 0L
    for (fee in snapshot.fees) {
        if (fee.unpaidFen > 0L) {
            unpaidFen += fee.unpaidFen
            unpaidCount++
        }
        if (fee.paidFen > 0L) {
            paidFeeFen += fee.paidFen
        }
    }

    return FinanceSummaryStats(
        totalNetFen = totalNet,
        totalCount = filteredPayouts.size,
        mealSubsidyFen = mealFen,
        mealSubsidyCount = mealCount,
        scholarshipAndGrantFen = schGrantFen,
        scholarshipAndGrantCount = schGrantCount,
        workStudyAndOtherFen = otherFen,
        workStudyAndOtherCount = otherCount,
        unpaidFeeFen = unpaidFen,
        unpaidFeeCount = unpaidCount,
        totalPaidFeeFen = paidFeeFen
    )
}
