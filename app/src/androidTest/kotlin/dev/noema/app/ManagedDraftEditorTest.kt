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

        compose.onNodeWithText(testLabel(R.string.ui_new_text_draft)).performClick()
        compose.onNodeWithContentDescription(testLabel(R.string.label_draft_filename)).performTextInput("../outside.txt")
        compose.onNodeWithText(testLabel(R.string.save_draft)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(testLabel(R.string.label_draft_filename)).performTextReplacement("notes.txt")
        compose.onNodeWithContentDescription(testLabel(R.string.label_draft_content)).performTextInput("第一行\n第二行")
        compose.onNodeWithText(testLabel(R.string.save_draft)).performClick()
        compose.onNodeWithText(testLabel(R.string.label_unable_to_save_the_draft_check_the)).assertExists()
        compose.onNodeWithText(testLabel(R.string.save_draft)).performClick()
        compose.onNodeWithText(testLabel(R.string.save_draft)).assertDoesNotExist()

        compose.runOnIdle {
            assertEquals(List(2) { "notes.txt" to "第一行\n第二行" }, attempts)
        }
    }

    @Test fun safWorkspaceHasNoManagedDraftEditor() {
        showWorkspace(WorkspaceRootCapability.SafWritable) { _, _ ->
            error("SAF cannot invoke the managed draft callback")
        }
        compose.onNodeWithText(testLabel(R.string.ui_new_text_draft)).assertDoesNotExist()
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
