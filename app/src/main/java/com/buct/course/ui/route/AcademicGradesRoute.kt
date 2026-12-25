package com.buct.course.ui.route

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import com.buct.course.ui.system.rememberPageData
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.buct.course.academic.*
import com.buct.course.manager.LocalStore
import com.buct.course.manager.SessionToken
import com.buct.course.manager.SyncSettings
import com.buct.course.manager.UserManager
import com.buct.course.model.SchoolConfig
import com.buct.course.ui.screen.ExamItemUi
import com.buct.course.ui.screen.GradeItemUi
import com.buct.course.ui.screen.GradesScreen
import com.buct.course.ui.system.GlassToaster
import com.buct.course.utils.SessionRenewer
import com.buct.course.utils.SessionRepair
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume

@Composable
fun AcademicGradesRoute(school: SchoolConfig) {
    val context = LocalContext.current
    val account = UserManager.getInstance().currentAccountStorageKey
    val sessions = UserManager.getInstance().sessionState
    val session by sessions.state.collectAsState()
    val expectedSession = session.token
    var tab by rememberSaveable(account) { mutableIntStateOf(0) }
    var report by rememberPageData("academic.grades") { AcademicGradeReport(emptyList()) }
    var reportLoaded by rememberPageData("academic.grades.loaded") { false }
    var semester by rememberSaveable(account) { mutableStateOf("") }
    var loading by remember(account) { mutableStateOf(true) }
    var error by remember(account) { mutableStateOf("") }
    var revision by remember(account) { mutableIntStateOf(0) }
    var exams by rememberPageData<List<ExamItemUi>>("academic.exams") { emptyList() }
    var examsLoaded by rememberPageData("academic.exams.loaded") { false }
    var examLoading by remember(account) { mutableStateOf(false) }
    var examError by remember(account) { mutableStateOf("") }
    var examRevision by remember(account) { mutableIntStateOf(0) }
    var gradesSyncedToken by remember(account) { mutableStateOf<SessionToken?>(null) }
    var examsSyncedToken by remember(account) { mutableStateOf<SessionToken?>(null) }
    var gradesReqSeq by remember { mutableIntStateOf(0) }
    var examsReqSeq by remember { mutableIntStateOf(0) }
    var cacheHydrated by remember(account) { mutableStateOf(false) }
    val semesters = remember(report) { AcademicStudyBridge.semesters(report.grades).ifEmpty { listOf(AcademicStudyReader.calendarTerm().id) } }
    val semesterGrades = remember(report, semester) { report.grades.filter { it.term == semester }.map(AcademicStudyBridge::grade) }
    val overallGrades = remember(report) { report.grades.map(AcademicStudyBridge::grade) }
    val overallStats = remember(report) { AcademicStudyBridge.stats(report) }

    LaunchedEffect(account) {
        if (report.grades.isEmpty()) {
            val cached = withContext(Dispatchers.IO) { loadAcademicGradesLocal(context, account) }
            if (cached != null && report.grades.isEmpty()) {
                report = cached
                reportLoaded = true
            }
        }
        if (semester.isBlank() && report.grades.isNotEmpty()) {
            val available = AcademicStudyBridge.semesters(report.grades)
            semester = available.firstOrNull() ?: AcademicStudyReader.calendarTerm().id
        }
        if (exams.isEmpty()) {
            val cached = withContext(Dispatchers.IO) { loadAcademicExamsLocal(context, account) }
            if (cached != null && exams.isEmpty()) {
                exams = cached
                examsLoaded = true
            }
        }
        cacheHydrated = true
    }
    LaunchedEffect(account, revision, session.token, cacheHydrated) {
        if (!cacheHydrated) return@LaunchedEffect
        val expected = expectedSession
        if (revision == 0 && reportLoaded && gradesSyncedToken == expected) { loading = false; return@LaunchedEffect }
        loading = true; error = ""
        if (!SyncSettings.enabled(context)) { loading = false; return@LaunchedEffect }
        var didRetry = false
        var token = expected
        while (true) {
            if (!sessions.isCurrent(token)) return@LaunchedEffect
            val mySeq = ++gradesReqSeq
            var retry = false
            try {
                val loaded = withContext(Dispatchers.IO) {
                    if (sessions.isCurrent(token) && sessions.state.value.expired)
                        throw AcademicException(AcademicStatus.SESSION_EXPIRED, "登录已失效，请重新登录")
                    AcademicStudyBridge.reader(school, account, token).grades()
                }
                if (!sessions.isCurrent(token)) return@LaunchedEffect
                report = loaded
                reportLoaded = true
                gradesSyncedToken = token
                val available = AcademicStudyBridge.semesters(loaded.grades)
                if (semester.isBlank() || semester !in available) semester = available.firstOrNull() ?: AcademicStudyReader.calendarTerm().id
                withContext(Dispatchers.IO) { saveAcademicGradesLocal(context, account, loaded) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!sessions.isCurrent(token)) return@LaunchedEffect
                if ((e as? AcademicException)?.status == AcademicStatus.SESSION_EXPIRED) {
                    if (!didRetry && SessionRenewer.canRenew()) {
                        didRetry = true
                        val outcome = repairSession(context)
                        if (outcome.ok) {
                            token = sessions.token
                            retry = true
                        } else {
                            com.buct.course.network.CourseApiClient.getInstance().notifyCookieExpired(token)
                            error = "登录已过期（${outcome.message ?: "请重新登录"}），当前展示历史缓存"
                        }
                    } else {
                        com.buct.course.network.CourseApiClient.getInstance().notifyCookieExpired(token)
                        error = "登录已过期，当前展示历史缓存；请到登录页重新登录"
                    }
                } else {
                    error = e.message ?: "成绩加载失败，请重试"
                }
            } finally {
                if (!retry && mySeq == gradesReqSeq) loading = false
            }
            if (!retry) break
        }
    }
    LaunchedEffect(account, tab, examRevision, session.token, cacheHydrated) {
        if (!cacheHydrated) return@LaunchedEffect
        val expected = expectedSession
        if (tab != 3) return@LaunchedEffect
        if (examsLoaded && examsSyncedToken == expected) return@LaunchedEffect
        examLoading = true; examError = ""
        if (!SyncSettings.enabled(context)) { examLoading = false; return@LaunchedEffect }
        var didRetry = false
        var token = expected
        while (true) {
            if (!sessions.isCurrent(token)) return@LaunchedEffect
            val mySeq = ++examsReqSeq
            var retry = false
            try {
                val loaded = withContext(Dispatchers.IO) {
                    if (sessions.isCurrent(token) && sessions.state.value.expired)
                        throw AcademicException(AcademicStatus.SESSION_EXPIRED, "登录已失效，请重新登录")
                    val reader = AcademicStudyBridge.reader(school, account, token)
                    reader.exams(reader.catalog().currentTerm).map(AcademicStudyBridge::exam)
                }
                if (!sessions.isCurrent(token)) return@LaunchedEffect
                exams = loaded
                examsLoaded = true
                examsSyncedToken = token
                withContext(Dispatchers.IO) { saveAcademicExamsLocal(context, account, loaded) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (!sessions.isCurrent(token)) return@LaunchedEffect
                if ((e as? AcademicException)?.status == AcademicStatus.SESSION_EXPIRED) {
                    if (!didRetry && SessionRenewer.canRenew()) {
                        didRetry = true
                        val outcome = repairSession(context)
                        if (outcome.ok) {
                            token = sessions.token
                            retry = true
                        } else {
                            com.buct.course.network.CourseApiClient.getInstance().notifyCookieExpired(token)
                            examError = "登录已过期（${outcome.message ?: "请重新登录"}），当前展示历史缓存"
                        }
                    } else {
                        com.buct.course.network.CourseApiClient.getInstance().notifyCookieExpired(token)
                        examError = "登录已过期，当前展示历史缓存；请到登录页重新登录"
                    }
                } else {
                    examError = e.message ?: "考试安排加载失败，请重试"
                }
            } finally {
                if (!retry && mySeq == examsReqSeq) examLoading = false
            }
            if (!retry) break
        }
    }
    com.buct.course.ui.system.ReportPageContent(report.grades.isNotEmpty() || exams.isNotEmpty())
    GradesScreen(currentTab = tab, onTabChange = { tab = it },
        semesterGrades = semesterGrades,
        semesters = semesters, currentSemester = semester, onSemesterChange = { semester = it },
        semesterIsLoading = loading, overallGrades = overallGrades,
        overallStats = overallStats, overallIsLoading = loading,
        examList = exams,
        examSemesters = emptyList(),
        currentExamSemester = "",
        onExamSemesterChange = {},
        examIsLoading = examLoading,
        onRefresh = { if (tab == 3) { examsLoaded = false; examRevision++ } else revision++ },
        semesterError = error, overallError = error, examError = examError,
        onExportGrades = { exportAcademicGrades(context, it) })
}

private suspend fun repairSession(context: Context): SessionRepair.Outcome =
    suspendCancellableCoroutine { cont ->
        SessionRepair.repair(context) { outcome ->
            if (cont.isActive) cont.resume(outcome)
        }
    }

private fun academicGradeToJson(g: AcademicGrade) = org.json.JSONObject().apply {
    put("name", g.name); put("score", g.score); put("credits", g.credits); put("gradePoint", g.gradePoint)
    put("type", g.type); put("term", g.term); put("code", g.code); put("college", g.college)
    put("sectionId", g.sectionId); put("detail", g.detail)
}

private fun academicGradeFromJson(o: org.json.JSONObject) = AcademicGrade(
    name = o.optString("name"), score = o.optString("score"), credits = o.optString("credits"),
    gradePoint = o.optString("gradePoint"), type = o.optString("type"), term = o.optString("term"),
    code = o.optString("code"), college = o.optString("college"), sectionId = o.optString("sectionId"),
    detail = o.optString("detail")
)

private fun saveAcademicGradesLocal(context: Context, account: String, report: AcademicGradeReport) {
    val arr = org.json.JSONArray()
    report.grades.forEach { arr.put(academicGradeToJson(it)) }
    val obj = org.json.JSONObject().apply {
        put("grades", arr)
        put("gradePointAverage", report.gradePointAverage)
        put("totalCredits", report.totalCredits)
    }
    LocalStore.save(context, "academic_grades_${account}.json", obj.toString())
}

private fun loadAcademicGradesLocal(context: Context, account: String): AcademicGradeReport? {
    val raw = LocalStore.load(context, "academic_grades_${account}.json") ?: return null
    return runCatching {
        val obj = org.json.JSONObject(raw)
        val arr = obj.optJSONArray("grades") ?: org.json.JSONArray()
        val grades = (0 until arr.length()).map { academicGradeFromJson(arr.getJSONObject(it)) }
        AcademicGradeReport(
            grades = grades,
            gradePointAverage = obj.optString("gradePointAverage"),
            totalCredits = obj.optString("totalCredits")
        )
    }.getOrNull()
}

private fun saveAcademicExamsLocal(context: Context, account: String, list: List<ExamItemUi>) {
    val arr = org.json.JSONArray()
    list.forEach { e ->
        arr.put(org.json.JSONObject().apply {
            put("courseName", e.courseName); put("examTime", e.examTime); put("location", e.location)
            put("seatNumber", e.seatNumber); put("examName", e.examName); put("teacher", e.teacher)
        })
    }
    LocalStore.save(context, "academic_exams_${account}.json", arr.toString())
}

private fun loadAcademicExamsLocal(context: Context, account: String): List<ExamItemUi>? {
    val raw = LocalStore.load(context, "academic_exams_${account}.json") ?: return null
    return runCatching {
        val arr = org.json.JSONArray(raw)
        (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            ExamItemUi(
                courseName = o.optString("courseName"), examTime = o.optString("examTime"),
                location = o.optString("location"), seatNumber = o.optString("seatNumber"),
                examName = o.optString("examName"), teacher = o.optString("teacher")
            )
        }
    }.getOrNull()
}

private fun exportAcademicGrades(context: Context, grades: List<GradeItemUi>) {
    try {
        fun cell(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
        val csv = buildString {
            append('\uFEFF')
            appendLine("学年,学期,课程名称,课程代码,开课学院,学分,成绩,绩点,成绩说明")
            grades.forEach { item ->
                val year = item.year.toIntOrNull()?.let { "$it-${it + 1}" }.orEmpty()
                appendLine(listOf(year, item.term, item.courseName, item.courseCode, item.college,
                    item.credits, item.grade, item.gpa, item.detail).joinToString(",", transform = ::cell))
            }
        }
        val directory = File(context.externalCacheDir, "exports").apply { mkdirs() }
        val file = File(directory, "成绩单_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())}.csv")
        file.writeText(csv, Charsets.UTF_8)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"; putExtra(Intent.EXTRA_STREAM, uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "导出成绩单"))
    } catch (e: Exception) { GlassToaster.show("导出失败：${e.message}") }
}
