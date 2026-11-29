package dev.noema.cua

import android.text.InputType
import dev.noema.skills.CuaActionClass
import org.junit.Assert.*
import org.junit.Test

class CuaNodePolicyTest {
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
    }

    @Test fun sessionsExposeFrameworkRolesWithoutRawApplicationNamesOrText() {
        assertEquals(CuaNodeRole.ScrollArea, CuaNodePolicy.role("android.widget.ScrollView"))
        assertNull(CuaNodePolicy.role("sample.app.ScrollView"))
        assertEquals(CuaNodeRole.Action, CuaNodePolicy.role("android.widget.Button"))
    }

    @Test fun androidxAddsOnlyTwoExactContainersAndTheirSensitiveBranchesStillPrune() {
        val safe = listOf("androidx.recyclerview.widget.RecyclerView", "androidx.core.widget.NestedScrollView")
        for (name in safe) {
            assertEquals(CuaNodeRole.Container, CuaNodePolicy.role(name))
            assertEquals(UiNodeSnapshot.Redacted, UiNodeSnapshot.project(CuaNodePolicy.sensitivity(node(className = name,
                dataSensitive = true)), { error("read sensitive container") }, { error("visited sensitive descendants") }))
        }
        for (name in listOf("androidx.viewpager2.widget.ViewPager2", "sample.app.RecyclerView", "${safe.first()}Subclass")) {
            assertNull(CuaNodePolicy.role(name))
        }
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

    @Test fun approvalLedgerConsumesOnlyTheExactUnexpiredTrustedConfirmation() {
        val ledger = CuaApprovalLedger()
        val key = CuaStepKey("session", "run", "call", "step", "a".repeat(64))
        val target = CuaTarget("sample.app", 1, "node", "target-fingerprint", 3)
        val request = CuaApprovalClaim("local-challenge", key, target, CuaActionClass.Delete)
        ledger.issue(request, 10L)
        assertFalse(ledger.consume(request, 11L))
        assertFalse(ledger.authorize("different-challenge", 11L))
        assertTrue(ledger.authorize(request.id, 11L))
        assertFalse(ledger.consume(request.copy(target = target.copy(epoch = 4L)), 11L))
        assertTrue(ledger.consume(request, 11L))
        assertFalse(ledger.consume(request, 11L))
        ledger.issue(request, 12L)
        assertTrue(ledger.authorize(request.id, 13L))
        assertFalse(ledger.consume(request, 30_012L))
    }

    private fun node(
        className: String = "android.widget.TextView", resource: String? = null, inputType: Int = 0,
        password: Boolean = false, dataSensitive: Boolean = false, editable: Boolean = false,
    ) = CuaNodeMetadata(className, resource, inputType, password, dataSensitive, editable)
}
