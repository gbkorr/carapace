package io.github.gbkorr.carapace.core

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.zip.ZipInputStream

class WorkTreeTest {
    @get:Rule val tmp = TemporaryFolder()
    private lateinit var work: Path
    private lateinit var secret: Path
    private lateinit var tree: WorkTree

    @Before fun setUp() {
        val root = tmp.root.toPath()
        work = Files.createDirectories(root.resolve("sessions/s1/work"))
        secret = Files.createDirectories(root.resolve("host"))
        secret.resolve("oauth-token").toFile().writeText("secret")
        Files.createDirectories(work.resolve("sub/deeper"))
        work.resolve("sub/a.txt").toFile().writeText("a")
        work.resolve(".l2s.a.txt0001").toFile().writeText("hard")
        Files.createSymbolicLink(work.resolve("hard.txt"), work.resolve(".l2s.a.txt0001").toAbsolutePath())
        // --ratbox-xdev's store: /work/.l2s/
        Files.createDirectories(work.resolve(".l2s"))
        work.resolve(".l2s/.l2s.b.txt0001").toFile().writeText("hard2")
        Files.createSymbolicLink(work.resolve("sub/hard2.txt"), work.resolve(".l2s/.l2s.b.txt0001").toAbsolutePath())
        Files.createSymbolicLink(work.resolve("abs-escape"), secret.toAbsolutePath())               // a guest's link to a host path
        Files.createSymbolicLink(work.resolve("rel-escape"), Paths.get("../../../host/oauth-token")) // relative, leaving /work
        Files.createSymbolicLink(work.resolve("guest-abs"), Paths.get("/work/sub/a.txt"))          // as the guest wrote it
        Files.createSymbolicLink(work.resolve("guest-out"), Paths.get("/home/claude/x"))           // the guest's own home: not /work
        Files.createSymbolicLink(work.resolve("inside"), Paths.get("sub/a.txt"))
        Files.createSymbolicLink(work.resolve("sub/up"), Paths.get(".."))
        Files.createSymbolicLink(work.resolve("sub/upup"), Paths.get("../.."))
        Files.createSymbolicLink(work.resolve("dangling"), Paths.get("nope"))
        Files.createSymbolicLink(work.resolve("loop1"), Paths.get("loop2"))
        Files.createSymbolicLink(work.resolve("loop2"), Paths.get("loop1"))
        Files.createSymbolicLink(work.resolve("subdir"), Paths.get("sub"))
        tree = WorkTree(JvmFileSys, work.toFile())
    }

    @After fun tearDown() = tree.close()

    private fun status(block: () -> Unit): Int = try { block(); fail("expected PathError"); 0 } catch (e: PathError) { e.status }
    private fun read(rel: String) = tree.openFile(rel).use { String(FdInputStream(it.fd).readBytes()) }
    private fun entries(rel: String): Map<String, JSONObject> {
        val a = tree.list(rel).getJSONArray("entries")
        return (0 until a.length()).associate { a.getJSONObject(it).getString("name") to a.getJSONObject(it) }
    }
    private fun zip(vararg rels: String): Map<String, String> {
        val out = ByteArrayOutputStream()
        tree.writeZip(tree.zipItems(rels.toList()), out)
        val m = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(out.toByteArray())).use { z ->
            while (true) { val e = z.nextEntry ?: break; m[e.name] = String(z.readBytes()) }
        }
        return m
    }

    @Test fun segments() {
        assertEquals(emptyList<String>(), SafePath.segments(""))
        assertEquals(emptyList<String>(), SafePath.segments("/"))
        assertEquals(emptyList<String>(), SafePath.segments("."))
        assertEquals(listOf("sub", "a.txt"), SafePath.segments("sub//a.txt/"))
        assertEquals(400, status { SafePath.segments("../x") })
        assertEquals(400, status { SafePath.segments("sub/../../x") })
        assertEquals(400, status { SafePath.segments("sub/./a.txt") })
        assertEquals(400, status { SafePath.segments("/etc/passwd") })
        assertEquals(400, status { SafePath.segments("a\u0000b") })
        assertEquals(404, status { SafePath.segments(".l2s.a.txt0001") })
        assertEquals(404, status { SafePath.segments(".l2s") })
        assertEquals(404, status { SafePath.segments(".l2s/.l2s.b.txt0001") })
    }

    @Test fun plainAndInTreeLinks() {
        assertEquals("a", read("sub/a.txt"))
        assertEquals("a", read("inside"))
        assertEquals("a", read("sub/up/sub/a.txt"))
        assertEquals("a", read("subdir/a.txt"))
        // A guest's absolute link into /work is followed in the tree (it used to dangle on the host).
        assertEquals("a", read("guest-abs"))
        // A faked hard link resolves into the store, inside the tree: served, under the name asked.
        assertEquals("hard", read("hard.txt"))
        assertEquals("hard2", read("sub/hard2.txt"))
        assertEquals("hard.txt", tree.openFile("hard.txt").use { it.name })
        assertEquals(4L, tree.openFile("hard.txt").use { it.size })
        assertEquals(409, status { tree.openFile("") })
        assertEquals(409, status { tree.openFile("sub") })
        assertEquals(409, status { tree.openFile("sub/up") })
        assertEquals("sub", tree.list("subdir").getString("path"))
        assertEquals("", tree.list("sub/up").getString("path"))
    }

    @Test fun escapesRefused() {
        assertEquals(403, status { tree.openFile("abs-escape") })
        assertEquals(403, status { tree.openFile("abs-escape/oauth-token") })
        assertEquals(403, status { tree.openFile("rel-escape") })
        assertEquals(403, status { tree.openFile("guest-out") })
        assertEquals(403, status { tree.list("sub/upup") })
        assertEquals(403, status { tree.list("abs-escape") })
        assertEquals(404, status { tree.openFile("nope") })
        assertEquals(404, status { tree.openFile("sub/nope") })
        assertEquals(404, status { tree.openFile("dangling") })
        assertEquals(404, status { tree.openFile("loop1") })
        assertEquals(409, status { tree.openFile("sub/a.txt/x") })
        assertEquals(409, status { tree.list("sub/a.txt") })
        assertEquals(403, status { tree.zipItems(listOf("abs-escape")) })
    }

    @Test fun nonRegularFilesRefused() {
        val fifo = work.resolve("fifo")
        val p = ProcessBuilder("mkfifo", fifo.toString()).start()
        if (p.waitFor() != 0) return
        assertEquals(403, status { tree.openFile("fifo") })
        assertEquals("other", entries("").getValue("fifo").getString("type"))
        assertFalse(zip("").containsKey("fifo"))
    }

    @Test fun listing() {
        val e = entries("")
        assertFalse(e.keys.any { SafePath.isLinkStore(it) })
        assertEquals("dir", e.getValue("sub").getString("type"))
        assertEquals("file", e.getValue("inside").getString("type"))
        assertEquals("sub/a.txt", e.getValue("inside").getString("link"))
        assertEquals("file", e.getValue("hard.txt").getString("type"))
        assertFalse(e.getValue("hard.txt").has("link"))
        assertEquals("dir", e.getValue("subdir").getString("type"))
        assertEquals("file", e.getValue("guest-abs").getString("type"))
        assertEquals("symlink", e.getValue("abs-escape").getString("type"))
        assertTrue(e.getValue("abs-escape").getBoolean("outside"))
        assertTrue(e.getValue("rel-escape").getBoolean("outside"))
        assertTrue(e.getValue("dangling").getBoolean("broken"))
        assertTrue(e.getValue("loop1").getBoolean("broken"))
        val names = tree.list("").getJSONArray("entries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("name") } }
        assertEquals("sub", names.first { e.getValue(it).getString("type") == "dir" && it == "sub" })
        assertTrue(names.indexOf("subdir") < names.indexOf("dangling")) // directories first
        val s = entries("sub")
        assertEquals("file", s.getValue("hard2.txt").getString("type"))
        assertFalse(s.getValue("hard2.txt").has("link"))
        assertEquals("dir", s.getValue("up").getString("type"))
        assertTrue(s.getValue("upup").getBoolean("outside"))
    }

    @Test fun create() {
        val (path, size) = tree.create("new/dir/f.txt", makeParents = true) { it.write("hello".toByteArray()) }
        assertEquals("new/dir/f.txt", path)
        assertEquals(5L, size)
        assertEquals("hello", work.resolve("new/dir/f.txt").toFile().readText())
        assertEquals(404, status { tree.create("other/f.txt", makeParents = false) {} })
        assertEquals(403, status { tree.create("abs-escape/x.txt", makeParents = true) {} })
        assertEquals(409, status { tree.create("sub", makeParents = true) {} })
        assertEquals(409, status { tree.create("sub/a.txt/x", makeParents = true) {} })
        assertEquals(400, status { tree.create("", makeParents = true) {} })
        // Folders on the way may be links in the tree.
        assertEquals("sub/via-link.txt" to 1L, tree.create("subdir/via-link.txt", makeParents = false) { it.write(1) })
        // The last segment may be a link: it's replaced, not written through.
        tree.create("abs-escape", makeParents = true) { it.write("x".toByteArray()) }
        assertFalse(Files.isSymbolicLink(work.resolve("abs-escape")))
        assertFalse(Files.exists(secret.resolve("x.txt")))
        assertEquals("secret", secret.resolve("oauth-token").toFile().readText())
        // A failed write leaves no temp file.
        assertEquals(413, status { tree.create("big.bin", makeParents = false) { it.write(1); throw PathError(413, "too big") } })
        assertFalse(Files.exists(work.resolve("big.bin")))
        assertFalse(Files.list(work).anyMatch { it.fileName.toString().startsWith(WorkTree.UPLOAD_PREFIX) })
        // Existing files are replaced.
        tree.create("sub/a.txt", makeParents = false) { it.write("b".toByteArray()) }
        assertEquals("b", read("sub/a.txt"))
    }

    @Test fun zips() {
        val all = zip("")
        assertEquals("a", all["sub/a.txt"])
        assertEquals("hard", all["hard.txt"])
        assertEquals("hard2", all["sub/hard2.txt"])
        assertEquals("a", all["inside"])
        assertTrue(all.containsKey("sub/deeper/"))
        assertFalse(all.keys.any { it.startsWith("abs-escape") || it.startsWith("rel-escape") || it.contains(".l2s") })
        assertFalse(all.keys.any { it.startsWith("subdir") || it.startsWith("sub/up") }) // links to directories: never followed
        assertFalse(all.values.any { it == "secret" })
        assertEquals(setOf("sub/a.txt"), zip("sub/a.txt").keys)
        assertEquals(setOf("subdir/a.txt", "subdir/hard2.txt", "subdir/deeper/"), zip("subdir").keys.filterNot { it.startsWith("subdir/up") }.toSet())
    }

    @Test fun missingWorkDir() {
        assertEquals(404, status { WorkTree(JvmFileSys, work.resolve("nope").toFile()) })
    }

    @Test fun treesNeverFollowLinks() {
        tree.close()
        val size = Trees.size(work)
        assertEquals(("a".length + "hard".length + "hard2".length).toLong(), size)
        Trees.delete(work.parent)
        assertTrue(!Files.exists(work.parent))
        assertEquals("secret", secret.resolve("oauth-token").toFile().readText())
        tree = WorkTree(JvmFileSys, tmp.root) // for tearDown
    }
}
