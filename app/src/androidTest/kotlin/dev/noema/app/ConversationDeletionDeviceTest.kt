package dev.noema.app

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.noema.agent.LlmProtocol
import dev.noema.agent.ModelCapabilities
import dev.noema.agent.ModelCredentialProvider
import dev.noema.agent.ModelProfile
import dev.noema.storage.AndroidWorkspaceStore
import dev.noema.storage.NoemaDatabase
import dev.noema.storage.RoomPersistentSessionStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.net.URI

@RunWith(AndroidJUnit4::class)
class ConversationDeletionDeviceTest {
    @Test
    fun deletingAnActiveConversationCancelsItsWorkerBeforeRemovingItsHistory() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<NoemaApplication>()
        val db = Room.inMemoryDatabaseBuilder(app, NoemaDatabase::class.java).build()
        try {
            val store = RoomPersistentSessionStore(db, AndroidWorkspaceStore(app, db))
            val entered = CompletableDeferred<Unit>()
            val cancelled = CompletableDeferred<Unit>()
            val credential = ModelCredentialProvider {
                try {
                    entered.complete(Unit)
                    awaitCancellation()
                } finally {
                    cancelled.complete(Unit)
                }
            }
            withContext(Dispatchers.Main.immediate) {
                val runtime = ConversationRuntime(temporary = false, parent = this, persistentStore = store)
                try {
                    val profile = ModelProfile("profile", "rev", "test-model", URI("https://api.openai.com/v1/responses"),
                        LlmProtocol.OpenAiResponses)
                    val caps = ModelCapabilities(profile, 128_000, 16_384, false)
                    val connection = ConversationModelConnection(caps, credential)
                    runtime.followModels(flowOf(listOf(ConfiguredConversationModel("模型", true, connection))))
                    withTimeout(10_000) { runtime.state.first { it.model != null && !it.loadingHistory } }
                    val id = requireNotNull(runtime.submit(null, "测试中的对话"))
                    withTimeout(10_000) { entered.await() }
                    assertTrue(runtime.renameConversation(id, "正在运行"))
                    assertTrue(runtime.deleteConversation(id))
                    assertTrue(cancelled.isCompleted)
                    assertTrue(runtime.state.value.history.isEmpty())
                    assertNull(store.conversation(id))
                    assertFalse(runtime.deleteConversation(id))
                    assertNull(runtime.submit(id, "删除后不能复活"))
                } finally {
                    runtime.close()
                }
            }
        } finally {
            db.close()
        }
    }
}
