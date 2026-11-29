package dev.noema.cua

import android.content.Intent
import android.graphics.Rect
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Uses real system AccessibilityNodeInfo from the fixture window, including its password widget. */
@RunWith(AndroidJUnit4::class)
class AccessibilityRedactionDeviceTest {
    @Test fun actualWindowKeepsFrameworkRolesAndPrunesSensitiveOrUnknownControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.context
        val automation = instrumentation.uiAutomation
        automation.executeAndWaitForEvent({
            context.startActivity(Intent(context, ProjectionFixtureActivity::class.java)
                .putExtra(ProjectionFixtureActivity.ShowAccessibilityContainers, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }, { event -> event.packageName?.toString() == context.packageName }, 5_000L).let { event ->
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) event.recycle()
        }
        automation.waitForIdle(100L, 5_000L)
        val root = checkNotNull(automation.rootInActiveWindow)
        try {
            assertEquals(context.packageName, root.packageName?.toString())
            val frame = Rect().also(root::getBoundsInScreen)
            assertFalse(frame.isEmpty)
            val result = LocalWindow(root, context.packageName, root.windowId, 0, frame, true)
                .collect("test-session", 3L, 1L, budgetMs = 2_000L)
            assertTrue(result.candidates.isNotEmpty())
            assertTrue("The password widget and opaque custom view are separate redacted branches",
                result.redactedCount >= 2)
            val serializedShape = result.snapshot.toString()
            assertFalse(serializedShape.contains("fixture-test-secret"))
            assertFalse(serializedShape.contains("投屏验收密码控件"))
            assertFalse(serializedShape.contains("切换公开对照色块"))
            val visible = result.snapshot.roots.flatMap(::visibleNodes)
            val publicContainers = visible.filter { view ->
                view.fields.role == CuaNodeRole.Container.name && view.children.any {
                    it is UiNodeSnapshot.Visible && it.fields.role == CuaNodeRole.Text.name
                }
            }
            assertEquals("RecyclerView and NestedScrollView are the only public containers of the three", 2, publicContainers.size)
            assertTrue(publicContainers.all { it.fields.actionRoles == setOf("Observe") })
        } finally {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < 33) root.recycle()
        }
    }

    private fun visibleNodes(node: UiNodeSnapshot): List<UiNodeSnapshot.Visible> = when (node) {
        UiNodeSnapshot.Redacted -> emptyList()
        is UiNodeSnapshot.Visible -> listOf(node) + node.children.flatMap(::visibleNodes)
    }
}
