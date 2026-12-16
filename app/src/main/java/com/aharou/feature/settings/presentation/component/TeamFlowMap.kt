package com.aharou.feature.settings.presentation.component

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ScrollAxisRange
import androidx.compose.ui.semantics.horizontalScrollAxisRange
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.verticalScrollAxisRange
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.aharou.R
import com.aharou.core.theme.Spacing
import com.aharou.feature.agent.domain.subagent.AgentTeamStageForm
import com.aharou.feature.agent.domain.subagent.TeamFlowNode
import com.aharou.feature.agent.domain.subagent.TeamRoute
import com.aharou.feature.agent.domain.subagent.TeamRouteAction

private const val MAP_COLUMN_PITCH_DP = 240
private const val MAP_ROW_PITCH_DP = 160
private const val MAP_WIDTH_PADDING_DP = 96
private const val MAP_HEIGHT_PADDING_DP = 224
private const val NODE_CENTER_X_DP = 144
private const val INTERFACE_ANCHOR_Y_DP = 164
private const val NODE_BOTTOM_DP = 208
private const val NODE_TOP_DP = 120
private const val NODE_LEFT_DP = 36
private const val NODE_WIDTH_DP = 216
private const val NODE_HEIGHT_DP = 88
private const val FEEDBACK_RAIL_INSET_DP = 16
private const val FEEDBACK_RAIL_COUNT = 4
private const val FEEDBACK_RAIL_GAP_DP = 8

/** Administrator organization edges are distinct from typed, runtime-consumed workflow arrows. */
@Composable
internal fun TeamFlowMap(
    stages: List<AgentTeamStageForm>,
    routes: List<TeamRoute>,
    selected: Set<TeamFlowNode>,
    onNodeClick: (TeamFlowNode) -> Unit
) {
    val rows = stages.map { stage -> stage to stage.tasks.filter { it.prompt.isNotBlank() } }
    val count = maxOf(1, rows.maxOfOrNull { it.second.size } ?: 1)
    val width = count * MAP_COLUMN_PITCH_DP + MAP_WIDTH_PADDING_DP
    val height = rows.size * MAP_ROW_PITCH_DP + MAP_HEIGHT_PADDING_DP
    val positions =
        buildMap {
            rows.forEachIndexed { stageIndex, (stage, tasks) ->
                tasks.forEachIndexed { memberIndex, task ->
        put(TeamFlowNode(stage.id, task.id), memberIndex to stageIndex)
    } } }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current.density
    val executeColor = MaterialTheme.colorScheme.primary
    val reviewColor = MaterialTheme.colorScheme.tertiary
    val rejectColor = MaterialTheme.colorScheme.error
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(
            stringResource(
                if (routes.isEmpty()) R.string.team_flow_legacy else R.string.team_flow_routed
            ),
            style = MaterialTheme.typography.bodySmall
        )
        Text(stringResource(R.string.team_relationship_hint), style = MaterialTheme.typography.labelSmall)
        Text(stringResource(R.string.team_flow_gesture_hint), style = MaterialTheme.typography.labelSmall)
        BoxWithConstraints(Modifier.fillMaxWidth().height(360.dp).clipToBounds()) {
            val viewWidth = maxWidth.value
            val viewHeight = maxHeight.value
            fun bounded(value: Offset, scale: Float) = Offset(
                value.x.coerceIn(minOf(0f, viewWidth - width * scale), 0f),
                value.y.coerceIn(minOf(0f, viewHeight - height * scale), 0f))
            LaunchedEffect(width, height, viewWidth, viewHeight) { pan = bounded(pan, zoom) }
            // Extent is virtual: allocate only a viewport canvas and visible fixed-size node layers.
            Box(Modifier.fillMaxSize().testTag("team_flow_viewport")
                .semantics {
                    stateDescription = zoom.toString()
                    horizontalScrollAxisRange = ScrollAxisRange({
                        -pan.x * density
                    }, { maxOf(0f, width * zoom - viewWidth) * density })
                    verticalScrollAxisRange = ScrollAxisRange({
                        -pan.y * density
                    }, { maxOf(0f, height * zoom - viewHeight) * density })
                    scrollBy { x, y -> pan = bounded(pan - Offset(x, y) / density, zoom); true }
                }
                .pointerInput(viewWidth, viewHeight, width, height) {
                    detectTransformGestures { centroid, movement, factor, _ ->
                        val next = (zoom * factor).coerceIn(minimumValue = 0.5f, 2f)
                        val center = centroid / density
                        pan = bounded(center - (center - pan) * (next / zoom) + movement / density, next)
                        zoom = next
                    }
                }) {
                Canvas(Modifier.fillMaxSize()) {
                    withTransform({ translate(pan.x * density, pan.y * density); scale(zoom, zoom, Offset.Zero) }) {
                    rows.forEach { (stage, tasks) -> tasks.forEach { task ->
                        val source = positions[TeamFlowNode(stage.id, task.id)] ?: return@forEach
                        task.interfaces.forEach { edge ->
                            val targetNode = positions.keys.firstOrNull { node ->
                                val targetStage = stages.first { it.id == node.stageId }
                                val targetTask = targetStage.tasks.first { it.id == node.taskId }
                                edge.with == teamNodeReference(node) || edge.with == targetTask.agent || edge.with ==
                                    targetStage.title
                            } ?: return@forEach
                            val target = positions.getValue(targetNode)
                            val x1 = (source.first * MAP_COLUMN_PITCH_DP + NODE_CENTER_X_DP).dp.toPx()
                            val y1 = (source.second * MAP_ROW_PITCH_DP + INTERFACE_ANCHOR_Y_DP).dp.toPx()
                            val x2 = (target.first * MAP_COLUMN_PITCH_DP + NODE_CENTER_X_DP).dp.toPx()
                            val y2 = (target.second * MAP_ROW_PITCH_DP + INTERFACE_ANCHOR_Y_DP).dp.toPx()
                            val bend = ((x1 + x2) / 2) + 48.dp.toPx()
                            val path = Path().apply { moveTo(x1, y1); cubicTo(bend, y1 - 56.dp.toPx(), bend,
                                y2 - 56.dp.toPx(), x2, y2) }
                            drawPath(
                                path,
                                reviewColor,
                                style = Stroke(
                                    2.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(
                                        floatArrayOf(6.dp.toPx(), 4.dp.toPx())
                                    )
                                )
                            )
                            // The final cubic tangent points from its control point into the target.
                            val dx = x2 - bend; val dy = 56.dp.toPx()
                            val length = kotlin.math.sqrt(dx * dx + dy * dy)
                            val ux = dx / length; val uy = dy / length
                            val tip = Offset(x2, y2)
                            val base = tip - Offset(ux, uy) * 8.dp.toPx()
                            val wing = Offset(-uy, ux) * 4.dp.toPx()
                            drawLine(reviewColor, base + wing, tip, 2.dp.toPx())
                            drawLine(reviewColor, base - wing, tip, 2.dp.toPx())
                        }
                    } }
                    routes.forEachIndexed { routeIndex, edge ->
                        val from = positions[edge.from] ?: return@forEachIndexed
                        val to = positions[edge.to] ?: return@forEachIndexed
                        val x1 = (from.first * MAP_COLUMN_PITCH_DP + NODE_CENTER_X_DP).dp.toPx();
                        val y1 = (from.second * MAP_ROW_PITCH_DP + NODE_BOTTOM_DP).dp.toPx()
                        val x2 = (to.first * MAP_COLUMN_PITCH_DP + NODE_CENTER_X_DP).dp.toPx();
                        val y2 = (to.second * MAP_ROW_PITCH_DP + NODE_TOP_DP).dp.toPx()
                        val color = when (edge.action) { TeamRouteAction.EXECUTE -> executeColor; TeamRouteAction
                            .REVIEW -> reviewColor; TeamRouteAction.REJECT -> rejectColor }
                        val path = Path().apply {
                            moveTo(x1, y1)
                            if (edge.isFeedback || from.second == to.second) {
                                val rail = (width - FEEDBACK_RAIL_INSET_DP -
                                    routeIndex % FEEDBACK_RAIL_COUNT * FEEDBACK_RAIL_GAP_DP).dp.toPx()
                                lineTo(rail, y1 + 8.dp.toPx()); lineTo(rail, y2 - 8.dp.toPx()); lineTo(x2,
                                    y2 - 8.dp.toPx())
                            } else { val middle = (y1 + y2) / 2; lineTo(x1, middle); lineTo(x2, middle) }
                            lineTo(x2, y2)
                        }
                        drawPath(path, color, style = Stroke(2.dp.toPx(), pathEffect = if (edge.isFeedback) PathEffect
                            .dashPathEffect(floatArrayOf(8.dp.toPx(), 4.dp.toPx())) else null))
                        drawLine(color, Offset(x2 - 4.dp.toPx(), y2 - 8.dp.toPx()), Offset(x2, y2), 2.dp.toPx())
                        drawLine(color, Offset(x2 + 4.dp.toPx(), y2 - 8.dp.toPx()), Offset(x2, y2), 2.dp.toPx())
                    }
                    }
                }
                rows.forEachIndexed { stageIndex, (stage, tasks) -> tasks.forEachIndexed member@{ memberIndex, task ->
                    val node = TeamFlowNode(stage.id, task.id)
                    val x = (memberIndex * MAP_COLUMN_PITCH_DP + NODE_LEFT_DP) * zoom + pan.x
                    val y = (stageIndex * MAP_ROW_PITCH_DP + NODE_TOP_DP) * zoom + pan.y
                    if (x + NODE_WIDTH_DP * zoom < 0 || y + NODE_HEIGHT_DP * zoom < 0 ||
                        x > viewWidth || y > viewHeight) return@member
                    Surface(color = if (node in selected) MaterialTheme.colorScheme
                        .secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.graphicsLayer {
                            translationX = x * density; translationY = y * density
                            scaleX = zoom; scaleY = zoom; transformOrigin = TransformOrigin(0f, 0f)
                        }.requiredSize(
                            NODE_WIDTH_DP.dp,
                            NODE_HEIGHT_DP.dp
                        ).testTag("team_graph_node_${teamNodeReference(node)}").clickable {
                            onNodeClick(node)
                        }
                    ) {
                        Column(Modifier.padding(Spacing.md)) {
                            Text(stage.title, style = MaterialTheme.typography.labelMedium, maxLines = 1)
                            Text(
                                task.agent.ifBlank {
                                    task.department.ifBlank {
                                        task.agentQuery
                                    }
                                },
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1
                            )
                            val actions = routes.filter {
                                it.to == node
                            }.map { it.action }.distinct().map { teamRouteActionLabel(it) }
                            Text(if (task.interfaces.isNotEmpty()) stringResource(R.string.team_interface_count,
                                task.interfaces.size)
                                else actions.joinToString(" / "), style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1)
                        }
                    }
                } }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TeamRouteAction.entries.forEach { Text(teamRouteActionLabel(it), color = when (it) {
                TeamRouteAction.EXECUTE -> executeColor; TeamRouteAction.REVIEW -> reviewColor; TeamRouteAction
                    .REJECT -> rejectColor
            }, style = MaterialTheme.typography.labelMedium) }
        }
    }
}
