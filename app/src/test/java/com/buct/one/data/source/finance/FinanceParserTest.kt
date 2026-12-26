package com.buct.one.data.source.finance

import com.buct.one.data.model.FinancePayoutCategory
import com.buct.one.data.model.FinanceSnapshot
import com.buct.one.data.model.computeFinanceSummary
import com.buct.one.data.model.formatFinanceFen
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
              "data": {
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
        assertEquals("****", maskBankAccount("1234"))
        assertEquals("", maskBankAccount(""))
    }

    @Test
    fun parsePayoutAndFeePages_computesSummaryAccurately() {
        val payoutJson = """
            {
              "code": 200,
              "data": {
                "total": 4,
                "records": [
                  {
                    "nian": 2026,
                    "yue": 10,
                    "lsh": "20261001",
                    "ffxmmc": "本伙食补贴",
                    "je": "68.00",
                    "se": "0.00",
                    "sfje": "68.00",
                    "lrrq": "2026-10-15",
                    "yhzh": "6222020200012345678"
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
                    "yhzh": "6222020200012345678"
                  },
                  {
                    "nian": 2026,
                    "yue": 11,
                    "lsh": "20261102",
                    "ffxmmc": "人民奖学金二等",
                    "je": "1,500.00",
                    "se": "0.00",
                    "sfje": "1,500.00",
                    "lrrq": "2026-11-20",
                    "yhzh": "6222020200012345678"
                  },
                  {
                    "nian": 2025,
                    "yue": 12,
                    "lsh": "20251208",
                    "ffxmmc": "勤工助学津贴",
                    "je": "420.50",
                    "se": "0.50",
                    "sfje": "420.00",
                    "lrrq": "2025-12-25",
                    "yhzh": "6222020200012345678"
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
                "records": [
                  {
                    "sfqjmc": "2026-2027学年",
                    "sfxmmc": "学费",
                    "yjje": "5000.00",
                    "sjje": "5000.00",
                    "jmje": "0.00",
                    "qfje": "0.00"
                  },
                  {
                    "sfqjmc": "2026-2027学年",
                    "sfxmmc": "住宿费",
                    "yjje": "900.00",
                    "sjje": "0.00",
                    "jmje": "0.00",
                    "qfje": "900.00"
                  }
                ]
              }
            }
        """.trimIndent()

        val payoutsPage = FinanceParser.parsePayoutPage(payoutJson)
        assertEquals(4, payoutsPage.total)
        val sorted = FinanceParser.sortAndDedupePayouts(payoutsPage.items)
        assertEquals("人民奖学金二等", sorted[0].itemName)
        assertEquals(FinancePayoutCategory.SCHOLARSHIP, sorted[0].category)
        assertEquals(150000L, sorted[0].netAmountFen)
        assertEquals("****5678", sorted[0].maskedBankAccount)

        val feesPage = FinanceParser.parseFeePage(feeJson)
        assertEquals(2, feesPage.items.size)
        assertEquals(90000L, feesPage.items[1].unpaidFen)

        val snapshot = FinanceSnapshot(payouts = sorted, fees = feesPage.items)
        val allSummary = computeFinanceSummary(snapshot)
        assertEquals(205600L, allSummary.totalNetFen)
        assertEquals("2056.00", formatFinanceFen(allSummary.totalNetFen))
        assertEquals(13600L, allSummary.mealSubsidyFen)
        assertEquals(2, allSummary.mealSubsidyCount)
        assertEquals(150000L, allSummary.scholarshipAndGrantFen)
        assertEquals(1, allSummary.scholarshipAndGrantCount)
        assertEquals(42000L, allSummary.workStudyAndOtherFen)
        assertEquals(90000L, allSummary.unpaidFeeFen)
        assertEquals(1, allSummary.unpaidFeeCount)

        val y2026Summary = computeFinanceSummary(snapshot, yearFilter = 2026)
        assertEquals(163600L, y2026Summary.totalNetFen)
        assertEquals(3, y2026Summary.totalCount)
    }

    @Test
    fun inspectApiStatus_detectsUnauthorizedAndLoginToken() {
        val expired = FinanceParser.inspectApiStatus("""{"code":401,"msg":"token已过期，请重新登录"}""")
        assertFalse(expired.ok)
        assertTrue(expired.unauthorized)

        val loginResp = """{"code":200,"data":{"token":"eyJhbGciOiJIUzI1NiJ9.mock.sig"}}"""
        assertTrue(FinanceParser.inspectApiStatus(loginResp).ok)
        assertEquals("eyJhbGciOiJIUzI1NiJ9.mock.sig", FinanceParser.parseLoginToken(loginResp))
    }
}
