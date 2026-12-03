package dev.noema.app

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatShareEntryTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun textLinkAndSelectionBecomeOnlyDraftsWithoutAcceptingOtherExtras() {
        val link = Intent(Intent.ACTION_SEND).setType("text/plain").apply { clipData = ClipData.newPlainText("url", "https://example.com/") }
        val draft = requireNotNull(readConversationEntry(context, link))
        assertEquals(EntryAction.Draft, draft.action)
        assertEquals("https://example.com/", draft.text)
        val selected = Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "selected")
            .putExtra(Intent.EXTRA_TEXT, "ignore").putExtra("approve", true)
        assertEquals("selected", readConversationEntry(context, selected)?.text)
        assertNull(readConversationEntry(context, Intent(Intent.ACTION_VIEW)))
        assertEquals(EntryAction.Voice, readConversationEntry(context, Intent("dev.noema.app.shortcut.voice"))?.action)
    }

    @Test fun rejectsPrivateFilesUnownedStreamsOversizedTextAndNestedIntents() {
        for (value in listOf("file:///etc/passwd", "content://" + context.packageName + ".files/private")) {
            val input = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse(value))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertTrue(runCatching { readConversationEntry(context, input) }.isFailure)
        }
        val missingGrant = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, Uri.parse("content://example/share"))
        assertTrue(runCatching { readConversationEntry(context, missingGrant) }.isFailure)
        val tooLong = Intent(Intent.ACTION_PROCESS_TEXT).putExtra(Intent.EXTRA_PROCESS_TEXT, "a".repeat(ConversationRuntime.MaxInputChars + 1))
        assertTrue(runCatching { readConversationEntry(context, tooLong) }.isFailure)
        val nested = Intent(Intent.ACTION_SEND).apply { clipData = ClipData.newIntent("x", Intent(Intent.ACTION_DIAL)) }
        assertTrue(runCatching { readConversationEntry(context, nested) }.isFailure)
    }
}
