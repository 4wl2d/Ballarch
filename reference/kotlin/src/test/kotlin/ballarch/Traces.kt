package ballarch

import java.io.File

/** Keeps the traces of the tests for `judge.py`, each with the manifest of its program. */
internal object Traces {
    private val dir = File("build/traces").apply { mkdirs() }
    private val written = HashMap<String, Int>()

    @Synchronized fun keep(name: String, manifest: Manifest, trace: List<String>) {
        if (trace.isEmpty()) return
        File(dir, "$name.json").writeText(manifest.json())
        File(dir, "$name.${written.merge(name, 1, Int::plus)}.jsonl").writeText(trace.joinToString("\n", postfix = "\n"))
    }
}
