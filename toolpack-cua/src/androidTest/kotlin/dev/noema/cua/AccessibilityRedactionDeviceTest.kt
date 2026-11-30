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
    @Test fun actualWindowKeepsCustomSemanticsAndPrunesSensitiveOrUnknownControls() {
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
            assertTrue("The password widget and opaque custom control are separate redacted branches",
                result.redactedCount >= 2)
            val serializedShape = result.snapshot.toString()
            for (label in listOf("fixture-test-secret", "投屏验收密码控件", "opaque outer marker", "opaque nested marker",
                "ancestor private sample", "child private sample", "existing value stays private", "editable private mirror",
                "platform marked private value")) assertFalse(label, serializedShape.contains(label))
            val visible = result.snapshot.roots.flatMap(::visibleNodes)
            val publicScrollables = visible.filter { view ->
                view.fields.role == CuaNodeRole.ScrollArea.name && view.children.any {
                    it is UiNodeSnapshot.Visible && it.fields.role == CuaNodeRole.Text.name
                }
            }
            assertEquals(3, publicScrollables.size)
            assertTrue(publicScrollables.all { it.fields.scrollable })
            assertTrue(visible.any { it.fields.safeLabel == "切换公开对照色块" && it.fields.clickable })
            assertTrue(visible.any { it.fields.safeLabel == "搜索样本" && it.fields.editable })
            assertTrue(visible.all { it.fields.nodeRef.matches(Regex("n[1-9][0-9]{0,2}")) })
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
