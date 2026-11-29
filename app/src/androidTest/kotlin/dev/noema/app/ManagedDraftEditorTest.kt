package dev.noema.app

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.noema.design.NoemaTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class ManagedDraftEditorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun onlyValidManagedDraftInputUsesTheScopedStagingCallback() {
        val attempts = mutableListOf<Pair<String, String>>()
        showWorkspace(WorkspaceRootCapability.Managed) { name, content ->
            attempts += name to content
            attempts.size == 2
        }

        compose.onNodeWithText("新建文本草稿").performClick()
        compose.onNodeWithContentDescription("草稿文件名").performTextInput("../outside.txt")
        compose.onNodeWithText("保存草稿").assertIsNotEnabled()
        compose.onNodeWithContentDescription("草稿文件名").performTextReplacement("notes.txt")
        compose.onNodeWithContentDescription("草稿内容").performTextInput("第一行\n第二行")
        compose.onNodeWithText("保存草稿").performClick()
        compose.onNodeWithText("未能保存草稿，检查文件名或存储空间后重试。").assertExists()
        compose.onNodeWithText("保存草稿").performClick()
        compose.onNodeWithText("保存草稿").assertDoesNotExist()

        compose.runOnIdle {
            assertEquals(List(2) { "notes.txt" to "第一行\n第二行" }, attempts)
        }
    }

    @Test fun safWorkspaceHasNoManagedDraftEditor() {
        showWorkspace(WorkspaceRootCapability.SafWritable) { _, _ ->
            error("SAF cannot invoke the managed draft callback")
        }
        compose.onNodeWithText("新建文本草稿").assertDoesNotExist()
    }

    private fun showWorkspace(
        capability: WorkspaceRootCapability,
        create: suspend (String, String) -> Boolean,
    ) {
        compose.setContent {
            NoemaTheme {
                WorkspaceFilesScreen(
                    model = WorkspaceFilesModel(
                        WorkspaceRootItem("workspace", "工作区", capability, "已授权"),
                        entries = emptyList(),
                        drafts = emptyList(),
                    ),
                    onBack = {},
                    onSelectDirectory = {},
                    onOpenDraft = {},
                    onOpenAudit = {},
                    onDraftAction = { _, _ -> error("Draft editor never dispatches a write action") },
                    onReauthorize = {},
                    approval = null,
                    onApprove = {},
                    onCancel = {},
                    onCreateDraft = create,
                )
            }
        }
    }
}
