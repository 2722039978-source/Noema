package dev.noema.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.noema.design.NoemaColors
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import dev.noema.skills.CardReadResult
import dev.noema.skills.CuaActionClass
import dev.noema.skills.SkillUiPayload
import dev.noema.storage.CuaAuditEntity
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

internal data class CuaAuditNode(val depth: Int, val role: String, val label: String)
internal data class CuaAuditDisplay(
    val targetLabel: String,
    val action: String,
    val decision: String,
    val capturedAt: Long? = null,
    val redactedBranches: Int? = null,
    val truncated: Boolean = false,
    val rows: List<CuaAuditNode> = emptyList(),
)

internal fun encodeCuaAuditRows(rows: List<CuaAuditNode>): String = JsonArray(rows.map { node ->
    buildJsonObject { put("depth", node.depth); put("role", node.role); put("label", node.label) }
}).toString()

private fun CuaAuditEntity.toDisplay(): CuaAuditDisplay? {
    if (redactedBranches !in 0..200 || redactedTree.length > 64 * 1024) return null
    val rows = runCatching {
        (Json.parseToJsonElement(redactedTree) as? JsonArray)?.takeIf { it.size <= 200 }?.map { item ->
            val node = item as JsonObject
            val depth = (node["depth"] as? JsonPrimitive)?.intOrNull?.takeIf { it in 0..12 } ?: error("Bad depth")
            val role = node.string("role")?.take(64) ?: error("Missing role")
            val label = node.string("label")?.take(160) ?: error("Missing label")
            CuaAuditNode(depth, role, label)
        }
    }.getOrNull() ?: return null
    return CuaAuditDisplay(targetLabel, actionClass, decision, capturedAt, redactedBranches, truncated, rows)
}

@Composable
internal fun CuaAuditRoute(snapshotId: String, app: NoemaApplication, onBack: () -> Unit) {
    var saved by remember(snapshotId) { mutableStateOf<CuaAuditDisplay?>(null) }
    var loading by remember(snapshotId) { mutableStateOf(true) }
    val live = flavorCuaAudit(app, snapshotId)
    LaunchedEffect(app, snapshotId, live != null) {
        if (live != null) return@LaunchedEffect
        try {
            if (snapshotId.length in 1..120) {
                saved = app.cuaAudit(snapshotId)?.toDisplay() ?: app.findHistoricalCuaStep(snapshotId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            saved = null
        } finally {
            loading = false
        }
    }
    val audit = live ?: saved
    SettingsPage("节点树与安全护栏", onBack) {
        if (audit == null) {
            Text(if (loading) "正在读取审计" else "此节点快照的脱敏记录不可用", style = NoemaTypography.BodySmall)
        } else {
            Text(audit.targetLabel, style = NoemaTypography.Title, color = NoemaColors.Ink)
            Text("${actionName(audit.action)} · ${audit.decision}", style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
            audit.capturedAt?.let { captured ->
                Text(AuditTime.format(Instant.ofEpochMilli(captured)), style = NoemaTypography.Micro, color = NoemaColors.InkMuted)
            }
            audit.redactedBranches?.let {
                Text("已裁剪 $it 个分支${if (audit.truncated) " · 快照达到采集上限" else ""}",
                    style = NoemaTypography.BodySmall, color = NoemaColors.InkMuted)
            }
            HorizontalDivider(color = NoemaColors.Hairline)
            if (audit.rows.isEmpty()) {
                Text("没有可显示的节点明细", style = NoemaTypography.BodySmall)
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    audit.rows.forEach { row ->
                        Text(
                            "${row.role}${row.label.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()}",
                            modifier = Modifier.padding(start = (row.depth.coerceAtMost(8) * 7).dp)
                                .fillMaxWidth().background(NoemaColors.Surface, RoundedCornerShape(8.dp))
                                .padding(NoemaSpacing.Small),
                            style = NoemaTypography.BodySmall,
                            color = NoemaColors.Ink,
                        )
                    }
                }
            }
        }
    }
}

private suspend fun NoemaApplication.findHistoricalCuaStep(id: String): CuaAuditDisplay? =
    persistentSessions.history().asSequence().flatMap { it.turns.asSequence() }.flatMap { it.cards.asSequence() }
        .filterIsInstance<CardReadResult.Available>().mapNotNull { it.card.payload as? SkillUiPayload.CuaStepPreview }
        .firstOrNull { it.snapshotId == id }?.let { payload ->
            CuaAuditDisplay(payload.targetAppLabel, payload.actionClass.name, "${payload.decision.name} · ${payload.effectState.name}")
        }

private val AuditTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(ZoneId.systemDefault())

private fun actionName(value: String) = when (value) {
    CuaActionClass.Observe.name -> "观察"
    CuaActionClass.Scroll.name -> "滚动"
    CuaActionClass.Select.name -> "选择"
    CuaActionClass.Edit.name -> "编辑"
    CuaActionClass.Send.name -> "发送"
    CuaActionClass.Delete.name -> "删除"
    CuaActionClass.Pay.name -> "支付"
    CuaActionClass.Transfer.name -> "转账"
    CuaActionClass.GrantSensitivePermission.name -> "授予敏感权限"
    else -> "人工接管"
}
