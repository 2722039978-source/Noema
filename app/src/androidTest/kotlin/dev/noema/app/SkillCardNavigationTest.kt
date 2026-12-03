package dev.noema.app

import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.noema.agent.ReasoningEffort
import dev.noema.design.R as DesignStrings
import dev.noema.design.NoemaTheme
import dev.noema.design.SkillCard
import dev.noema.skills.AxisKind
import dev.noema.skills.CalendarEntry
import dev.noema.skills.CalendarOperation
import dev.noema.skills.CalendarOutcome
import dev.noema.skills.CardEnvelope
import dev.noema.skills.ChangeKind
import dev.noema.skills.ChartAxis
import dev.noema.skills.ChartPoint
import dev.noema.skills.ChartSeries
import dev.noema.skills.ChartType
import dev.noema.skills.CuaActionClass
import dev.noema.skills.CuaEffectState
import dev.noema.skills.CuaRisk
import dev.noema.skills.DecisionKind
import dev.noema.skills.DeepLinkTarget
import dev.noema.skills.DiffRepresentation
import dev.noema.skills.DiffStatus
import dev.noema.skills.GalleryImage
import dev.noema.skills.LocationState
import dev.noema.skills.PreviewKind
import dev.noema.skills.SkillUiPayload
import dev.noema.skills.TurnRef
import dev.noema.skills.Verification
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class SkillCardNavigationTest {
    @get:Rule val compose = createComposeRule()

    @Test fun allSixRenderedCardsEmitOnlyTheirTypedDestination() {
        val cases = cases()
        val current = mutableIntStateOf(0)
        val owner = TurnRef("conversation", "turn", "run")
        val opened = mutableListOf<DeepLinkTarget>()
        compose.setContent {
            NoemaTheme {
                val index = current.intValue
                val payload = cases[index].payload
                val card = CardEnvelope(
                    1, 0, payload.kind, "card-$index", 0, owner.turnId, owner.runId, "call", "local.tool", payload,
                )
                SkillCard(card, owner, { opened += it })
            }
        }

        cases.forEachIndexed { index, case ->
            compose.runOnIdle { current.intValue = index }
            compose.onNodeWithText(case.label).performClick()
        }
        compose.runOnIdle { assertEquals(cases.map { it.target }, opened) }
        compose.onNodeWithText(testLabel(DesignStrings.string.card_screen_controls)).assertDoesNotExist()
    }

    @Test fun l1CalendarEventUsesItsOwnTurnAndHomeHasNoOpenAction() {
        val current = mutableIntStateOf(0)
        val opened = mutableListOf<Pair<String, String>>()
        val events = listOf(
            CalendarEntry("one", "第一个事件", 1L, 2L, "UTC", false),
            CalendarEntry("two", "第二个事件", 3L, 4L, "UTC", false),
        )
        val receipt = SkillUiPayload.CalendarReceipt(
            CalendarOperation.Query, events, events.size, null, CalendarOutcome.Observed, "receipt",
        )
        val card = CardEnvelope(1, 0, receipt.kind, "calendar", 0, "turn", "run", "call", "device.calendar_query", receipt)
        compose.setContent {
            NoemaTheme {
                ConversationTranscriptView(
                    turns = listOf(ConversationTurn("turn", "查询", ReasoningEffort(), cards = listOf(card))),
                    temporary = false,
                    conversationId = "owner".takeIf { current.intValue == 0 },
                    onOpen = { error("Opening the system event must not change the Noema route") },
                    onOpenCalendar = { turn, event -> opened += turn to event },
                )
            }
        }
        compose.onNodeWithContentDescription(testLabel(DesignStrings.string.card_calendar_entry, "第二个事件")).performClick()
        compose.runOnIdle {
            assertEquals(listOf("turn" to "two"), opened)
            current.intValue = 1
        }
        compose.onNodeWithContentDescription(testLabel(DesignStrings.string.card_calendar_entry, "第二个事件")).assertDoesNotExist()
    }

    private fun cases(): List<CardCase> {
        val hash = "1".repeat(64)
        val axis = ChartAxis(AxisKind.Number, "数值", "")
        return listOf(
            CardCase(
                "封面", SkillUiPayload.ImageGallery("gallery", listOf(GalleryImage("asset", "thumb", 120, 80, "封面")), 1),
                DeepLinkTarget.Lightbox("gallery", "asset"),
            ),
            CardCase(
                "趋势", SkillUiPayload.VectorChart("chart", ChartType.Line, "趋势", axis, axis,
                    listOf(ChartSeries("序列", listOf(ChartPoint(1.0, 2.0)))), "数值为二"),
                DeepLinkTarget.ArtifactPreview("chart"),
            ),
            CardCase(
                "真实文档.docx", SkillUiPayload.DeliverableFile("file", "真实文档.docx", "application/octet-stream",
                    100, hash, LocationState.Copy, Verification.Verified, PreviewKind.Document),
                DeepLinkTarget.ArtifactPreview("file"),
            ),
            CardCase(
                testLabel(DesignStrings.string.card_file_changes), SkillUiPayload.CodeDiffSummary(
                    "root", "operation", ChangeKind.Create, null, hash, 2, 0, DiffRepresentation.Text, DiffStatus.Draft,
                ), DeepLinkTarget.Diff("operation"),
            ),
            CardCase(
                testLabel(DesignStrings.string.card_calendar_query), SkillUiPayload.CalendarReceipt(
                    CalendarOperation.Query, emptyList(), 0, null, CalendarOutcome.Observed, "receipt",
                ), DeepLinkTarget.TurnAudit("turn", "call"),
            ),
            CardCase(
                "日历", SkillUiPayload.CuaStepPreview(
                    "session", "step", "snapshot", "日历", CuaActionClass.Observe, "日历列表",
                    CuaRisk.ReadOnly, DecisionKind.Allow, CuaEffectState.Verified, 30,
                ), DeepLinkTarget.NodeAudit("snapshot"),
            ),
        )
    }

    private data class CardCase(val label: String, val payload: SkillUiPayload, val target: DeepLinkTarget)
}
