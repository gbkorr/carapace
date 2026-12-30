package io.github.gbkorr.carapace.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import java.util.zip.ZipInputStream
import kotlin.concurrent.thread

/**
 * The guest swaps names in /work for links to a host directory, in a loop, while the file API
 * reads, lists, zips and writes through them: nothing outside may ever be served or written.
 * The host directory holds the same names as the inside ones, so any open that
 * slipped through a swap would show.
 *  - `e` toggles between a real directory and a link out (absolute, then relative): two renames,
 *    so `e` is briefly missing;
 *  - `d` is always a link, atomically replaced (rename over it) between `d.real` (in the tree)
 *    and links out; uploads that make folders go through it (through `e` they could recreate
 *    the missing name, which is fine for the server but would break the swapper).
 */
class WorkTreeRaceTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun mv(from: Path, to: Path) = Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)

    @Test fun symlinkSwapsNeverLeakOrWriteOutside() {
        val root = tmp.root.toPath()
        val work = Files.createDirectories(root.resolve("sessions/s1/work"))
        val out = Files.createDirectories(root.resolve("host"))
        for (base in listOf(work.resolve("e"), work.resolve("d.real"), out)) {
            Files.createDirectories(base.resolve("sub"))
            val v = if (base == out) "OUTSIDE" else "inside"
            base.resolve("f").toFile().writeText(v)
            base.resolve("sub/g").toFile().writeText(v)
        }
        out.resolve("OUTSIDE_ONLY").toFile().writeText("OUTSIDE")
        fun outTree() = Files.walk(out).use { s -> s.map { out.relativize(it).toString() }.sorted().toList() }
        val outBefore = outTree()
        Files.createSymbolicLink(work.resolve("e.abs"), out.toAbsolutePath())
        Files.createSymbolicLink(work.resolve("e.rel"), Paths.get("../../../host"))
        Files.createSymbolicLink(work.resolve("d"), Paths.get("d.real"))
        Files.createSymbolicLink(work.resolve("viaLink"), Paths.get("e"))   // an in-tree link to a swapped name

        val stop = AtomicBoolean(false)
        val swaps = AtomicInteger()
        val errors = ConcurrentLinkedQueue<Throwable>()
        val dirSwapper = thread(name = "swap-e") {
            try {
                val e = work.resolve("e"); val real = work.resolve("e.real")
                while (!stop.get()) {
                    for (link in listOf(work.resolve("e.abs"), work.resolve("e.rel"))) {
                        mv(e, real); mv(link, e)      // e is now a link out
                        LockSupport.parkNanos(20_000)
                        mv(e, link); mv(real, e)      // e is the directory again
                        LockSupport.parkNanos(20_000)
                        swaps.incrementAndGet()
                    }
                }
            } catch (t: Throwable) { errors += t }
        }
        val linkSwapper = thread(name = "swap-d") {
            try {
                val d = work.resolve("d"); val next = work.resolve("d.next")
                var n = 0
                while (!stop.get()) {
                    val target = when (n++ % 4) { 1 -> out.toAbsolutePath(); 3 -> Paths.get("../../../host"); else -> Paths.get("d.real") }
                    Files.createSymbolicLink(next, target)
                    mv(next, d)
                    LockSupport.parkNanos(20_000)
                    swaps.incrementAndGet()
                }
            } catch (t: Throwable) { errors += t }
        }

        val leaks = ConcurrentLinkedQueue<String>()
        val served = AtomicInteger()
        val iterations = AtomicInteger()
        val refusals = ConcurrentHashMap<String, Int>()
        val deadline = System.currentTimeMillis() + 4000
        val workers = (0 until 4).map { w ->
            thread(name = "worker-$w") {
                try {
                    while (System.currentTimeMillis() < deadline) {
                        iterations.incrementAndGet()
                        WorkTree(JvmFileSys, work.toFile()).use { tree ->
                            fun guard(block: () -> Unit) = try { block() } catch (e: PathError) { refusals.merge("${e.status} ${e.message}", 1, Int::plus) }
                            for (p in listOf("e/f", "e/sub/g", "viaLink/f", "viaLink/sub/g", "d/f", "d/sub/g")) guard {
                                val text = tree.openFile(p).use { String(FdInputStream(it.fd).readBytes()) }
                                if (text != "inside") leaks += "read $p: $text" else served.incrementAndGet()
                            }
                            for (p in listOf("e", "viaLink", "e/sub", "d", "d/sub")) guard {
                                val names = tree.list(p).getJSONArray("entries").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("name") } }
                                if ("OUTSIDE_ONLY" in names) leaks += "list $p: $names"
                            }
                            guard {
                                val bytes = ByteArrayOutputStream().also { tree.writeZip(listOf("", "e", "viaLink", "d"), it) }.toByteArray()
                                ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
                                    while (true) {
                                        val e = z.nextEntry ?: break
                                        val text = String(z.readBytes())
                                        if (text.contains("OUTSIDE") || e.name.contains("OUTSIDE_ONLY")) leaks += "zip ${e.name}: $text"
                                    }
                                }
                            }
                            guard { tree.create("e/up-$w.txt", makeParents = false) { it.write("x".toByteArray()) } }
                            guard { tree.create("viaLink/sub/v-$w.txt", makeParents = false) { it.write("x".toByteArray()) } }
                            guard { tree.create("d/up-$w.txt", makeParents = false) { it.write("x".toByteArray()) } }
                            guard { tree.create("d/new-$w/deeper/x.txt", makeParents = true) { it.write("x".toByteArray()) } }
                        }
                    }
                } catch (e: Throwable) {
                    errors += e
                }
            }
        }
        workers.forEach { it.join() }
        stop.set(true)
        dirSwapper.join(); linkSwapper.join()

        println("race: ${swaps.get()} swaps, ${iterations.get()} iterations, ${served.get()} reads served, refusals $refusals")
        assertTrue("unexpected errors: ${errors.map { it.toString() }}", errors.isEmpty())
        assertTrue("leaked: ${leaks.take(5)}", leaks.isEmpty())
        assertEquals("written outside", outBefore, outTree())
        assertTrue("the race ran (${swaps.get()} swaps, ${served.get()} reads served)", swaps.get() > 100 && served.get() > 100)
    }
}
