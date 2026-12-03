package dev.noema.app

import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelDisclosureScope
import dev.noema.agent.ModelProfile
import dev.noema.agent.ProviderCall
import dev.noema.agent.ProviderTool
import dev.noema.agent.ToolPreparation
import dev.noema.skills.SessionScope
import dev.noema.skills.SkillFailureCode
import dev.noema.skills.SkillKey
import dev.noema.skills.ToolEffectState
import dev.noema.skills.TurnRef
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.net.URI
import java.util.Locale

class SkillRuntimeLocaleTest {
    @Test fun changingLanguageBetweenTurnsLocalizesTheFailureAndPreservesItsDispatchState() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        fun labels(locale: Locale) = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocale(locale)
        }).resources
        var resources = labels(Locale.US)
        val runtime = AppSkillRuntime { resources }
        val profile = ModelProfile("p", "1", "model", URI("https://example.com/v1/responses"), LlmProtocol.OpenAiResponses)
        val owner = SessionScope.Persistent(TurnRef("chat", "turn", "run"))
        val disclosure = ModelDisclosureScope(owner, profile, sourceIsCurrent = { true }) { 1 }
        val tool = ProviderTool("read", SkillKey("test.read", "1", "0".repeat(64)), "test", JsonObject(emptyMap()), emptySet())
        val call = ProviderCall("call", "different_tool", JsonObject(emptyMap()), emptySet())
        fun session() = runtime.session(owner, "test", disclosure, emptySet(), null) { 1 }
        val english = session()
        resources = labels(Locale.SIMPLIFIED_CHINESE)
        val chinese = session()
        for ((turn, locale) in listOf(english to Locale.US, chinese to Locale.SIMPLIFIED_CHINESE)) {
            val result = (turn.resolve(call, tool, owner, 1) as ToolPreparation.Invalid).failure
            assertEquals(SkillFailureCode.InvalidArguments, result.code)
            assertEquals(ToolEffectState.NotDispatched, result.effectState)
            assertEquals(labels(locale).getString(R.string.skill_runtime_scope_expired), result.userMessage)
        }
        assertEquals("PDF-page-2.png", labels(Locale.US).getString(R.string.pdf_page_image_name, 2))
        assertEquals("PDF-第2页.png", labels(Locale.SIMPLIFIED_CHINESE).getString(R.string.pdf_page_image_name, 2))
    }
}
