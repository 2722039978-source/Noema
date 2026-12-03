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

    @Test fun ordinaryTextViewsAndClickableContainersPromoteOnlyManualFinalSteps() {
        val title = node(className = "android.widget.TextView")
        val container = node(className = "android.widget.FrameLayout").copy(clickable = true, hasChildren = true)
        assertTrue(CuaNodePolicy.structural(container.copy(hasChildren = false)))
        assertFalse(CuaNodePolicy.structural(title))
        for (node in listOf(title, container)) {
            for (label in listOf("Payment", "Transfer", "Grant permission", "删除账号")) {
                assertTrue(CuaNodePolicy.isScreenHazard(CuaNodePolicy.hazard(label), node, root = false, heading = false))
            }
            for (label in listOf("Continue", "Send to Bob", "Delete file report")) {
                assertFalse(CuaNodePolicy.isScreenHazard(CuaNodePolicy.hazard(label), node, root = false, heading = false))
            }
        }
        val button = node(className = "android.widget.Button").copy(clickable = true)
        assertFalse(CuaNodePolicy.isScreenHazard(CuaActionClass.Pay, button, root = false, heading = false))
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

    @Test fun publicNumbersRequireOrdinaryContextAndCredentialContextWins() {
        for (field in listOf("year", "price", "zip", "page", "calculator")) {
            assertEquals("2026", CuaNodePolicy.label("2026", "sample.app:id/$field"))
            assertTrue(CuaNodePolicy.ordinaryText("2026", field))
        }
        for (field in listOf("otp", "card_cvv", "order_pin", "orderNumber", "result", "amount", "date", "unknown")) {
            assertNull(CuaNodePolicy.label("2026", field))
            assertFalse(CuaNodePolicy.ordinaryText("2026", field))
        }
    }

    @Test fun typedPublicInputsExposeSemanticsAndNeverTheirEditedValue() {
        for (kind in listOf(InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)) {
            assertFalse(CuaNodePolicy.sensitivity(node(editable = true, resource = "sample.app:id/quantity",
                inputType = kind)).redacted)
            assertTrue(CuaNodePolicy.sensitivity(node(editable = true, resource = "sample.app:id/cardPin",
                inputType = kind)).redacted)
        }
    }

    @Test fun numericFieldsAndSplitCodesRequireExplicitLowRiskSemantics() {
        for (id in listOf("et_code", "digit_1", "box1", "cvv", "amount", "year_otp", "date", "order")) {
            assertTrue(CuaNodePolicy.sensitivity(node(editable = true, resource = "sample.app:id/$id",
                inputType = InputType.TYPE_CLASS_NUMBER)).redacted)
            for (value in listOf("1", "12", "987", "0926", "432198"))
                assertNull(CuaNodePolicy.label(value, id))
        }
        for (id in listOf("quantity", "count", "qty", "year", "postal", "zip", "page", "search")) {
            assertFalse(CuaNodePolicy.sensitivity(node(editable = true, resource = "sample.app:id/$id",
                inputType = InputType.TYPE_CLASS_NUMBER)).redacted)
        }
        assertTrue(CuaNodePolicy.sensitivity(node(editable = true, resource = "address",
            inputType = InputType.TYPE_CLASS_PHONE)).redacted)
    }

    @Test fun addressFieldsAcceptOnlyExplicitWebUrlsForLocalReview() {
        val uri = node(editable = true, inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        assertTrue(CuaNodePolicy.isAddressField(uri))
        assertTrue(CuaNodePolicy.reviewableUrl("https://example.org/page?q=report"))
        for (value in listOf("javascript:blank", "intent:test", "file:/tmp/a", "content://example",
            "data:text/plain,a", "example.org", "http://a@b.org", " https://example.org"))
            assertFalse(CuaNodePolicy.reviewableUrl(value))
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
