package com.buct.one.data.source.finance

import com.buct.one.data.model.FinanceSnapshot
import com.buct.one.data.model.cleanFinanceFeeItemName
import com.buct.one.data.model.computeFinanceSummary
import com.buct.one.data.model.formatFinanceFen
import com.buct.one.data.model.formatFinanceRecordTime
import com.buct.one.data.model.maskBankAccount
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FinanceParserTest {

    @Test
    fun parseCwcxLaunchParams_extractsStandardAndHashQuery() {
        val standardUrl =
            "https://cwcx.buct.edu.cn/gxzhcxzhb/login?Userid=2099000001&iCypt=abc123&iStamp=1700000000&yzm=yzm".toHttpUrl()
        val parsed = FinanceParser.parseCwcxLaunchParams(standardUrl)
        assertNotNull(parsed)
        assertEquals("2099000001", parsed!!.userId)
        assertEquals("abc123", parsed.iCypt)
        assertEquals("1700000000", parsed.iStamp)
        assertEquals("yzm", parsed.yzm)

        val hashUrl =
            "https://cwcx.buct.edu.cn/#/gxzhcxzhb/login?Userid=2099000002&iCypt=xyz789&iStamp=1700000001".toHttpUrl()
        val parsedHash = FinanceParser.parseCwcxLaunchParams(hashUrl)
        assertNotNull(parsedHash)
        assertEquals("2099000002", parsedHash!!.userId)
        assertEquals("xyz789", parsedHash.iCypt)
        assertEquals("1700000001", parsedHash.iStamp)
        assertEquals("yzm", parsedHash.yzm)

        val unrelated = "https://cwmh.buct.edu.cn/dlpt/Newindex.aspx".toHttpUrl()
        assertNull(FinanceParser.parseCwcxLaunchParams(unrelated))
    }

    @Test
    fun parseStudentProfile_masksBankAccountAndIgnoresIdCard() {
        val raw = """
            {
              "code": 200,
              "msg": "success",
              "data": [
                {
                  "xm": "测试同学",
                  "xh": "2099000001",
                  "xb": "男",
                  "bmmc": "信息科学与技术学院",
                  "zymc": "计算机科学与技术",
                  "bjmc": "计科2301",
                  "xsztmc": "在校",
                  "sfzh": "110101200001011234",
                  "yhzh": "6222020200012345678"
                }
              ]
            }
        """.trimIndent()

        val profile = FinanceParser.parseStudentProfile(raw)
        assertEquals("测试同学", profile.name)
        assertEquals("2099000001", profile.studentId)
        assertEquals("信息科学与技术学院", profile.department)
        assertEquals("计科2301", profile.className)
        assertEquals("****5678", profile.maskedBankAccount)
        assertFalse(profile.toString().contains("110101200001011234"))
        assertFalse(profile.toString().contains("6222020200012345678"))
        assertEquals("****5678", maskBankAccount("***************5678"))
        assertEquals("****5678", maskBankAccount("****5678"))
        assertEquals("****5678", maskBankAccount("6222***********5678"))
        assertEquals("622202**********", maskBankAccount("622202**********"))
        assertEquals("", maskBankAccount("****************"))
        assertEquals("****", maskBankAccount("1234"))
        assertEquals("", maskBankAccount(""))
    }

    @Test
    fun parsePayoutAndFeePages_skipsSummaryRowsAndAggregatesByRealItemName() {
        val payoutJson = """
            {
              "code": 200,
              "data": {
                "total": 4,
                "data": [
                  {
                    "nian": 2026,
                    "yue": 10,
                    "lsh": "20261001",
                    "ffxmmc": "本伙食补贴",
                    "zy": "十月伙食补贴",
                    "bmmc": "学生处",
                    "xmmc": "学生副食补贴经费",
                    "je": "68.00",
                    "se": "0.00",
                    "sfje": "68.00",
                    "lrrq": "2026-10-15 00:00:00",
                    "pzrq": "2026-10-16",
                    "sfzh": "110101200001011234",
                    "yhzh": "6222020200012345678",
                    "iszj": 0
                  },
                  {
                    "nian": 2026,
                    "yue": 11,
                    "lsh": "20261101",
                    "ffxmmc": "本伙食补贴",
                    "je": 68,
                    "se": 0,
                    "sfje": 68,
                    "lrrq": "2026-11-15",
                    "yhzh_": "6222****5678",
                    "iszj": 0
                  },
                  {
                    "nian": 2026,
                    "yue": 11,
                    "lsh": "20261102",
                    "ffxmmc": "本国助",
                    "je": "330.00",
                    "se": "0.00",
                    "sfje": "330.00",
                    "lrrq": "2026-11-20",
                    "yhzh": "6222020200012345678",
                    "iszj": 0
                  },
                  {
                    "nian": 2025,
                    "yue": 12,
                    "lsh": "20251208",
                    "ffxmmc": "本国助补发",
                    "je": "330.00",
                    "se": "0.00",
                    "sfje": "330.00",
                    "lrrq": "2025-12-25",
                    "yhzh": "6222020200012345678",
                    "iszj": 0
                  },
                  {
                    "ffxmmc": "合计",
                    "je": "796.00",
                    "sfje": "796.00",
                    "iszj": 1
                  }
                ]
              }
            }
        """.trimIndent()

        val feeJson = """
            {
              "code": 200,
              "data": {
                "total": 2,
                "data": [
                  {
                    "sfqjmc": "2025-2026学年",
                    "sfxmmc": "001/高校学费",
                    "yjje": "5000.00",
                    "sjje": "5000.00",
                    "tfje": "0.00",
                    "jmje": "0.00",
                    "qfje": "0.00",
                    "iszj": 0
                  },
                  {
                    "sfqjmc": "2026-2027学年",
                    "sfxmmc": "002/高校住宿费",
                    "yjje": "900.00",
                    "sjje": "0.00",
                    "tfje": "100.00",
                    "jmje": "0.00",
                    "qfje": "900.00",
                    "iszj": 0
                  },
                  {
                    "sfqjmc": "合计",
                    "yjje": "5900.00",
                    "sjje": "5000.00",
                    "iszj": 1
                  }
                ]
              }
            }
        """.trimIndent()

        val payoutsPage = FinanceParser.parsePayoutPage(payoutJson)
        assertEquals(4, payoutsPage.items.size)
        val sorted = FinanceParser.sortAndDedupePayouts(payoutsPage.items)
        assertEquals("本国助", sorted[0].itemName)
        assertEquals(33000L, sorted[0].netAmountFen)
        assertEquals("****5678", sorted[0].maskedBankAccount)
        assertFalse(sorted.any { it.toString().contains("110101200001011234") })

        val octMeal = sorted.first { it.serialNo == "20261001" }
        assertEquals("2026-10-15", octMeal.recordDate)
        assertEquals("十月伙食补贴", octMeal.summaryText)
        assertEquals("学生处", octMeal.departmentName)
        assertEquals("学生副食补贴经费", octMeal.projectName)
        assertEquals("2026-10-16", octMeal.voucherDate)

        val feesPage = FinanceParser.parseFeePage(feeJson)
        assertEquals(2, feesPage.items.size)
        val sortedFees = FinanceParser.sortFees(feesPage.items)
        assertEquals("2026-2027学年", sortedFees[0].periodName)
        assertEquals("高校住宿费", sortedFees[0].itemName)
        assertEquals(10000L, sortedFees[0].refundFen)
        assertEquals(90000L, sortedFees[0].unpaidFen)
        assertEquals("高校学费", cleanFinanceFeeItemName("001/高校学费"))

        val snapshot = FinanceSnapshot(payouts = sorted, fees = sortedFees)
        val allSummary = computeFinanceSummary(snapshot)
        assertEquals(79600L, allSummary.totalNetFen)
        assertEquals("796.00", formatFinanceFen(allSummary.totalNetFen))
        assertEquals(3, allSummary.itemGroups.size)
        assertEquals("本国助", allSummary.itemGroups[0].itemName)
        assertEquals(33000L, allSummary.itemGroups[0].totalNetFen)
        assertEquals("本国助补发", allSummary.itemGroups[1].itemName)
        assertEquals("本伙食补贴", allSummary.itemGroups[2].itemName)
        assertEquals(2, allSummary.itemGroups[2].count)
        assertEquals(13600L, allSummary.itemGroups[2].totalNetFen)
        assertEquals(90000L, allSummary.unpaidFeeFen)
        assertEquals(1, allSummary.unpaidFeeCount)
        assertEquals(10000L, allSummary.totalRefundFeeFen)

        val y2026Summary = computeFinanceSummary(snapshot, yearFilter = 2026)
        assertEquals(46600L, y2026Summary.totalNetFen)
        assertEquals(3, y2026Summary.totalCount)
    }

    @Test
    fun inspectApiStatus_andFormatRecordTime() {
        val expired = FinanceParser.inspectApiStatus("""{"code":401,"msg":"token已过期，请重新登录"}""")
        assertFalse(expired.ok)
        assertTrue(expired.unauthorized)

        val loginResp = """{"code":200,"data":{"token":"eyJhbGciOiJIUzI1NiJ9.mock.sig"}}"""
        assertTrue(FinanceParser.inspectApiStatus(loginResp).ok)
        assertEquals("eyJhbGciOiJIUzI1NiJ9.mock.sig", FinanceParser.parseLoginToken(loginResp))

        assertEquals("2026-11-15", formatFinanceRecordTime(2026, 11, "2026-11-15 00:00:00"))
        assertEquals("2026年10月 · 入账 2026-11-05", formatFinanceRecordTime(2026, 10, "2026-11-05 00:00:00"))
        assertEquals("2026年10月", formatFinanceRecordTime(2026, 10, ""))
    }
}
