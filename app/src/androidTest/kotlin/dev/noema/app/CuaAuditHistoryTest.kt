package dev.noema.app

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.test.platform.app.InstrumentationRegistry
import dev.noema.agent.ReasoningEffort
import dev.noema.design.NoemaTheme
import dev.noema.storage.CuaAuditEntity
import dev.noema.storage.PersistentTurnInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

class CuaAuditHistoryTest {
    @get:Rule val compose = createComposeRule()

    @Test fun historicalSnapshotRouteReadsSanitizedDetailsInEitherFlavor() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as NoemaApplication
        val id = UUID.randomUUID().toString()
        runBlocking {
            val owner = app.persistentSessions.openTurn(PersistentTurnInput(null, "节点审计验收", "", ReasoningEffort(), null))
            val rows = encodeCuaAuditRows(listOf(CuaAuditNode(0, "容器", ""), CuaAuditNode(1, "已裁剪", "")))
            assertTrue(app.writeCuaAudit(owner, CuaAuditEntity(
                snapshotId = id, turnId = owner.turn.turnId, actionClass = "Observe", decision = "已在本机脱敏",
                targetLabel = "测试目标窗口", capturedAt = System.currentTimeMillis(), redactedBranches = 1,
                truncated = false, redactedTree = rows,
            )))
        }
        compose.setContent { NoemaTheme { CuaAuditRoute(id, app) {} } }
        compose.waitUntil(5_000) {
            compose.onNodeWithText(testLabel(R.string.audit_redactions, 1)).isDisplayed()
        }
        compose.onNodeWithText(testLabel(R.string.audit_role_container)).assertExists()
        compose.onNodeWithText(testLabel(R.string.audit_role_redacted)).assertExists()
        compose.onNodeWithText(testLabel(dev.noema.design.R.string.card_observe) + " · " +
            testLabel(R.string.audit_redacted)).assertExists()
        compose.onNodeWithText("开启悬浮窗").assertDoesNotExist()
        compose.onNodeWithText("查看本机确认").assertDoesNotExist()
    }
}
