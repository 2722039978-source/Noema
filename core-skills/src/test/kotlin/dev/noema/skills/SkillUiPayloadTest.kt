package dev.noema.skills

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class SkillUiPayloadTest {
    private val json = Json { ignoreUnknownKeys = true }
    private val turn = TurnRef("conversation", "turn", "run")
    private val hash = "a".repeat(64)
    private val axis = ChartAxis(AxisKind.Number, "时间", "")
    private val samples = listOf(
        SkillUiPayload.ImageGallery("gallery", listOf(GalleryImage("image", "thumb", 16, 9, "图")), 1),
        SkillUiPayload.VectorChart("chart", ChartType.Line, "趋势", axis, axis,
            listOf(ChartSeries("样本", listOf(ChartPoint(1.0, 2.0)))), "上升"),
        SkillUiPayload.DeliverableFile("file", "a.docx", "application/octet-stream", 1, hash,
            LocationState.Draft, Verification.Verified, PreviewKind.Document),
        SkillUiPayload.CodeDiffSummary("workspace", "op", ChangeKind.Create, null, hash, 1, 0,
            DiffRepresentation.Text, DiffStatus.Draft),
        SkillUiPayload.CalendarReceipt(CalendarOperation.Query, emptyList(), 0, null, CalendarOutcome.Observed, "receipt"),
        SkillUiPayload.CuaStepPreview("session", "step", "snapshot", "日历", CuaActionClass.Observe, "列表",
            CuaRisk.ReadOnly, DecisionKind.Allow, CuaEffectState.Verified, 30),
    )

    @Test fun everyCardRoundTripsWithStableKindAndPrimaryRoute() {
        val links = listOf(
            DeepLinkTarget.Lightbox("gallery", "image"), DeepLinkTarget.ArtifactPreview("chart"),
            DeepLinkTarget.ArtifactPreview("file"), DeepLinkTarget.Diff("op"),
            DeepLinkTarget.TurnAudit("turn", "call"), DeepLinkTarget.NodeAudit("snapshot"),
        )
        assertEquals(PayloadKind.entries.toSet(), samples.map { it.kind }.toSet())
        for ((payload, route) in samples.zip(links)) {
            val encoded = json.encodeToString(SkillUiPayload.serializer(), payload)
            assertEquals(payload.kind.name, json.parseToJsonElement(encoded).jsonObject.getValue("kind").jsonPrimitive.content)
            assertEquals(payload, json.decodeFromString(SkillUiPayload.serializer(), encoded))
            assertEquals(route, payload.primaryTarget(turn, "call"))
            val nav = json.encodeToString(DeepLinkTarget.serializer(), route)
            assertEquals(route, json.decodeFromString(DeepLinkTarget.serializer(), nav))
        }
    }

    @Test fun emptyGalleryAndInvalidFileHashAreRejected() {
        assertThrows(IllegalArgumentException::class.java) { SkillUiPayload.ImageGallery("g", emptyList(), 0) }
        val file = samples.filterIsInstance<SkillUiPayload.DeliverableFile>().single()
        assertThrows(IllegalArgumentException::class.java) { file.copy(sha256 = "broken") }
    }

    @Test fun everyNavigationLevelSurvivesTypedSerializationIncludingLocalCommands() {
        val routes = listOf(DeepLinkTarget.Home, DeepLinkTarget.Chat("chat"), DeepLinkTarget.Drawer,
            DeepLinkTarget.CuaCenter, DeepLinkTarget.LinuxCenter, DeepLinkTarget.Library, DeepLinkTarget.Workspaces,
            DeepLinkTarget.MemoryBlocks, DeepLinkTarget.Connections,
            DeepLinkTarget.ArtifactPreview("artifact"), DeepLinkTarget.WorkspaceFiles("ws"),
            DeepLinkTarget.WorkspaceFiles("ws", "turn"), DeepLinkTarget.ModelDetail("profile"), DeepLinkTarget.CuaOverlay("session"),
            DeepLinkTarget.Diff("op"), DeepLinkTarget.TurnAudit("turn"), DeepLinkTarget.TurnAudit("turn", "call"),
            DeepLinkTarget.NodeAudit("snapshot"), DeepLinkTarget.Lightbox("gallery", "asset"))
        for (route in routes) {
            val encoded = json.encodeToString(DeepLinkTarget.serializer(), route)
            assertEquals(route, json.decodeFromString(DeepLinkTarget.serializer(), encoded))
        }
    }
}
