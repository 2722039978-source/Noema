package dev.noema.skills

import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class ToolExecutionContextTest {
    @Test fun workspaceAndGrantMustBelongToTheCurrentInvocation() {
        val disk = SessionScope.Persistent(TurnRef("c", "t", "r"))
        val ram = SessionScope.Ephemeral(disk.turn)
        val workspace = object : ToolWorkspaceAccess<SessionScope.Persistent> {
            override val scope = disk
            override suspend fun read(file: WorkspaceFileRef): InputStream = error("not called")
            override suspend fun stage(opId: String, target: WorkspaceFileRef, content: InputStream): ToolDraftRef = error("not called")
        }
        val key = SkillKey("workspace.diff", "1", "a".repeat(64))
        val grant = ExecutionGrantRef("grant", "call", 7)
        val context = ToolExecutionContext(disk, "call", key, grant, 7, workspace)
        assertEquals(disk, context.workspace?.scope)
        assertThrows(IllegalArgumentException::class.java) {
            ToolExecutionContext<SessionScope>(ram, "call", key, grant, 7, workspace)
        }
        assertThrows(IllegalArgumentException::class.java) { context.copy(callId = "other") }
        assertThrows(IllegalArgumentException::class.java) { context.copy(epoch = 8) }
    }
}
