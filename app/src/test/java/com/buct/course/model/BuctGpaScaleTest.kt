package com.buct.course.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuctGpaScaleTest {

    @Test
    fun `letter grades map to exact 4_33 scale`() {
        val expected = mapOf(
            "A+" to 4.33,
            "A" to 4.00,
            "A-" to 3.67,
            "B+" to 3.33,
            "B" to 3.00,
            "B-" to 2.67,
            "C+" to 2.33,
            "C" to 2.00,
            "C-" to 1.67,
            "D+" to 1.33,
            "D" to 1.00,
            "F" to 0.00
        )
        expected.forEach { (letter, point) ->
            assertEquals("letter $letter", point, BuctGpaScale.gradePointFromScore(letter)!!, 1e-6)
        }
    }

    @Test
    fun `numeric score boundaries map to exact 4_33 scale`() {
        val boundaries = listOf(
            "100" to 4.33, "95" to 4.33,
            "94" to 4.00, "90" to 4.00,
            "89" to 3.67, "85" to 3.67,
            "84" to 3.33, "82" to 3.33,
            "81" to 3.00, "78" to 3.00,
            "77" to 2.67, "75" to 2.67,
            "74" to 2.33, "72" to 2.33,
            "71" to 2.00, "68" to 2.00,
            "67" to 1.67, "64" to 1.67,
            "63" to 1.33, "61" to 1.33,
            "60" to 1.00,
            "59" to 0.00, "0" to 0.00
        )
        boundaries.forEach { (score, point) ->
            assertEquals("score $score", point, BuctGpaScale.gradePointFromScore(score)!!, 1e-6)
        }
    }

    @Test
    fun `pass fail and blank grades are excluded from GPA`() {
        listOf("P", "p", "U", "u", "Pass", "Unpass", "合格", "不合格", "通过", "不通过", "", "--").forEach {
            assertNull("grade '$it' should not have GPA", BuctGpaScale.gradePointFromScore(it))
        }
    }

    @Test
    fun `credit earned accepts passing grades including P and rejects U F blank`() {
        listOf("P", "p", "Pass", "合格", "及格", "通过", "A+", "D", "60", "95").forEach {
            assertTrue("grade '$it' should earn credit", BuctGpaScale.isCreditEarned(it))
        }
        listOf("U", "u", "Unpass", "不合格", "不及格", "不通过", "未通过", "F", "59", "", "--", "未出分", "缓考", "缺考").forEach {
            assertFalse("grade '$it' should not earn credit", BuctGpaScale.isCreditEarned(it))
        }
    }

    @Test
    fun `numericScoreFromGrade keeps numeric scores and applies makeup pass rule`() {
        assertEquals(92.5, BuctGpaScale.numericScoreFromGrade("92.5")!!, 1e-6)
        assertEquals(60.0, BuctGpaScale.numericScoreFromGrade("60", examNature = "补考一")!!, 1e-6)
        assertEquals(0.0, BuctGpaScale.numericScoreFromGrade("0")!!, 1e-6)
        assertEquals(60.0, BuctGpaScale.numericScoreFromGrade("及格", examNature = "补考一")!!, 1e-6)
        assertEquals(65.0, BuctGpaScale.numericScoreFromGrade("及格")!!, 1e-6)
    }

    @Test
    fun `numericScoreFromGrade maps five level Chinese grades`() {
        val expected = mapOf(
            "优" to 95.0, "优秀" to 95.0,
            "良" to 85.0, "良好" to 85.0,
            "中" to 75.0, "中等" to 75.0,
            "不及格" to 0.0
        )
        expected.forEach { (grade, score) ->
            assertEquals("grade $grade", score, BuctGpaScale.numericScoreFromGrade(grade)!!, 1e-6)
        }
    }

    @Test
    fun `numericScoreFromGrade maps letter grades to 4_33 midpoints`() {
        val expected = mapOf(
            "A+" to 97.5, "A" to 92.0, "A-" to 87.0,
            "B+" to 83.0, "B" to 79.5, "B-" to 76.0,
            "C+" to 73.0, "C" to 69.5, "C-" to 65.5,
            "D+" to 62.0, "D" to 60.0,
            "F" to 0.0, "E" to 0.0
        )
        expected.forEach { (letter, score) ->
            assertEquals("letter $letter", score, BuctGpaScale.numericScoreFromGrade(letter)!!, 1e-6)
        }
        assertEquals(79.5, BuctGpaScale.numericScoreFromGrade("b")!!, 1e-6)
    }

    @Test
    fun `numericScoreFromGrade returns null for pass fail ungraded and unknown`() {
        listOf("P", "U", "Pass", "合格", "不合格", "通过", "不通过", "未通过").forEach {
            assertNull("grade '$it' should not have numeric score", BuctGpaScale.numericScoreFromGrade(it))
        }
        listOf("", "--", "null", "未出分", "缓考", "缺考", "免修", "未知等级").forEach {
            assertNull("grade '$it' should not have numeric score", BuctGpaScale.numericScoreFromGrade(it))
        }
    }
}
