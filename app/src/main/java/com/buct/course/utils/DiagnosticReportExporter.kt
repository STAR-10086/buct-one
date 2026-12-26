package com.buct.course.utils

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.content.FileProvider
import com.buct.course.BuildConfig
import com.buct.course.analytics.UmamiTracker
import com.buct.course.manager.SyncSettings
import com.buct.course.manager.UserManager
import com.buct.one.data.model.DomainSlice
import com.buct.one.data.session.DiagnosticLog
import com.buct.one.data.store.CampusNetStore
import com.buct.one.data.store.CardStore
import com.buct.one.data.store.ElectricityStore
import com.buct.one.data.store.FinanceStore
import com.buct.one.data.store.JwNoticeStore
import com.buct.one.data.store.MailStore
import com.buct.one.data.store.PortalStore
import com.buct.one.data.store.ScsStore
import com.buct.one.data.store.SjcxStore
import com.buct.one.data.store.TheolStore
import com.buct.one.data.store.TyglStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 隐私安全的诊断报告导出器。
 *
 * 报告仅包含版本/设备环境、网络与会话摘要（不含学号/姓名/密码/Cookie）、
 * 各模块存储的元数据（refreshState/capturedAt/parserVersion/完整性与脱敏 lastError）
 * 以及最近脱敏诊断事件；绝不导出任何业务数据正文。
 */
object DiagnosticReportExporter {

    private const val REPORT_PREFIX = "buct_one_diagnostic_"
    private const val MAX_REPORT_FILES = 5

    private fun attachDiagnosticLogFile(context: Context) {
        val app = context.applicationContext
        runCatching {
            DiagnosticLog.attachLogFile(File(app.filesDir, "diagnostics/events.log"))
        }
    }

    fun buildReport(context: Context): String {
        val app = context.applicationContext
        attachDiagnosticLogFile(app)
        val now = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val user = UserManager.getInstance().apply { init(app) }
        val sessionState = runCatching { user.sessionState.state.value }.getOrNull()
        val school = user.currentSchool

        val sb = StringBuilder()
        sb.appendLine("===== BUCT One 诊断报告 =====")
        sb.appendLine("生成时间: $now")
        sb.appendLine("应用版本: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        sb.appendLine("应用包名: ${app.packageName}")
        sb.appendLine("系统版本: Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
        sb.appendLine("设备: ${Build.BRAND} / ${Build.MODEL}")
        sb.appendLine()

        sb.appendLine("[网络与会话]")
        sb.appendLine("当前网络: ${describeNetwork(app)}")
        sb.appendLine("在线同步: ${SyncSettings.enabled(app)}")
        sb.appendLine("匿名使用统计: ${UmamiTracker.isEnabled(app)}")
        sb.appendLine("演示模式: ${user.isDemoMode}")
        sb.appendLine("登录模式: ${user.loginMode.ifBlank { "unknown" }}")
        val hasSavedPassword = !user.accountPassword.isNullOrEmpty()
        sb.appendLine("已保存密码: $hasSavedPassword")
        sb.appendLine("会话已过期: ${sessionState?.expired ?: false}")
        sb.appendLine("会话代数: ${sessionState?.token?.generation ?: 0L}")
        sb.appendLine("当前学校: ${school?.name?.let { DiagnosticLog.redact(it) } ?: "未选择"}")
        val baseDomain = school?.baseUrl
        sb.appendLine("基础域名: ${if (baseDomain.isNullOrBlank()) "-" else DiagnosticLog.redactUrl(baseDomain)}")
        sb.appendLine()

        sb.appendLine("[模块存储状态]")
        val accountKey = user.currentAccountStorageKey.ifBlank { "default" }
        appendSlice(sb, "北化在线作业") { TheolStore(app, accountKey).readTheol(0) }
        appendSlice(sb, "校园卡") { CardStore(app, accountKey).read(0) }
        appendSlice(sb, "财务") { FinanceStore(app, accountKey).read(0) }
        appendSlice(sb, "宿舍电费") { ElectricityStore(app, accountKey).read(0) }
        appendSlice(sb, "校园网") { CampusNetStore(app, accountKey).read(0) }
        appendSlice(sb, "校园邮箱") { MailStore(app).read(0) }
        appendSlice(sb, "第二课堂") { ScsStore(app).read(0) }
        appendSlice(sb, "门户校历") { PortalStore(app).read(0) }
        appendSlice(sb, "门户图书馆") { PortalStore(app).readLibrary(0) }
        appendSlice(sb, "门户资讯") { PortalStore(app).readNews(0) }
        appendSlice(sb, "教务消息") { JwNoticeStore(app).read(0) }
        appendSlice(sb, "体测") { TyglStore(app).read(0) }
        appendSlice(sb, "实践教学") { SjcxStore(app).read(0) }
        sb.appendLine()

        sb.appendLine("[最近诊断事件]")
        val timeline = runCatching { DiagnosticLog.snapshotText() }.getOrDefault("")
        sb.appendLine(if (timeline.isBlank()) "(暂无诊断事件)" else timeline)
        sb.appendLine()

        sb.appendLine("[隐私说明]")
        sb.appendLine("本报告已脱敏：不包含学号、姓名、密码、Cookie/Token，也不包含成绩、课表、余额、邮箱正文等业务数据；仅保留域名、HTTP 状态码、跳转路径（不含敏感查询值）、异常类名与耗时等排查信息。")
        return sb.toString()
    }

    private fun describeNetwork(context: Context): String = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching "Unknown"
        val network = cm.activeNetwork ?: return@runCatching "Offline"
        val caps = cm.getNetworkCapabilities(network) ?: return@runCatching "Offline"
        val transports = mutableListOf<String>()
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) transports.add("Wi-Fi")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) transports.add("Cellular")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) transports.add("Ethernet")
        if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) transports.add("VPN")
        if (transports.isEmpty()) "Offline" else transports.joinToString(" / ")
    }.getOrDefault("Unknown")

    private fun appendSlice(sb: StringBuilder, label: String, provider: () -> DomainSlice<*>) {
        val line = runCatching {
            val slice = provider()
            val provenance = slice.provenance
            val captured = if (provenance.capturedAt <= 0L) {
                "NEVER"
            } else {
                SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(provenance.capturedAt))
            }
            val completeText = if (provenance.complete) {
                "完整=true"
            } else {
                "完整=false，原因=${DiagnosticLog.redact(provenance.incompleteReason.orEmpty().ifBlank { "未说明" })}"
            }
            val error = slice.lastError?.takeIf { it.isNotBlank() }?.let { DiagnosticLog.redact(it) }
            buildString {
                append("- $label: 状态=${provenance.refreshState.name}")
                append(" 捕获时间=$captured")
                append(" parserVersion=${provenance.parserVersion}")
                append(" $completeText")
                if (error != null) append(" 最近错误=$error")
            }
        }.getOrElse { error ->
            "- $label: 读取失败 ${DiagnosticLog.formatThrowable(error)}"
        }
        sb.appendLine(line)
    }

    fun exportToFile(context: Context): File {
        val app = context.applicationContext
        attachDiagnosticLogFile(app)
        val report = buildReport(app)
        val dir = File(app.cacheDir, "exports").apply {
            if (!exists()) mkdirs()
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val file = File(dir, "${REPORT_PREFIX}${stamp}.txt")
        file.writeText(report, Charsets.UTF_8)
        pruneOldReports(dir)
        return file
    }

    private fun pruneOldReports(dir: File) {
        runCatching {
            val reports = dir.listFiles { f ->
                f.isFile && f.name.startsWith(REPORT_PREFIX) && f.name.endsWith(".txt")
            }?.sortedWith(
                compareByDescending<File> { it.lastModified() }.thenByDescending { it.name }
            ) ?: return
            reports.drop(MAX_REPORT_FILES).forEach { it.delete() }
        }
    }

    fun shareReportFile(context: Context, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "BUCT One 诊断报告")
            clipData = ClipData.newRawUri("BUCT One 诊断报告", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "分享诊断报告").apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
    }

    fun copyToClipboard(context: Context, report: String) {
        val manager = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        manager.setPrimaryClip(ClipData.newPlainText("BUCT One 诊断报告", report))
    }
}
