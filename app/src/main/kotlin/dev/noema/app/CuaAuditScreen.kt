package dev.noema.app

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration

import androidx.compose.ui.res.stringResource

import androidx.compose.foundation.layout.padding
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
import dev.noema.design.NoemaIcon
import dev.noema.design.NoemaSettingsDivider
import dev.noema.design.NoemaSettingsGroup
import dev.noema.design.NoemaSettingsRow
import dev.noema.design.NoemaSpacing
import dev.noema.design.NoemaTypography
import kotlinx.coroutines.flow.first
import dev.noema.skills.PayloadKind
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
    val labelContext = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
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
    SettingsPage(stringResource(R.string.ui_node_tree_and_safety_controls), onBack) {
        if (audit == null) {
            NoemaSettingsGroup {
                NoemaSettingsRow(if (loading) labelContext.getString(R.string.label_reading_audit) else labelContext.getString(R.string.label_no_redacted_record_is_available_for_this), icon = NoemaIcon.Shield)
            }
        } else {
            NoemaSettingsGroup(stringResource(R.string.ui_capture_log)) {
                NoemaSettingsRow(audit.targetLabel, "${auditLabel(labelContext, audit.action)} · ${audit.decision.split(" · ").joinToString(" · ") { auditLabel(labelContext, it) }}", NoemaIcon.Shield)
                audit.capturedAt?.let { captured ->
                    Text(
                        DateTimeFormatter.ofLocalizedDateTime(java.time.format.FormatStyle.MEDIUM)
                            .withLocale(locale).withZone(ZoneId.systemDefault()).format(Instant.ofEpochMilli(captured)),
                        Modifier.padding(start = NoemaSpacing.Content, end = NoemaSpacing.Content, bottom = NoemaSpacing.Small),
                        style = NoemaTypography.Hash,
                        color = NoemaColors.InkMuted,
                    )
                }
                audit.redactedBranches?.let {
                    NoemaSettingsDivider()
                    NoemaSettingsRow(labelContext.getString(R.string.audit_redactions, it), if (audit.truncated) labelContext.getString(R.string.label_capture_limit_reached) else null, NoemaIcon.Diff)
                }
            }
            NoemaSettingsGroup(stringResource(R.string.ui_redacted_nodes)) {
                if (audit.rows.isEmpty()) {
                    NoemaSettingsRow(stringResource(R.string.ui_no_node_details_to_show), icon = NoemaIcon.Network)
                } else {
                    audit.rows.forEachIndexed { index, row ->
                        if (index > 0) NoemaSettingsDivider()
                        NoemaSettingsRow(
                            auditLabel(labelContext, row.role),
                            row.label.takeIf(String::isNotBlank),
                            NoemaIcon.Network,
                            modifier = Modifier.padding(start = (row.depth.coerceAtMost(8) * 7).dp),
                        )
                    }
                }
            }
        }
    }
}

private suspend fun NoemaApplication.findHistoricalCuaStep(id: String): CuaAuditDisplay? =
    persistentSessions.cardsOfKinds(PayloadKind.CuaStepPreview).first().asSequence().mapNotNull { it.second.card.payload as? SkillUiPayload.CuaStepPreview }
        .firstOrNull { it.snapshotId == id }?.let { payload ->
            CuaAuditDisplay(payload.targetAppLabel, payload.actionClass.name, "${payload.decision.name} · ${payload.effectState.name}")
        }

private fun auditLabel(context: android.content.Context, raw: String): String {
    val label = when (raw) {
        "Container", "区域", "容器" -> R.string.audit_role_container
        "ScrollArea", "滚动区域" -> R.string.audit_role_scrollarea
        "Text", "文本" -> R.string.audit_role_text
        "Image", "图像" -> R.string.audit_role_image
        "Action", "按钮" -> R.string.audit_role_action
        "Choice", "选择项" -> R.string.audit_role_choice
        "Progress", "进度" -> R.string.audit_role_progress
        "Input", "输入框" -> R.string.audit_role_input
        "Redacted", "已裁剪" -> R.string.audit_role_redacted
        "Observe" -> dev.noema.design.R.string.card_observe
        "Scroll" -> dev.noema.design.R.string.card_scroll
        "Select" -> dev.noema.design.R.string.card_select
        "Edit" -> dev.noema.design.R.string.card_edit
        "Send" -> dev.noema.design.R.string.card_send
        "Delete" -> dev.noema.design.R.string.card_delete
        "Pay" -> dev.noema.design.R.string.card_pay
        "Transfer" -> dev.noema.design.R.string.card_transfer
        "GrantSensitivePermission" -> dev.noema.design.R.string.card_grant_sensitive_permission
        "Handoff" -> dev.noema.design.R.string.card_manual_action
        "Unknown" -> dev.noema.design.R.string.card_unknown_action
        "Allow" -> dev.noema.design.R.string.card_allowed
        "Ask" -> dev.noema.design.R.string.card_confirmation_required
        "Deny" -> dev.noema.design.R.string.card_blocked
        "AwaitingApproval" -> dev.noema.design.R.string.card_waiting_for_confirmation
        "Proposed" -> dev.noema.design.R.string.card_preview
        "NotDispatched" -> dev.noema.design.R.string.card_not_dispatched
        "Dispatched" -> dev.noema.design.R.string.card_dispatched
        "Verified" -> dev.noema.design.R.string.card_effect_verified
        "HandedToUser" -> dev.noema.design.R.string.card_waiting_for_user
        "EffectUnknown" -> dev.noema.design.R.string.card_needs_reconciliation
        "LocallyRedacted", "已在本机脱敏" -> R.string.audit_redacted
        else -> return raw
    }
    return context.getString(label)
}
