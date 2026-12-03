package dev.noema.app

import dev.noema.agent.*
import dev.noema.web.*
import java.net.URI
import kotlinx.serialization.json.*
import dev.noema.office.*
import dev.noema.skills.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.zip.ZipFile

class SearchWorkbookIntegrationTest {
    @get:Rule val output = TemporaryFolder()

    @Test fun verifiedSearchArtifactFeedsAFormulaWorkbookAndPrivateModeLeavesNoFile() = runBlocking {
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val files = ReopenedTestFiles(output.root)
        val endpoint = SearchEndpoint(SearchProvider.SearXNG, "https://search.example/query")
        val runtime = AppSkillRuntime().apply {
            installWeb(files, toolTestStrings(), { endpoint }, { error("SearXNG needs no secret") }, { _, _ -> error("Unexpected fetch") },
                { config, query, key, active ->
                    assertTrue(active()); assertEquals("quarter", query); assertNull(key)
                    config.decodeResults("""{"results":[{"title":"North","url":"https://north.example/quarter","content":"18"},
                        {"title":"South","url":"https://south.example/quarter","content":"24"},
                        {"title":"Private","url":"http://127.0.0.1/private","content":"44"}]}""")
                })
        }
        val profile = ModelProfile("model", "v1", "model", URI("https://api.openai.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val disclosure = ModelDisclosureScope(owner, profile) { 0 }
        disclosure.register("user-input", ModelDisclosure.AlreadyAuthorized)
        val session = runtime.session(owner, "web.search", disclosure, emptySet(), null) { 0 }
        requireNotNull(session.systemMessage())
        val permissions = LocalPermissionEngine(PermissionFactsProvider(session::permissionFacts))
        val query = session.prepareFixtureCall(owner, "web.search", "search-one", buildJsonObject { put("query", "quarter") }) as ToolPreparation.Valid
        assertTrue(output.root.listFiles()!!.isEmpty())
        val found = permissions.runApproved(query) as SkillResult.Success
        assertTrue(disclosure.hasUntrustedInput())
        val source = found.cards.single().payload as SkillUiPayload.DeliverableFile
        val reopened = requireNotNull(files.open(source.artifactId, owner.turn.turnId))
        val hits = requireNotNull(decodeSearchResults(reopened.bytes))
        assertEquals(listOf("north.example", "south.example"), hits.map { it.domain })
        val table = hits.map { listOf(it.domain, it.summary.toInt().toString(), it.url) } +
            listOf(listOf("Total", "=SUM(B1:B2)"))
        val args = OfficeArguments(OfficeFormat.Xlsx, "Quarter", listOf(OfficePage("Sources", table, cellTypes = listOf(
            ExcelCellType(1, 2, ExcelValueType.Number), ExcelCellType(2, 2, ExcelValueType.Number),
            ExcelCellType(3, 2, ExcelValueType.Formula)))))
        val officeLabels = toolTestStrings(resourceRoot = "../toolpack-office", idsClass = dev.noema.office.R.string::class.java)
        val tool = OfficeGenerateSkill(ArtifactWriter { _, name, mime, kind, bytes ->
            val disk = output.newFile(name)
            disk.writeBytes(bytes)
            val reopened = disk.readBytes()
            OfficeEngine.verify(OfficeFormat.Xlsx, reopened)
            SkillUiPayload.DeliverableFile("quarter-report", name, mime, reopened.size.toLong(), mcpBodyHash(reopened),
                LocationState.Draft, Verification.Verified, kind)
        }, dev.noema.office.OfficeStrings { id, args -> officeLabels.text(id, *args) })
        fun context(scope: SessionScope) = ToolExecutionContext(scope, "generate", tool.key,
            ExecutionGrantRef("ui-grant", "generate", 0), 0, null)
        val identity = TurnRef("chat", "turn", "run")
        val rejected = tool.execute(args, context(SessionScope.Ephemeral(identity))) as SkillResult.Failure
        assertEquals(ToolEffectState.NotDispatched, rejected.effectState)
        assertEquals(listOf(source.artifactId), output.root.listFiles()!!.map { it.name })
        val generated = tool.execute(args, context(SessionScope.Persistent(identity))) as SkillResult.Success
        val file = generated.cards.single().payload as SkillUiPayload.DeliverableFile
        val disk = output.root.resolve(file.displayName)
        val bytes = disk.readBytes()
        assertEquals(mcpBodyHash(bytes), file.sha256)
        val preview = requireNotNull(officePreview(file.mime, bytes)) as ArtifactPreviewContent.Workbook
        val sheet = preview.sheets.single()
        assertEquals("Sources", sheet.name)
        assertEquals("north.example", sheet.rows[0][0])
        assertEquals("south.example", sheet.rows[1][0])
        assertEquals("=SUM(B1:B2)", sheet.rows[2][1])
        ZipFile(disk).use { zip ->
            val xml = zip.getInputStream(zip.getEntry("xl/worksheets/sheet1.xml")).bufferedReader().use { it.readText() }
            assertTrue(xml.contains("<f>SUM(B1:B2)</f>"))
        }
    }
}
