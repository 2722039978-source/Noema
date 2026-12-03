package dev.noema.web

import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class WebClientTest {
    @Test fun transportRejectsNonPublicDestinationsAndMixedDnsAnswers() {
        for (raw in listOf("http://public.example/", "https://localhost/", "https://127.0.0.1/",
            "https://[::1]/", "https://user:pass@example.org/", "https://host.internal/a"))
            assertNull(raw, publicWebOrigin(raw))
        val public = InetAddress.getByName("8.8.8.8")
        assertTrue(publicAddress(public))
        for (ip in listOf("168.63.129.16", "169.254.169.254", "100.100.100.200", "172.31.255.255", "192.168.0.1", "224.0.0.1",
            "::ffff:127.0.0.1", "64:ff9b::a00:1", "2002::1", "fd00::1", "fe80::1")) {
            val blocked = InetAddress.getByName(ip)
            assertFalse(ip, publicAddress(blocked))
            val resolver = object : Dns { override fun lookup(hostname: String) = listOf(public, blocked) }
            assertThrows(UnknownHostException::class.java) { PublicDns(resolver).lookup("example.org") }
        }
    }

    @Test fun htmlKeepsTableAndLinkAndSkipsExecutableAndHiddenText() {
        val markdown = htmlMarkdown("""<head>hidden</head><h1>Hello &amp; bye</h1><script>hidden</script><table><tr><th>A</th><th>B</th></tr><tr><td>1</td><td>2</td></tr></table><a href="/p?x=1&amp;y=2">source</a>""",
            "https://example.org/a/".toHttpUrl())
        assertTrue(markdown, markdown.contains("# Hello & bye"))
        assertTrue(markdown, markdown.contains("| A| B |\n| --- | --- |"))
        assertTrue(markdown, markdown.contains("[source](https://example.org/p?x=1&y=2)"))
        assertFalse(markdown.contains("hidden"))
    }

    @Test fun hiddenSelfClosingAndPaddedEndTagsPreserveFollowingBody() {
        val base = "https://example.org/".toHttpUrl()
        assertEquals("public", htmlMarkdown("<svg/><iframe /><script/>public", base))
        assertEquals("public", htmlMarkdown("<svg>hidden</svg   >public", base))
    }

    @Test fun searchAdaptersKeepCredentialsScopedAndNormalizeHits() {
        for (p in SearchProvider.entries) {
            val endpoint = SearchEndpoint(p, p.fixedUrl ?: "https://search.example/search")
            val request = endpoint.request("x & y", if (p == SearchProvider.SearXNG) null else "test-secret")
            assertFalse(request.url.toString().contains("test-secret"))
            val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
            assertFalse(body.contains("test-secret"))
            val entry = """{"title":"hello","url":"https://example.org/news","link":"https://example.org/news","snippet":"brief","content":"brief","description":"brief"}"""
            val json = when (p) {
                SearchProvider.Brave -> """{"web":{"results":[$entry]}}"""
                SearchProvider.Serper -> """{"organic":[$entry]}"""
                else -> """{"results":[$entry]}"""
            }
            assertEquals(SearchHit("hello","https://example.org/news","example.org","brief"), endpoint.decodeResults(json).single())
        }
        assertThrows(IllegalArgumentException::class.java) { SearchEndpoint(SearchProvider.Tavily, "https://other.example/") }
    }
}

