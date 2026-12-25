package com.buct.course.ui.screen

import org.junit.Assert.assertEquals
import org.junit.Test

class GradeSummaryTest {
    private fun grade(
        credits: String,
        gpa: String,
        name: String = "课程",
        score: String = "85",
        type: String = "",
        code: String = "",
        year: String = "",
        term: String = "",
        examNature: String = ""
    ) = GradeItemUi(
        courseName = name,
        grade = score,
        credits = credits,
        gpa = gpa,
        courseType = type,
        year = year,
        term = term,
        courseCode = code,
        examNature = examNature
    )

    @Test fun passFailAndBlankGradesDoNotEnterGpa() {
        assertEquals(
            "--",
            semesterAverageGpa(
                listOf(
                    grade("2", "", name = "实验P", score = "P"),
                    grade("3", "0", name = "合格课", score = "合格"),
                    grade("1", "", name = "未出分", score = "--")
                )
            )
        )
    }

    @Test fun missingGpaFallsBackTo433ScaleIncludingZeroForFail() {
        val grades = listOf(
            grade("2", "", name = "高数", score = "96"),  // 4.33
            grade("2", "", name = "大物", score = "55"),  // 0.00
            grade("3", "", name = "选修", score = "P")    // excluded from GPA
        )
        assertEquals("2.17", semesterAverageGpa(grades))
    }

    @Test fun aReportedZeroGradePointRemainsZero() {
        assertEquals("0.00", semesterAverageGpa(listOf(grade("2", "0", score = "50"))))
    }

    @Test fun earnedCreditsIncludesPassedTwoLevelAndExcludesFailAndBlank() {
        val grades = listOf(
            grade("2", "", name = "实验P", score = "P"),
            grade("1.5", "", name = "素质课", score = "合格"),
            grade("3", "0", name = "挂科", score = "F"),
            grade("2", "", name = "不合格", score = "U"),
            grade("4", "", name = "未出分", score = "")
        )
        assertEquals(3.5, earnedCredits(grades), 1e-6)
    }

    @Test fun semesterWeightedAverageScoreComputesCreditWeightedMean() {
        val grades = listOf(
            grade("4", "", name = "高数", score = "95"),
            grade("2", "", name = "大物", score = "80"),
            grade("2", "", name = "英语", score = "A-") // 87
        )
        assertEquals("89.25", semesterWeightedAverageScore(grades))
    }

    @Test fun semesterWeightedAverageScoreDeduplicatesRetakeAttempts() {
        val grades = listOf(
            grade("4", "", name = "高数", score = "50", code = "MAT1", year = "2024", term = "12"),
            grade("4", "", name = "高数", score = "80", code = "MAT1", year = "2025", term = "3"),
            grade("2", "", name = "英语", score = "90", code = "ENG1")
        )
        assertEquals("83.33", semesterWeightedAverageScore(grades))
    }

    @Test fun semesterWeightedAverageScoreExcludesPeQualityAndPassFail() {
        val excluded = listOf(
            grade("3", "", name = "体育(1)", score = "100"),
            grade("2", "", name = "摄影", score = "95", type = "素质教育课程选修"),
            grade("2", "", name = "实验", score = "合格"),
            grade("1", "", name = "未出分", score = "--")
        )
        assertEquals("--", semesterWeightedAverageScore(excluded))

        val mixed = excluded + grade("2", "", name = "高数", score = "88")
        assertEquals("88.00", semesterWeightedAverageScore(mixed))
    }
}
