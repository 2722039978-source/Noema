package dev.noema.app

import android.os.SystemClock
import android.webkit.WebView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class IsolatedHtmlPreviewTest {
    @Test
    fun localPreviewExecutesInlineScriptAndBlocksResourceAndFrameRequests() {
        val instrument = InstrumentationRegistry.getInstrumentation()
        lateinit var view: WebView
        instrument.runOnMainSync {
            view = createPreviewWebView(instrument.targetContext, """
                <!doctype html><style>h1 {color:#123456}</style><h1 id="status">loading</h1>
                <iframe id="nested" src="https://noema-preview.invalid/frame"></iframe>
                <script>
                window.previewState = ['inline', typeof RTCPeerConnection];
                window.addEventListener('securitypolicyviolation', event => previewState.push(event.violatedDirective));
                fetch('https://noema-preview.invalid/canary').then(() => previewState.push('opened'), () => previewState.push('blocked'));
                document.getElementById('status').textContent = 'ready';
                window.addEventListener('message', event => {
                  if (event.source !== parent || event.data !== 'probe' || !previewState.includes('blocked') ||
                      !previewState.includes('connect-src')) return;
                  const status = document.getElementById('status');
                  parent.postMessage([String(origin), status.textContent, previewState[1], getComputedStyle(status).color,
                    String(document.getElementById('nested').contentDocument === null)].join('|'), '*');
                });
                </script>
            """.trimIndent())
            assertTrue(view.settings.blockNetworkLoads)
            assertFalse(view.settings.allowFileAccess)
            assertFalse(view.settings.allowContentAccess)
            assertFalse(view.settings.domStorageEnabled)
        }
        try {
            val source = """
                if (!window.previewProbeInstalled) {
                  window.previewProbeInstalled = true;
                  window.addEventListener('message', event => {
                    if (event.origin === 'null' && event.source === frames[0]) window.previewReply = event.data;
                  });
                }
                if (frames[0]) frames[0].postMessage('probe', '*');
                window.previewReply || 'loading';
            """.trimIndent()
            val expected = "\"null|ready|undefined|rgb(18, 52, 86)|true\""
            val stopAt = SystemClock.elapsedRealtime() + 8_000
            var result: String? = null
            while (SystemClock.elapsedRealtime() < stopAt && result != expected) {
                val evaluated = CountDownLatch(1)
                instrument.runOnMainSync {
                    view.evaluateJavascript(source) { value ->
                        result = value
                        evaluated.countDown()
                    }
                }
                assertTrue(evaluated.await(2, TimeUnit.SECONDS))
                if (result != expected) SystemClock.sleep(50)
            }
            assertEquals(expected, result)
        } finally {
            instrument.runOnMainSync { view.destroy() }
        }
    }
}
