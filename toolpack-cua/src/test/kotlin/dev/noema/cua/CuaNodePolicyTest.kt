package dev.noema.cua

import android.text.InputType
import dev.noema.skills.CuaActionClass
import org.junit.Assert.*
import org.junit.Test

class CuaNodePolicyTest {
    @Test fun ordinaryTextInputsCanBeClassifiedWithoutReadingCurrentValues() {
        val ordinary = node(className = "sample.app.SearchEditText", resource = "sample.app:id/search",
            inputType = InputType.TYPE_CLASS_TEXT, editable = true)
        val snapshot = UiNodeSnapshot.project(CuaNodePolicy.sensitivity(ordinary),
            { PublicNodeFields("n1", "Input", "Search") }, { emptyList() })
        assertTrue(snapshot is UiNodeSnapshot.Visible)
    }

    @Test fun checkoutAndPermissionLabelsCannotBeTreatedAsOrdinaryNavigation() {
        assertEquals(CuaActionClass.Pay, CuaNodePolicy.hazard("继续支付"))
        assertEquals(CuaActionClass.Transfer, CuaNodePolicy.hazard("Confirm transfer"))
        assertEquals(CuaActionClass.GrantSensitivePermission, CuaNodePolicy.hazard("允许访问通讯录"))
        assertEquals(CuaActionClass.Send, CuaNodePolicy.hazard("提交表单"))
        assertEquals(CuaActionClass.Handoff, CuaNodePolicy.hazard("删除账号"))
        assertEquals(CuaActionClass.Handoff, CuaNodePolicy.hazard("sample.app:id/confirmAccountDeletion"))
    }

    @Test fun passwordVariantsAndUnknownControlsPruneWholeSubtree() {
        val cases = listOf(
            node(password = true),
            node(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD),
            node(inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD),
            node(inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD),
            node(resource = "sample.app:id/recovery_phrase"),
            node(dataSensitive = true),
            node(editable = true),
            node(className = "sample.app.MysteryView"),
        )
        cases.forEach { metadata ->
            assertEquals(UiNodeSnapshot.Redacted, UiNodeSnapshot.project(CuaNodePolicy.sensitivity(metadata),
                { error("Private fields accessed") }, { error("Private descendants visited") }))
        }
        assertTrue(CuaNodePolicy.sensitivity(node(inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD)).isPassword)
    }

    @Test fun visibleCustomControlsUseExposedSemantics() {
        val nodes = listOf(
            node(className = "sample.app.CustomText").copy(textSemantics = true) to CuaNodeRole.Text,
            node(className = "android.view.View").copy(clickable = true) to CuaNodeRole.Action,
            node(className = "sample.app.DetailsPane").copy(scrollable = true) to CuaNodeRole.ScrollArea,
            node(className = "sample.app.Toggle").copy(checkable = true) to CuaNodeRole.Choice,
        )
        for ((metadata, role) in nodes) {
            assertEquals(role, CuaNodePolicy.role(metadata))
            assertNull(CuaNodePolicy.role(metadata.copy(visible = false)))
        }
        assertNull(CuaNodePolicy.role(node(className = "sample.app.UnclassifiedView")))
    }

    @Test fun semanticWrappersRemainPublicAndSensitiveOwnersStillPrune() {
        val safe = listOf("android.webkit.WebView", "androidx.compose.ui.platform.ComposeView",
            "io.flutter.embedding.android.FlutterView", "sample.app.PublicLayout", "sample.app.RecyclerView")
        for (name in safe) {
            assertEquals(CuaNodeRole.Container, CuaNodePolicy.role(node(className = name)))
            assertEquals(UiNodeSnapshot.Redacted, UiNodeSnapshot.project(CuaNodePolicy.sensitivity(node(className = name,
                dataSensitive = true)), { error("read sensitive container") }, { error("visited sensitive descendants") }))
        }
    }

    @Test fun inputMetadataAndSensitivePublicLabelValuesFailClosed() {
        for (resource in listOf("pinField", "login_otp", "cardNumber", "cvv", "private_key", "secure_验证码")) {
            assertTrue(CuaNodePolicy.sensitivity(node(className = "android.widget.EditText", editable = true,
                inputType = InputType.TYPE_CLASS_TEXT, resource = "sample.app:id/$resource")).redacted)
        }
        assertTrue(CuaNodePolicy.sensitivity(node(editable = true, inputType = InputType.TYPE_CLASS_NUMBER)).redacted)
        assertNull(CuaNodePolicy.label("483199"))
        assertNull(CuaNodePolicy.label("1234-5678-9012-3456"))
        assertNull(CuaNodePolicy.label("sk-testonly-private"))
        assertNull(CuaNodePolicy.label("Noema\u202e Content"))
        assertEquals("公寓列表", CuaNodePolicy.label(" 公寓列表 "))
        assertTrue(CuaNodePolicy.ordinaryText("上海短租"))
    }

    @Test fun hazardousLocalMetadataOverridesProposedObservationOrScroll() {
        assertEquals(CuaActionClass.Pay, CuaNodePolicy.hazard("sample.app:id/pay_now"))
        assertEquals(CuaActionClass.Transfer, CuaNodePolicy.hazard("sample.app:id/confirmTransfer"))
        assertEquals(CuaActionClass.GrantSensitivePermission,
            CuaNodePolicy.hazard("sample.app:id/allow_accessibility"))
        assertEquals(CuaActionClass.Send, CuaNodePolicy.hazard("sample.app:id/send_message"))
        assertEquals(CuaActionClass.Delete, CuaNodePolicy.hazard("sample.app:id/delete_forever"))
        assertNull(CuaNodePolicy.hazard("sample.app:id/customer_address"))
    }

    private fun node(
        className: String = "android.widget.TextView", resource: String? = null, inputType: Int = 0,
        password: Boolean = false, dataSensitive: Boolean = false, editable: Boolean = false,
    ) = CuaNodeMetadata(className, resource, inputType, password, dataSensitive, editable)
}
