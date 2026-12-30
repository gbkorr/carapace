package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Guards [WebBrand]'s rewrite: in OpenCarapace the words "Carapace", "Claude Code"
 * and "Claude" in every served page and script are rewritten, so they must only ever be display
 * text. This lists every line of the web assets (main's and the flavors' overlays) where the
 * rewrite applies, comment lines aside, and compares the list with
 * `src/testOpencarapace/resources/webbrand-occurrences.txt`: a new or changed occurrence fails the test until
 * it has been looked at and the list updated (the actual list is written to
 * `build/webbrand-occurrences.txt`). Lines that compare, match or send strings are refused outright.
 */
class WebBrandAuditTest {
    private val roots = listOf("src/main/assets/web", "src/opencarapace/assets/web", "src/carapace/assets/web")
    private val words = listOf(WebBrand.NAME, WebBrand.AGENT_CODE, WebBrand.AGENT)

    /** `path: line` for every non-comment line with a rewritten word, sorted. */
    private fun occurrences(): List<String> {
        val out = mutableListOf<String>()
        for (root in roots) {
            val dir = File(root)
            if (!dir.isDirectory) continue
            dir.walkTopDown().filter { it.isFile && it.extension in setOf("html", "js", "json") }.forEach { f ->
                val rel = root.removePrefix("src/").substringBefore("/assets") + ":" + f.relativeTo(dir).path
                f.readLines().forEach { line ->
                    val t = line.trim()
                    val comment = t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") || t.startsWith("<!--")
                    if (!comment && words.any { it.containsMatchIn(t) }) out += "$rel: ${t.take(140)}"
                }
            }
        }
        return out.sorted()
    }

    @Test fun everyRewrittenWordIsListed() {
        assertTrue("run from android/app", File(roots[0]).isDirectory)
        val actual = occurrences()
        File("build").mkdirs()
        File("build/webbrand-occurrences.txt").writeText(actual.joinToString("\n", postfix = "\n"))
        val expected = javaClass.getResourceAsStream("/webbrand-occurrences.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
        val added = actual - expected.toSet()
        val gone = expected - actual.toSet()
        assertTrue(
            "WebBrand rewrites these new lines in OpenCarapace: check each is display text, then copy " +
                "build/webbrand-occurrences.txt over src/testOpencarapace/resources/webbrand-occurrences.txt\n" +
                added.joinToString("\n") { "+ $it" } + "\n" + gone.joinToString("\n") { "- $it" },
            added.isEmpty() && gone.isEmpty(),
        )
    }

    /** No rewritten word on a line that compares, matches, fetches or sets a header. */
    @Test fun noRewrittenWordInLogic() {
        val w = "(Carapace|Claude)"
        val logic = listOf(
            // a string with the word compared, matched or used as a case label
            Regex("""(===|!==|==|\.includes\(|\.startsWith\(|\.endsWith\(|\.indexOf\(|\.test\(|\.match\(|\.replace\(|RegExp\(|\bcase)\s*['"`/][^'"`/]*$w"""),
            Regex("""$w[^'"`]*['"`]\s*(===|!==|==)"""),
            Regex("""[Hh]eaders|setRequestHeader|\bfetch\(|new WebSocket"""), // anything on a line that sends
        )
        val bad = occurrences().filter { o -> logic.any { it.containsMatchIn(o.substringAfter(": ")) } }
        assertEquals(emptyList<String>(), bad)
    }

    @Test fun hyphenatedNamesKept() {
        val brand = WebBrand("OpenCarapace", 8644, "#f8f7fb", "#15141a", agent = "OpenCode")
        val js = "h['X-Carapace-Client'] = 1; // Claude-only; Claude Code’s and Claude’s; anthropic/claude-sonnet-5.6"
        assertEquals("h['X-Carapace-Client'] = 1; // Claude-only; OpenCode’s and OpenCode’s; anthropic/claude-sonnet-5.6",
            String(brand.apply("a.js", js.toByteArray())))
    }
}
