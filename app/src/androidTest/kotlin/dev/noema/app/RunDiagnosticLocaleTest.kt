package dev.noema.app

import android.content.res.Configuration
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Locale

class RunDiagnosticLocaleTest {
    @Test fun localCodesAndExactLegacyDetailsUseTheDeviceLanguageWithoutRewritingExternalText() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        fun context(locale: Locale) = app.createConfigurationContext(Configuration(app.resources.configuration).apply {
            setLocale(locale)
        })
        val english = context(Locale.US)
        val chinese = context(Locale.SIMPLIFIED_CHINESE)
        val code = "[TOOL-EXEC]"
        val legacy = "$code " + chinese.getString(R.string.run_diag_tool_exec)
        assertEquals("$code " + english.getString(R.string.run_diag_tool_exec), english.localizedRunDiagnostic(code))
        assertEquals("$code " + english.getString(R.string.run_diag_tool_exec), english.localizedRunDiagnostic(legacy))
        assertEquals(legacy, chinese.localizedRunDiagnostic(code))
        assertEquals("[TARGET-SCOPE] " + english.getString(R.string.run_diag_target_scope), english.localizedRunDiagnostic("[TARGET-SCOPE]"))
        for (opaque in listOf("[TOOL-EXEC] service body", "[unknown] body", "original text")) {
            assertEquals(opaque, english.localizedRunDiagnostic(opaque))
        }
    }
}
