package com.buct.one.data.store

import android.content.Context
import com.buct.one.data.model.DomainSlice
import com.buct.one.data.model.FinanceFeeRecord
import com.buct.one.data.model.FinancePayoutRecord
import com.buct.one.data.model.FinanceProfile
import com.buct.one.data.model.FinanceSnapshot
import com.buct.one.data.model.Provenance
import com.buct.one.data.model.RefreshState
import com.buct.one.data.model.cleanFinanceFeeItemName
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.max

/**
 * 北化财务系统本地快照存储。
 *
 * 严格遵循数据层四条铁律：
 * 1. 失败永不产生新 data，旧快照原样保留；
 * 2. NEVER != EMPTY_CONFIRMED；
 * 3. parserVersion 只增不减；
 * 4. capturedAt 单调不减。
 * 绝不持久化身份证号、完整银行卡号或 JWT 凭据。
 */
class FinanceStore(private val rootDir: File) {

    constructor(context: Context, accountKey: String = "default") : this(
        File(File(context.applicationContext.filesDir, "campus"), sanitizeKey(accountKey))
    )

    private val snapshotFile: File get() = File(rootDir, "finance.snapshot.v1.json")

    @Synchronized
    fun read(defaultParserVersion: Int): DomainSlice<FinanceSnapshot> {
        if (!snapshotFile.exists()) {
            return DomainSlice.never(SOURCE_ID, defaultParserVersion)
        }
        return runCatching {
            val root = JSONObject(snapshotFile.readText(Charsets.UTF_8))
            val provObj = root.getJSONObject("provenance")
            val provenance = Provenance(
                source = provObj.optString("source", SOURCE_ID),
                capturedAt = provObj.optLong("capturedAt", 0L),
                parserVersion = provObj.optInt("parserVersion", defaultParserVersion),
                refreshState = runCatching {
                    RefreshState.valueOf(provObj.optString("refreshState", RefreshState.NEVER.name))
                }.getOrDefault(RefreshState.NEVER),
                complete = provObj.optBoolean("complete", true),
                incompleteReason = provObj.optString("incompleteReason", "").ifEmpty { null }
            )
            val snapshot = root.optJSONObject("data")?.let(::decodeSnapshot)
            val lastError = root.optString("lastError", "").ifEmpty { null }
            DomainSlice(snapshot, provenance, lastError)
        }.getOrElse {
            DomainSlice.never(SOURCE_ID, defaultParserVersion)
        }
    }

    @Synchronized
    fun commitSuccess(
        snapshot: FinanceSnapshot,
        parserVersion: Int,
        nowMillis: Long = System.currentTimeMillis()
    ): DomainSlice<FinanceSnapshot> {
        val prev = read(parserVersion)
        val monotonicTime = max(nowMillis, prev.provenance.capturedAt)
        val monotonicVersion = max(parserVersion, prev.provenance.parserVersion)
        val state = if (snapshot.payouts.isEmpty() && snapshot.fees.isEmpty()) {
            RefreshState.EMPTY_CONFIRMED
        } else {
            RefreshState.FRESH
        }
        val complete = !snapshot.payoutTruncated && !snapshot.feeTruncated
        val incompleteReason = when {
            snapshot.payoutTruncated && snapshot.feeTruncated -> "流水与学费记录较多，已截取最新部分"
            snapshot.payoutTruncated -> "发放流水超过上限，已截取最新 ${snapshot.payouts.size} 条"
            snapshot.feeTruncated -> "学费记录超过上限，已截取最新 ${snapshot.fees.size} 条"
            else -> null
        }
        val next = DomainSlice(
            data = snapshot,
            provenance = Provenance(
                source = SOURCE_ID,
                capturedAt = monotonicTime,
                parserVersion = monotonicVersion,
                refreshState = state,
                complete = complete,
                incompleteReason = incompleteReason
            ),
            lastError = null
        )
        writeSlice(next)
        return next
    }

    @Synchronized
    fun commitFailure(
        errorMessage: String,
        parserVersion: Int
    ): DomainSlice<FinanceSnapshot> {
        val prev = read(parserVersion)
        val nextState = if (prev.data != null) RefreshState.FAILED_FALLBACK else prev.provenance.refreshState
        val next = DomainSlice(
            data = prev.data,
            provenance = prev.provenance.copy(
                parserVersion = max(parserVersion, prev.provenance.parserVersion),
                refreshState = nextState
            ),
            lastError = errorMessage
        )
        writeSlice(next)
        return next
    }

    @Synchronized
    fun clear(parserVersion: Int): DomainSlice<FinanceSnapshot> {
        runCatching { snapshotFile.delete() }
        return DomainSlice.never(SOURCE_ID, parserVersion)
    }

    private fun writeSlice(slice: DomainSlice<FinanceSnapshot>) {
        val root = JSONObject().apply {
            put("provenance", JSONObject().apply {
                put("source", slice.provenance.source)
                put("capturedAt", slice.provenance.capturedAt)
                put("parserVersion", slice.provenance.parserVersion)
                put("refreshState", slice.provenance.refreshState.name)
                put("complete", slice.provenance.complete)
                slice.provenance.incompleteReason?.let { put("incompleteReason", it) }
            })
            slice.data?.let { put("data", encodeSnapshot(it)) }
            slice.lastError?.let { put("lastError", it) }
        }
        snapshotFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
        val tmp = File(rootDir, "finance.snapshot.v1.tmp")
        tmp.writeText(root.toString(), Charsets.UTF_8)
        if (snapshotFile.exists()) snapshotFile.delete()
        if (!tmp.renameTo(snapshotFile)) {
            snapshotFile.writeText(root.toString(), Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun encodeSnapshot(snap: FinanceSnapshot): JSONObject = JSONObject().apply {
        put("profile", JSONObject().apply {
            put("name", snap.profile.name)
            put("studentId", snap.profile.studentId)
            put("gender", snap.profile.gender)
            put("department", snap.profile.department)
            put("major", snap.profile.major)
            put("className", snap.profile.className)
            put("studentStatus", snap.profile.studentStatus)
            put("maskedBankAccount", snap.profile.maskedBankAccount)
        })
        put("payoutTotalCount", snap.payoutTotalCount)
        put("feeTotalCount", snap.feeTotalCount)
        put("payoutTruncated", snap.payoutTruncated)
        put("feeTruncated", snap.feeTruncated)
        put("payouts", JSONArray().apply {
            snap.payouts.forEach { rec ->
                put(JSONObject().apply {
                    put("id", rec.id)
                    put("year", rec.year)
                    put("month", rec.month)
                    put("serialNo", rec.serialNo)
                    put("itemName", rec.itemName)
                    put("grossAmountFen", rec.grossAmountFen)
                    put("taxFen", rec.taxFen)
                    put("netAmountFen", rec.netAmountFen)
                    put("recordDate", rec.recordDate)
                    put("maskedBankAccount", rec.maskedBankAccount)
                    put("summaryText", rec.summaryText)
                    put("departmentName", rec.departmentName)
                    put("projectName", rec.projectName)
                    put("voucherDate", rec.voucherDate)
                    put("remark", rec.remark)
                })
            }
        })
        put("fees", JSONArray().apply {
            snap.fees.forEach { fee ->
                put(JSONObject().apply {
                    put("periodName", fee.periodName)
                    put("itemName", fee.itemName)
                    put("shouldPayFen", fee.shouldPayFen)
                    put("paidFen", fee.paidFen)
                    put("waivedFen", fee.waivedFen)
                    put("unpaidFen", fee.unpaidFen)
                    put("refundFen", fee.refundFen)
                })
            }
        })
    }

    private fun decodeSnapshot(obj: JSONObject): FinanceSnapshot {
        val profObj = obj.optJSONObject("profile")
        val profile = if (profObj != null) {
            FinanceProfile(
                name = profObj.optString("name", ""),
                studentId = profObj.optString("studentId", ""),
                gender = profObj.optString("gender", ""),
                department = profObj.optString("department", ""),
                major = profObj.optString("major", ""),
                className = profObj.optString("className", ""),
                studentStatus = profObj.optString("studentStatus", ""),
                maskedBankAccount = profObj.optString("maskedBankAccount", "")
                    .takeIf { it.any { ch -> ch.isDigit() } }
                    .orEmpty()
            )
        } else {
            FinanceProfile()
        }

        val payoutsArr = obj.optJSONArray("payouts") ?: JSONArray()
        val payouts = ArrayList<FinancePayoutRecord>(payoutsArr.length())
        for (i in 0 until payoutsArr.length()) {
            val item = payoutsArr.optJSONObject(i) ?: continue
            payouts.add(
                FinancePayoutRecord(
                    id = item.optString("id", ""),
                    year = item.optInt("year", 0),
                    month = item.optInt("month", 0),
                    serialNo = item.optString("serialNo", ""),
                    itemName = item.optString("itemName", ""),
                    grossAmountFen = item.optLong("grossAmountFen", 0L),
                    taxFen = item.optLong("taxFen", 0L),
                    netAmountFen = item.optLong("netAmountFen", 0L),
                    recordDate = item.optString("recordDate", ""),
                    maskedBankAccount = item.optString("maskedBankAccount", "")
                        .takeIf { it.any { ch -> ch.isDigit() } }
                        .orEmpty(),
                    summaryText = item.optString("summaryText", ""),
                    departmentName = item.optString("departmentName", ""),
                    projectName = item.optString("projectName", ""),
                    voucherDate = item.optString("voucherDate", ""),
                    remark = item.optString("remark", "")
                )
            )
        }

        val feesArr = obj.optJSONArray("fees") ?: JSONArray()
        val fees = ArrayList<FinanceFeeRecord>(feesArr.length())
        for (i in 0 until feesArr.length()) {
            val item = feesArr.optJSONObject(i) ?: continue
            fees.add(
                FinanceFeeRecord(
                    periodName = item.optString("periodName", ""),
                    itemName = cleanFinanceFeeItemName(item.optString("itemName", "")),
                    shouldPayFen = item.optLong("shouldPayFen", 0L),
                    paidFen = item.optLong("paidFen", 0L),
                    waivedFen = item.optLong("waivedFen", 0L),
                    unpaidFen = item.optLong("unpaidFen", 0L),
                    refundFen = item.optLong("refundFen", 0L)
                )
            )
        }

        return FinanceSnapshot(
            profile = profile,
            payouts = payouts,
            fees = fees,
            payoutTotalCount = obj.optInt("payoutTotalCount", payouts.size),
            feeTotalCount = obj.optInt("feeTotalCount", fees.size),
            payoutTruncated = obj.optBoolean("payoutTruncated", false),
            feeTruncated = obj.optBoolean("feeTruncated", false)
        )
    }

    companion object {
        private const val SOURCE_ID = "buct_finance_cwcx"

        private fun sanitizeKey(raw: String): String {
            val cleaned = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
            return cleaned.ifBlank { "default" }
        }
    }
}
