package com.buct.course

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.outlined.AccountBalanceWallet
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Login
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.ReceiptLong
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.buct.course.manager.AppThemeCoordinator
import com.buct.course.manager.UserManager
import com.buct.course.ui.screen.GlassFilterChip
import com.buct.course.ui.system.GlassLoadingIndicator
import com.buct.course.ui.system.GlassPageScaffold
import com.buct.course.ui.system.GlassTextField
import com.buct.course.ui.system.GlassToaster
import com.buct.course.ui.system.GlassWindowHost
import com.buct.course.ui.system.SystemCompactSegmentedControl
import com.buct.course.ui.system.SystemDialog
import com.buct.course.ui.system.SystemDivider
import com.buct.course.ui.system.SystemEmptyState
import com.buct.course.ui.system.SystemIconButton
import com.buct.course.ui.system.SystemPrimaryButton
import com.buct.course.ui.system.SystemSecondaryButton
import com.buct.course.ui.system.glassBorderColor
import com.buct.course.ui.system.glassSurfaceColor
import com.buct.course.ui.theme.CourseSelectorTheme
import com.buct.one.data.model.FinanceFeeRecord
import com.buct.one.data.model.FinancePayoutRecord
import com.buct.one.data.model.FinanceSnapshot
import com.buct.one.data.model.FinanceSummaryStats
import com.buct.one.data.model.RefreshState
import com.buct.one.data.model.computeFinanceSummary
import com.buct.one.data.model.formatFinanceFen
import com.buct.one.data.model.formatFinanceRecordTime
import com.buct.one.data.sync.FinanceSyncService
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 北化财务系统（cwmh.buct.edu.cn / cwcx.buct.edu.cn）独立 Activity。
 *
 * 支持跨 Activity 系统级预测性返回手势；复用 sidportal 统一身份认证，校内直连、校外自动走 WebVPN，
 * 严格按财务系统真实返回的发放项目（ffxmmc）与学费项目（sfxmmc）进行动态聚合、筛选与展示。
 */
class FinanceActivity : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppThemeCoordinator.wrapContext(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        UserManager.getInstance().init(this)
        val initialTab = intent.getIntExtra(EXTRA_INITIAL_TAB, 0).coerceIn(0, 1)

        setContent {
            CourseSelectorTheme {
                GlassWindowHost {
                    FinanceScreen(
                        initialTab = initialTab,
                        onBack = { finish() }
                    )
                }
            }
        }
    }

    companion object {
        private const val EXTRA_INITIAL_TAB = "extra_initial_tab"

        fun launch(context: Context, initialTab: Int = 0) {
            context.startActivity(
                Intent(context, FinanceActivity::class.java).apply {
                    putExtra(EXTRA_INITIAL_TAB, initialTab)
                }
            )
        }
    }
}

@Composable
private fun FinanceScreen(
    initialTab: Int,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val service = remember(context) { FinanceSyncService.getInstance(context) }

    val slice by service.financeState.collectAsState()
    val syncing by service.syncing.collectAsState()

    var selectedTab by rememberSaveable { mutableIntStateOf(initialTab) } // 0=发放流水 1=学费缴纳
    var selectedItemName by rememberSaveable { mutableStateOf("") } // ""=全部真实项目
    var selectedYear by rememberSaveable { mutableIntStateOf(0) } // 0=全部年份
    var expandedRecordId by remember { mutableStateOf<String?>(null) }
    var showLoginDialog by rememberSaveable { mutableStateOf(false) }

    val webVpnAuthLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            scope.launch {
                service.refresh(userInitiated = true)
            }
        }
    }

    fun launchWebVpnAuth() {
        webVpnAuthLauncher.launch(
            Intent(context, LoginActivity::class.java).apply {
                putExtra(LoginActivity.EXTRA_WEBVPN_AUTH_MODE, true)
                putExtra(LoginActivity.EXTRA_RETURN_TO_CALLER, true)
            }
        )
    }

    LaunchedEffect(Unit) {
        if ((slice.provenance.refreshState == RefreshState.NEVER ||
                slice.provenance.refreshState == RefreshState.FAILED_FALLBACK ||
                !slice.lastError.isNullOrBlank() ||
                service.needsParserUpgrade()) && service.canAutoSync()
        ) {
            service.refresh(userInitiated = false)
        }
    }

    val snapshot = slice.data
    val timeFmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.CHINA) }
    val subtitle = when {
        syncing -> "正在同步财务系统数据…"
        slice.provenance.refreshState == RefreshState.NEVER -> "发放流水 · 奖助补贴 · 学费缴纳"
        slice.provenance.refreshState == RefreshState.FAILED_FALLBACK ->
            "刷新失败，展示历史快照 · ${timeFmt.format(Date(slice.provenance.capturedAt))}"
        slice.provenance.refreshState == RefreshState.EMPTY_CONFIRMED ->
            "已同步（暂无记录） · ${timeFmt.format(Date(slice.provenance.capturedAt))}"
        else -> "更新于 ${timeFmt.format(Date(slice.provenance.capturedAt))}"
    }

    val years = remember(snapshot) {
        snapshot?.payouts
            ?.map { it.year }
            ?.filter { it > 1900 }
            ?.distinct()
            ?.sortedDescending()
            .orEmpty()
    }
    val activeYearFilter = selectedYear.takeIf { it > 0 && it in years }

    val summary = remember(snapshot, activeYearFilter) {
        snapshot?.let { computeFinanceSummary(it, yearFilter = activeYearFilter) }
    }

    val yearScopedPayouts = remember(snapshot, activeYearFilter) {
        snapshot?.payouts.orEmpty().filter { rec ->
            activeYearFilter == null || rec.year == activeYearFilter
        }
    }
    val itemGroups = summary?.itemGroups.orEmpty()
    val activeItemFilter = selectedItemName.takeIf { sel ->
        sel.isNotBlank() && itemGroups.any { it.itemName == sel }
    }
    val filteredPayouts = remember(yearScopedPayouts, activeItemFilter) {
        if (activeItemFilter == null) yearScopedPayouts
        else yearScopedPayouts.filter { it.itemName == activeItemFilter }
    }
    val filteredTotalFen = remember(filteredPayouts) {
        filteredPayouts.sumOf { it.netAmountFen }
    }

    fun triggerRefresh() {
        scope.launch {
            service.refresh(userInitiated = true)
                .onSuccess { GlassToaster.show("财务数据已同步") }
                .onFailure { err -> GlassToaster.show(err.message ?: "财务同步失败") }
        }
    }

    GlassPageScaffold(
        title = "财务与奖助",
        subtitle = subtitle,
        onBack = onBack,
        actions = {
            if (syncing) {
                GlassLoadingIndicator(size = 22.dp)
            } else {
                SystemIconButton(
                    icon = Icons.Outlined.Refresh,
                    contentDescription = "刷新财务数据",
                    tint = MaterialTheme.colorScheme.primary,
                    onClick = {
                        if (service.canAutoSync()) {
                            triggerRefresh()
                        } else {
                            showLoginDialog = true
                        }
                    }
                )
            }
        }
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp,
                end = 16.dp,
                top = padding.calculateTopPadding() + 8.dp,
                bottom = padding.calculateBottomPadding() + 28.dp
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (!slice.lastError.isNullOrBlank()) {
                item {
                    FinanceErrorBanner(
                        error = slice.lastError.orEmpty(),
                        hasSnapshot = snapshot != null,
                        syncing = syncing,
                        onWebVpnAuth = ::launchWebVpnAuth,
                        onSsoLogin = { showLoginDialog = true }
                    )
                }
            }

            if (snapshot == null) {
                item {
                    SystemEmptyState(
                        title = "尚未同步财务数据",
                        message = "免密复用统一身份认证，校内直连、校外自动走 WebVPN，可查询各项奖助与补贴发放流水及学费缴纳记录。",
                        icon = Icons.Outlined.AccountBalanceWallet,
                        action = {
                            Column(
                                modifier = Modifier.fillMaxWidth(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                SystemPrimaryButton(
                                    text = if (syncing) "同步中…" else "同步财务数据",
                                    onClick = {
                                        if (service.canAutoSync()) triggerRefresh() else showLoginDialog = true
                                    },
                                    enabled = !syncing,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                SystemSecondaryButton(
                                    text = "使用学号密码登录统一认证",
                                    onClick = { showLoginDialog = true },
                                    enabled = !syncing,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    )
                }
            } else {
                if (summary != null) {
                    item {
                        FinanceSummaryHeroCard(
                            snapshot = snapshot,
                            summary = summary,
                            activeYear = activeYearFilter,
                            onSelectItemName = { itemName ->
                                selectedTab = 0
                                selectedItemName = itemName.orEmpty()
                            },
                            onOpenFeesTab = { selectedTab = 1 }
                        )
                    }
                }

                item {
                    SystemCompactSegmentedControl(
                        options = listOf(
                            "发放流水 (${snapshot.payouts.size})",
                            "学费缴纳 (${snapshot.fees.size})"
                        ),
                        selectedIndex = selectedTab,
                        onSelect = { selectedTab = it },
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                if (selectedTab == 0) {
                    if (itemGroups.size > 1 || years.size > 1) {
                        item {
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                if (itemGroups.size > 1) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        GlassFilterChip(
                                            label = "全部 (${yearScopedPayouts.size})",
                                            selected = activeItemFilter == null,
                                            onClick = { selectedItemName = "" }
                                        )
                                        itemGroups.forEach { group ->
                                            GlassFilterChip(
                                                label = "${group.itemName} (${group.count})",
                                                selected = activeItemFilter == group.itemName,
                                                onClick = { selectedItemName = group.itemName }
                                            )
                                        }
                                    }
                                }
                                if (years.size > 1) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        GlassFilterChip(
                                            label = "全部年份",
                                            selected = activeYearFilter == null,
                                            onClick = { selectedYear = 0 }
                                        )
                                        years.forEach { year ->
                                            GlassFilterChip(
                                                label = "${year}年",
                                                selected = activeYearFilter == year,
                                                onClick = { selectedYear = year }
                                            )
                                        }
                                    }
                                }
                                if ((activeItemFilter != null || activeYearFilter != null) && filteredPayouts.isNotEmpty()) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 4.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "当前筛选：${filteredPayouts.size} 笔",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = "实发小计 ¥ ${formatFinanceFen(filteredTotalFen)}",
                                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                            color = MaterialTheme.colorScheme.primary
                                        )
                                    }
                                }
                            }
                        }
                    }

                    if (filteredPayouts.isEmpty()) {
                        item {
                            FinanceHintCard(
                                text = if (snapshot.payouts.isEmpty()) {
                                    "财务系统当前未返回发放流水记录。"
                                } else {
                                    "当前筛选条件下暂无发放流水，切换项目或年份查看全部记录。"
                                }
                            )
                        }
                    } else {
                        itemsIndexed(
                            items = filteredPayouts,
                            key = { index, rec -> "$index|${rec.id}" }
                        ) { _, record ->
                            FinancePayoutRow(
                                record = record,
                                expanded = expandedRecordId == record.id,
                                onToggleExpand = {
                                    expandedRecordId = if (expandedRecordId == record.id) null else record.id
                                }
                            )
                        }
                        if (snapshot.payoutTruncated) {
                            item {
                                FinanceHintCard(
                                    text = "财务流水总数 ${snapshot.payoutTotalCount} 条，当前展示最新 ${snapshot.payouts.size} 条。"
                                )
                            }
                        }
                    }
                } else {
                    if (snapshot.fees.isEmpty()) {
                        item {
                            FinanceHintCard(text = "财务系统当前未返回学费/住宿费缴纳记录。")
                        }
                    } else {
                        itemsIndexed(
                            items = snapshot.fees,
                            key = { index, fee -> "$index|${fee.periodName}|${fee.itemName}|${fee.shouldPayFen}|${fee.paidFen}" }
                        ) { _, fee ->
                            FinanceFeeRow(fee = fee)
                        }
                    }
                }
            }
        }
    }

    if (showLoginDialog) {
        FinanceSidLoginDialog(
            syncing = syncing,
            onDismiss = { showLoginDialog = false },
            onSubmit = { username, passwordChars ->
                scope.launch {
                    service.loginAndSync(username, passwordChars)
                        .onSuccess {
                            showLoginDialog = false
                            GlassToaster.show("财务数据已同步")
                        }
                        .onFailure { err ->
                            GlassToaster.show(err.message ?: "登录失败")
                        }
                }
            }
        )
    }
}

@Composable
private fun FinanceErrorBanner(
    error: String,
    hasSnapshot: Boolean,
    syncing: Boolean,
    onWebVpnAuth: () -> Unit,
    onSsoLogin: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val isWebVpn = error.contains("WebVPN", ignoreCase = true)
    val isAuth = error.contains("登录") || error.contains("过期") || error.contains("认证") || error.contains("会话")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(MaterialTheme.colorScheme.error.copy(alpha = 0.10f))
            .border(0.6.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.35f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = Icons.Outlined.WarningAmber,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = error,
                    style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                    color = MaterialTheme.colorScheme.error
                )
                if (hasSnapshot) {
                    Text(
                        text = "已保留最近一次成功同步的财务快照，旧数据不受影响",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        when {
            isWebVpn -> {
                SystemSecondaryButton(
                    text = "前往 WebVPN 认证",
                    onClick = onWebVpnAuth,
                    enabled = !syncing,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            isAuth -> {
                SystemSecondaryButton(
                    text = "重新登录统一身份认证",
                    onClick = onSsoLogin,
                    enabled = !syncing,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

private data class HeroMetricSpec(
    val label: String,
    val value: String,
    val color: Color,
    val onClick: () -> Unit
)

@Composable
private fun FinanceSummaryHeroCard(
    snapshot: FinanceSnapshot,
    summary: FinanceSummaryStats,
    activeYear: Int?,
    onSelectItemName: (String?) -> Unit,
    onOpenFeesTab: () -> Unit
) {
    val shape = RoundedCornerShape(22.dp)
    val green = Color(0xFF34C759)
    val amber = Color(0xFFFF9500)
    val periodLabel = activeYear?.let { "${it}年实发合计 (${summary.totalCount}笔)" }
        ?: "累计实发合计 (${summary.totalCount}笔)"
    val feeStatusText = if (summary.unpaidFeeFen > 0L) "待缴 ¥${formatFinanceFen(summary.unpaidFeeFen)}" else "无欠费"
    val feeStatusColor = if (summary.unpaidFeeFen > 0L) amber else green

    // 严格按后端真实返回的发放项目（ffxmmc）汇总前 3 项 + 1 格学费状态，零主观猜测分类
    val topGroups = summary.itemGroups.take(3)
    val metricCells = buildList {
        topGroups.forEachIndexed { idx, group ->
            add(
                HeroMetricSpec(
                    label = "${group.itemName} (${group.count}笔)",
                    value = "¥ ${formatFinanceFen(group.totalNetFen)}",
                    color = when (idx) {
                        0 -> green
                        1 -> MaterialTheme.colorScheme.primary
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    onClick = { onSelectItemName(group.itemName) }
                )
            )
        }
        add(
            HeroMetricSpec(
                label = if (summary.unpaidFeeFen > 0L) "待缴学费 (${summary.unpaidFeeCount}项)" else "已缴学费合计",
                value = if (summary.unpaidFeeFen > 0L) {
                    "¥ ${formatFinanceFen(summary.unpaidFeeFen)}"
                } else {
                    "¥ ${formatFinanceFen(summary.totalPaidFeeFen)}"
                },
                color = if (summary.unpaidFeeFen > 0L) amber else MaterialTheme.colorScheme.onSurface,
                onClick = onOpenFeesTab
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glassSurfaceColor())
            .border(0.6.dp, glassBorderColor(), shape)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.weight(1f)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Outlined.AccountBalanceWallet,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary
                    )
                }
                Column {
                    Text(
                        text = periodLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "¥ ${formatFinanceFen(summary.totalNetFen)}",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(feeStatusColor.copy(alpha = 0.15f))
                    .clickable(onClick = onOpenFeesTab)
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = feeStatusText,
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = feeStatusColor
                )
            }
        }

        metricCells.chunked(2).forEach { rowCells ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                rowCells.forEach { cell ->
                    FinanceMetricCell(
                        label = cell.label,
                        value = cell.value,
                        valueColor = cell.color,
                        onClick = cell.onClick,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        val profile = snapshot.profile
        val metaParts = buildList {
            if (profile.department.isNotBlank()) add(profile.department)
            if (profile.className.isNotBlank()) add(profile.className)
            if (profile.studentStatus.isNotBlank()) add(profile.studentStatus)
            if (profile.maskedBankAccount.isNotBlank()) add("收款卡 ${profile.maskedBankAccount}")
        }
        if (metaParts.isNotEmpty()) {
            Text(
                text = metaParts.joinToString(" · "),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun FinanceMetricCell(
    label: String,
    value: String,
    valueColor: Color,
    onClick: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun FinancePayoutRow(
    record: FinancePayoutRecord,
    expanded: Boolean,
    onToggleExpand: () -> Unit
) {
    val shape = RoundedCornerShape(16.dp)
    val amountColor = if (record.netAmountFen >= 0L) Color(0xFF34C759) else MaterialTheme.colorScheme.error
    val timeLabel = formatFinanceRecordTime(record.year, record.month, record.recordDate)
    val subLine = buildList {
        add(timeLabel)
        if (record.departmentName.isNotBlank()) add(record.departmentName)
        else if (record.summaryText.isNotBlank()) add(record.summaryText)
    }.joinToString(" · ")

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glassSurfaceColor())
            .border(0.5.dp, glassBorderColor(), shape)
            .clickable(onClick = onToggleExpand)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.ReceiptLong,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = record.itemName,
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = subLine,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "${if (record.netAmountFen >= 0L) "+" else ""}¥ ${formatFinanceFen(record.netAmountFen)}",
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                    color = amountColor,
                    maxLines = 1
                )
                Icon(
                    imageVector = if (expanded) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        AnimatedVisibility(visible = expanded) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                SystemDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "应发 ¥${formatFinanceFen(record.grossAmountFen)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "扣税 ¥${formatFinanceFen(record.taxFen)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = "实发 ¥${formatFinanceFen(record.netAmountFen)}",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
                if (record.summaryText.isNotBlank()) {
                    Text(
                        text = "摘要：${record.summaryText}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (record.projectName.isNotBlank()) {
                    Text(
                        text = "经费项目：${record.projectName}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                val extraParts = buildList {
                    if (record.departmentName.isNotBlank()) add("部门：${record.departmentName}")
                    if (record.voucherDate.isNotBlank() && record.voucherDate != record.recordDate) {
                        add("凭证日期：${record.voucherDate}")
                    }
                    if (record.serialNo.isNotBlank()) add("流水号：${record.serialNo}")
                    if (record.maskedBankAccount.isNotBlank()) add("入账卡：${record.maskedBankAccount}")
                    if (record.remark.isNotBlank()) add("备注：${record.remark}")
                }
                if (extraParts.isNotEmpty()) {
                    Text(
                        text = extraParts.joinToString(" · "),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun FinanceFeeRow(fee: FinanceFeeRecord) {
    val shape = RoundedCornerShape(16.dp)
    val isUnpaid = fee.unpaidFen > 0L
    val statusColor = if (isUnpaid) Color(0xFFFF9500) else Color(0xFF34C759)
    val statusLabel = if (isUnpaid) "待缴 ¥${formatFinanceFen(fee.unpaidFen)}" else "已缴清"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glassSurfaceColor())
            .border(0.5.dp, glassBorderColor(), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = fee.itemName,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = fee.periodName,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1
                )
            }
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(statusColor.copy(alpha = 0.14f))
                    .padding(horizontal = 10.dp, vertical = 4.dp)
            ) {
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = statusColor
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "应缴 ¥${formatFinanceFen(fee.shouldPayFen)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "实缴 ¥${formatFinanceFen(fee.paidFen)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (fee.waivedFen > 0L) {
                Text(
                    text = "减免 ¥${formatFinanceFen(fee.waivedFen)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            if (fee.refundFen > 0L) {
                Text(
                    text = "退费 ¥${formatFinanceFen(fee.refundFen)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF34C759)
                )
            }
        }
    }
}

@Composable
private fun FinanceHintCard(text: String) {
    val shape = RoundedCornerShape(16.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(glassSurfaceColor())
            .border(0.5.dp, glassBorderColor(), shape)
            .padding(16.dp)
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun FinanceSidLoginDialog(
    syncing: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (username: String, passwordChars: CharArray) -> Unit
) {
    val context = LocalContext.current
    val userManager = remember { UserManager.getInstance().apply { init(context) } }
    var username by remember { mutableStateOf(userManager.username.ifBlank { userManager.studentId.orEmpty() }) }
    var password by remember { mutableStateOf("") }

    fun submit() {
        if (syncing || username.isBlank() || password.isEmpty()) return
        val chars = password.toCharArray()
        password = ""
        onSubmit(username.trim(), chars)
    }

    SystemDialog(
        onDismissRequest = { if (!syncing) onDismiss() },
        title = {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Login,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "统一身份认证登录",
                    style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold)
                )
            }
        },
        confirmButton = {
            SystemPrimaryButton(
                text = if (syncing) "登录中…" else "登录并同步",
                enabled = !syncing && username.isNotBlank() && password.isNotEmpty(),
                onClick = ::submit,
                modifier = Modifier.fillMaxWidth()
            )
        },
        dismissButton = {
            SystemSecondaryButton(
                text = "取消",
                enabled = !syncing,
                onClick = onDismiss,
                modifier = Modifier.fillMaxWidth()
            )
        }
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                text = "登录 sidportal.buct.edu.cn 以换取财务系统一次性查询凭据（仅用于本次换票，学号密码不落盘）。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            GlassTextField(
                value = username,
                onValueChange = { username = it },
                placeholder = "请输入学号",
                leadingIcon = Icons.Outlined.Person,
                singleLine = true,
                enabled = !syncing,
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Ascii,
                    imeAction = ImeAction.Next
                ),
                modifier = Modifier.fillMaxWidth()
            )
            GlassTextField(
                value = password,
                onValueChange = { password = it },
                placeholder = "请输入统一身份认证密码",
                leadingIcon = Icons.Outlined.Lock,
                singleLine = true,
                enabled = !syncing,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done
                ),
                keyboardActions = KeyboardActions(onDone = { submit() }),
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}
