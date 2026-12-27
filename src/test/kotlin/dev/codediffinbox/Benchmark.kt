package dev.codediffinbox

import dev.codediffinbox.git.ByteBudget
import dev.codediffinbox.git.Content
import dev.codediffinbox.git.committed
import dev.codediffinbox.git.disk
import dev.codediffinbox.git.load
import kotlinx.coroutines.delay
import java.lang.management.ManagementFactory
import java.util.Locale
import kotlin.math.ceil

private fun cpuNs() = ProcessHandle.current().info().totalCpuDuration().orElseThrow().toNanos()
private fun ms(ns: Long) = String.format(Locale.ROOT, "%.1f", ns / 1e6)
private fun stats(samples: List<Long>): String {
    val sorted = samples.sorted()
    val n = sorted.size
    val median = (sorted[(n - 1) / 2] + sorted[n / 2]) / 2
    return "n=$n median=${ms(median)} p95=${ms(sorted[ceil(0.95 * n).toInt() - 1])} ms"
}

suspend fun benchmark() {
    val f = Fixture()
    f.git("switch", "-q", "master")
    fun file(n: Int) = "src/d${n % 25}/Task${n.toString().padStart(4, '0')}.kt"
    fun body(n: Int, value: String) = "package example\n\n" +
            (1..40).joinToString("\n") { "val row${n}_$it = " + if (it == 20) value else it.toString() } + "\n"
    for (i in 1..2498) f.write(file(i), body(i, "0"))
    f.commit("2500 tracked")
    f.git("update-ref", "refs/remotes/origin/master", "HEAD")
    f.git("switch", "-q", "-c", "perf")
    for (commit in 1..8) {
        for (i in 1..40) if (i % 8 == commit - 1) f.write(file(i), body(i, "1"))
        f.commit("step $commit")
    }
    for (i in 1..9) {
        f.git("worktree", "add", "-q", "--no-checkout", "-b", "peer$i", f.dir.resolve("peer$i").toString())
    }
    check(f.git("ls-files", "-z").count { it == '\u0000' } == 2500)
    val repo = f.repo()
    val stats = linkedMapOf<String, MutableList<Long>>()
    val pool = ByteBudget()
    suspend fun measure(mode: String, warm: Boolean) {
        fun sample(name: String, value: Long) {
            if (warm) stats.getOrPut(name) { mutableListOf() }.add(value)
            else println("initial $name=${ms(value)} ms")
        }

        val t0 = System.nanoTime()
        if (mode == "W") {
            check(repo.worktrees().size == 9)
            sample("W", System.nanoTime() - t0)
        } else {
            pool.Lease().use { lease ->
                val page = if (mode == "S") repo.disk("", lease) else repo.committed("")
                sample("$mode manifest", System.nanoTime() - t0)
                check(page.entries.size == 40 && page.warning == null)
                check(page.load(page.entries[0]) is Content.Text)
                sample("$mode manifest+load", System.nanoTime() - t0)
            }
        }
    }

    val orders = listOf(listOf("W", "D", "S"), listOf("D", "S", "W"), listOf("S", "W", "D"))
    orders.first().forEach { measure(it, false) }
    val t0 = System.nanoTime()
    val cpu = cpuNs()
    repeat(21) { i -> orders[i % orders.size].forEach { measure(it, true) } }
    println("21 rounds wall=${ms(System.nanoTime() - t0)} cpu(JVM)=${ms(cpuNs() - cpu)} ms")
    for ((key, values) in stats) println("$key ${stats(values)}")
    for (i in 1..1000) f.write(file(i), body(i, "2"))
    val dirty = mutableListOf<Long>()
    val memory = ManagementFactory.getMemoryMXBean()
    System.gc()
    val initial = memory.heapMemoryUsage.used
    var live = 0
    repeat(8) {
        pool.Lease().use { lease ->
            val start = System.nanoTime()
            val page = repo.disk("", lease)
            check(page.entries.size == 1000 && page.warning == null)
            check(page.entries.all { it.bytes != null })
            check(page.load(page.entries[999]) is Content.Text)
            if (it != 0) dirty.add(System.nanoTime() - start)
            live = pool.used
        }
        check(pool.used == 0)
    }
    System.gc()
    delay(200)
    println("S 1000 dirty + last ${stats(dirty)}, live=$live released=${pool.used}")
    println("heap after GC before=$initial after=${memory.heapMemoryUsage.used} bytes")
}
