package com.aharou.feature.agent.presentation.component

import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Radius
import com.aharou.core.theme.Spacing
import com.aharou.feature.onboarding.domain.OnboardingStep
import com.aharou.feature.onboarding.presentation.onboardingTarget
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Archive
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Eye
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.Globe
import compose.icons.feathericons.HardDrive
import compose.icons.feathericons.Map
import compose.icons.feathericons.Menu
import compose.icons.feathericons.Terminal

private const val MAX_OFFSET_FRACTION = 0.13f

@Composable
internal fun ChatHeader(
    inputTokens: Int,
    outputTokens: Int,
    /** 当前会话 id：定时任务胶囊据此判断本会话是不是某个任务的目标。 */
    sessionId: String? = null,
    /** 从会话详情页顶部返回到会话列表页；仅在小屏入口场景下传非空。 */
    onBackToSessions: (() -> Unit)? = null,
    onOpenSidebar: (() -> Unit)? = null,
    onNavigateToTerminal: () -> Unit,
    onNavigateToGit: () -> Unit,
    onNavigateToBrowser: () -> Unit = {},
    onNavigateToSandbox: () -> Unit = {},
    onNavigateToShared: () -> Unit = {},
    onSessionDiagnostics: () -> Unit = {},
    terminalActive: Boolean = false,
    gitActive: Boolean = false,
    browserActive: Boolean = false
) {
    // 顶栏工具收纳：Git / 终端 / 浏览器 收进一个按钮，展开时在原位覆盖成那三个入口，
    // 替出来的格子给智能托管。展开态只改这一段，不弹浮层也不撑开新行。
    var toolsExpanded by remember { mutableStateOf(false) }
    Surface(
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onOpenSidebar != null) {
                    IconButton(onClick = onOpenSidebar, modifier = Modifier.size(48.dp).testTag("chat_open_sidebar")) {
                        Icon(FeatherIcons.Menu, contentDescription = stringResource(R.string.primary_navigation_open),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else if (onBackToSessions != null) {
                    IconButton(onClick = onBackToSessions, modifier = Modifier.size(48.dp)) {
                        Icon(FeatherIcons.ChevronLeft,
                            contentDescription = stringResource(R.string.chat_back_to_session_list),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    Spacer(modifier = Modifier.width(Spacing.sm))
                }
                Spacer(modifier = Modifier.weight(1f))
                IconButton(onClick = onSessionDiagnostics, modifier = Modifier.size(48.dp)) {
                    Icon(FeatherIcons.Map, contentDescription = stringResource(R.string.session_diagnostics_title),
                        tint = MaterialTheme.colorScheme.primary)
                }

                if (toolsExpanded) {
                    // 展开态：只有工具三入口 + 收起，其余一律让位
                    WorkbenchIconButton(
                        icon = FeatherIcons.GitBranch,
                        contentDescription = stringResource(R.string.chat_open_git),
                        active = gitActive,
                        onClick = onNavigateToGit
                    )
                    WorkbenchIconButton(
                        icon = FeatherIcons.Terminal,
                        contentDescription = stringResource(R.string.chat_open_terminal),
                        active = terminalActive,
                        onClick = onNavigateToTerminal
                    )
                    WorkbenchIconButton(
                        icon = FeatherIcons.Globe,
                        contentDescription = stringResource(R.string.chat_open_browser),
                        active = browserActive,
                        onClick = onNavigateToBrowser
                    )
                    IconButton(onClick = { toolsExpanded = false }) {
                        Icon(
                            FeatherIcons.ChevronRight,
                            contentDescription = stringResource(R.string.chat_tools_collapse),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                } else {
                    // 智能托管常驻顶栏：AI 空闲时自动判断任务是否完成并续写下一步
                    sessionId?.takeIf { it.isNotBlank() }?.let { StewardEntryButton(sessionId = it) }
                    WorkbenchIconButton(
                        icon = FeatherIcons.Folder,
                        contentDescription = stringResource(R.string.chat_open_sandbox),
                        active = false,
                        onClick = onNavigateToSandbox
                    )
                    WorkbenchIconButton(
                        icon = FeatherIcons.HardDrive,
                        contentDescription = stringResource(R.string.chat_open_shared),
                        active = false,
                        onClick = onNavigateToShared
                    )
                    IconButton(onClick = { toolsExpanded = true }) {
                        Icon(
                            FeatherIcons.Archive,
                            contentDescription = stringResource(R.string.chat_tools_expand),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            // 本地容器会话没有连接状态，胶囊不能挂在上面那个远程分支里。
            ScheduledTaskPill(sessionId = sessionId)
        }
    }
}

/** 顶栏工作台入口按钮：大屏右栏开着对应内容时高亮，否则看不出点一下是开还是关。 */
@Composable
private fun WorkbenchIconButton(
    icon: ImageVector,
    contentDescription: String,
    active: Boolean,
    onClick: () -> Unit
) {
    IconButton(onClick = onClick) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .then(
                    if (active) {
                        Modifier
                            .clip(RoundedCornerShape(Radius.sm))
                            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                    } else {
                        Modifier
                    }
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                icon,
                contentDescription = contentDescription,
                tint = if (active) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
        }
    }
}


@Composable
internal fun TokenStats(inputTokens: Int, outputTokens: Int) {
    val inStr = formatTokenCount(inputTokens.toLong())
    val outStr = formatTokenCount(outputTokens.toLong())
    Text(
        text = "↑$inStr ↓$outStr",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}


@Composable
internal fun WelcomeState(bottomReserve: Dp, modifier: Modifier = Modifier) {
    BoxWithConstraints(
        modifier = modifier.padding(Spacing.xl),
        contentAlignment = Alignment.Center
    ) {
        val targetOffset = minOf(-(maxHeight * MAX_OFFSET_FRACTION), -(bottomReserve / 2))
        val animatedOffset by animateDpAsState(
            targetValue = targetOffset,
            animationSpec = if (Build.VERSION.SDK_INT >= 30) snap() else tween(durationMillis = 220),
            label = "welcome-offset"
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.offset(y = animatedOffset)
        ) {
            Text(
                text = stringResource(R.string.chat_placeholder),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.chat_input_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
