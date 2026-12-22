import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

// A version of the program is a list of layers: directory 0-base, then one directory per feature with the files that the
// feature adds or replaces. Each version is composed into its own source set, and the tests load it by its name.

val source = the<SourceSetContainer>()
val composed = layout.buildDirectory.dir("composed")

source["main"].java.setSrcDirs(emptyList<String>())
extensions.configure<KotlinJvmProjectExtension> {
    sourceSets["main"].kotlin.setSrcDirs(listOf("shared", "platform"))
    sourceSets["test"].kotlin.setSrcDirs(listOf("test"))
}

fun compose(name: String, layers: List<File>, edits: List<Pair<String, String>> = emptyList()) = tasks.register<Sync>("compose-$name") {
    from(layers)
    into(composed.map { it.dir(name) })
    duplicatesStrategy = DuplicatesStrategy.INCLUDE   // a later layer replaces the file of an earlier one
    inputs.property("edits", edits.toString())
    val found = HashSet<String>()
    for ((from, to) in edits) filter { if (from in it) found += from; it.replace(from, to) }
    doLast { for ((from) in edits) check(from in found) { "$name: no line contains: $from" } }
}

fun version(name: String, sources: Any) {
    val set = source.create(name) { compileClasspath += source["main"].output + configurations["compileClasspath"] }
    extensions.configure<KotlinJvmProjectExtension> { sourceSets[name].kotlin.setSrcDirs(listOf(sources)) }
    tasks.named("test") { inputs.files(set.output) }
}

fun layers(side: String) = file(side).listFiles()!!.filter { it.isDirectory }.sortedBy { it.name }

for (side in listOf("clean", "lean", "ballarch", "script"))
    for (n in layers(side).indices) version("$side-$n", compose("$side-$n", layers(side).take(n + 1)))

/** The version [of] with parts of lines replaced. */
fun variant(of: String, name: String, vararg edits: Pair<String, String>, compiles: Boolean = true) {
    val sources = compose("$of-$name", layers(of.substringBefore('-')).take(of.substringAfter('-').toInt() + 1), edits.asList())
    if (compiles) version("$of-$name", sources) else tasks.named("test") { inputs.files(sources) }
}

// Seeded mistakes, for MistakesTest.
variant("clean-0", "nolock", "balances.lock(ids.sorted())" to "")
variant("lean-0", "nolock", "balances.lock(from, to)" to "")
variant("ballarch-0", "undeclared", "val from = update(balances) { it.from }" to "", compiles = false)
variant("ballarch-0", "read", "val from = update(balances)" to "val from = read(balances)", compiles = false)
variant("ballarch-0", "merge", "val from = update(balances)" to "val from = merge(balances)", compiles = false)

for ((name, line) in listOf("key" to "merge(balances, { if (source.value) it.to else it.from }) { it.amount }", "value" to "merge(balances, { it.to }) { from.value }"))
    variant("ballarch-0", name, "merge(balances, { it.to }) { it.amount }" to line, compiles = false)

variant("clean-0", "split", "override fun send(command: SendMoneyCommand, key: String?): SendMoneyResult =" to
    "override fun send(command: SendMoneyCommand, key: String?): SendMoneyResult = if ((accounts.find(command.from)?.balance ?: command.amount) < command.amount) Refused(Kind.CONFLICT, \"funds\") else",
    "if (amount > balance) return false" to "")
variant("lean-0", "split", "fun send(transfer: Transfer, key: String?): Result =" to
    "fun send(transfer: Transfer, key: String?): Result = if ((balances[transfer.from] ?: transfer.amount) < transfer.amount) Refused(Kind.CONFLICT, \"funds\") else",
    "if (left < 0) return Refused(Kind.CONFLICT, \"funds\")" to "")
variant("ballarch-0", "split", "answer(ball.run(send," to
    "if ((ball.run(balance, transfer.from) as? Accepted)?.let { it.value < transfer.amount } == true) Response(409, \"funds\") else answer(ball.run(send,",
    "if (left < 0) refuse(Reason(Kind.CONFLICT, \"funds\"))" to "")

variant("clean-0", "unsorted", "ids.sorted()" to "ids")
variant("lean-0", "unsorted", "keys.sorted()" to "keys.asList()")
variant("clean-0", "nokey", "send.send(command, it.key)" to "send.send(command, null)")
variant("lean-0", "nokey", "it.number(\"amount\")), it.key)" to "it.number(\"amount\")), null)")
variant("ballarch-0", "nokey", "args.key?.let { Once(it) }" to "null")

variant("clean-1", "foreign", "db.table<String, Long>(\"spent\")" to "db.table<String, Long>(\"balances\")", "\"\$account \$day\"" to "account")
variant("lean-1", "foreign", "storage.table<String, Long>(\"spent\")" to "storage.table<String, Long>(\"balances\")",
    "spent[\"\$account \${at / DAY}\"]" to "spent[account]", "spent[\"\${it.from} \${it.at / DAY}\"]" to "spent[it.from]")
variant("ballarch-1", "foreign", "guard(accounts.send) {" to "guard(accounts.send) { val other = update(accounts.balances) { \"ann\" }", compiles = false)
variant("ballarch-1", "foreign2", "private val balances" to "val balances", "{ merge(spent," to "{ merge(accounts.balances, { it.input.from }) { 1 }; merge(spent,")

variant("clean-2", "faulty", "repository.add(event.from, event.amount / 10)" to "error(\"no points\")")
variant("lean-2", "faulty", "points[it.from] = points(it.from) + it.amount / 10" to "error(\"no points\")")
variant("ballarch-2", "faulty", "{ it.input.amount / 10 }" to "{ error(\"no points\") }")

for (side in listOf("clean", "lean"))
    variant("$side-4", "early", "outbox.put(\"\$transfer\", mail)" to "mailer.send(mail, \"\$transfer\")", "executor: Executor, mailer: Mailer" to "executor: Executor, private val mailer: Mailer")
variant("ballarch-4", "early", "send.call(Mail(it.input.from, text), about = it.reply.id, key = \"\${it.reply.id}\")" to "mailer.send(Mail(it.input.from, text), \"\${it.reply.id}\")")

variant("clean-6", "late", ", credited = setOf(FEES)" to "")
variant("lean-6", "late", ", onlyAdd = setOf(FEES)" to "")

// Correct as well: other transactions may add to the receiver at the same time.
variant("lean-6", "credit", "balances.lock(from, to, onlyAdd = setOf(FEES))" to "balances.lock(from, onlyAdd = setOf(to, FEES))",
    "balances[to] = balances[to]!! + amount" to "balances.add(to, amount)")

// Eight generated modules on each side; see measure.py.
val generate = tasks.register<Exec>("generate") {
    val target = layout.buildDirectory.dir("generated").get().asFile
    inputs.files("measure.py", "clean", "lean", "ballarch")
    outputs.dir(target)
    commandLine("python3", file("measure.py"), "generate", target, 8)
}
for (side in listOf("clean", "lean", "ballarch")) version("$side-2-x8", files(layout.buildDirectory.dir("generated/$side-2-x8")).builtBy(generate))

val classes = layout.buildDirectory.dir("classes/kotlin").get().asFile.path
val compiler = configurations["kotlinCompilerClasspath"]
tasks.named<Test>("test") {
    val classpath = source["main"].output + configurations["compileClasspath"]
    inputs.files(classpath, compiler)
    doFirst { systemProperties("versions" to classes, "composed" to composed.get().asFile.path, "compiler" to compiler.asPath, "compile" to classpath.asPath) }
}

tasks.register<JavaExec>("bench") {
    dependsOn(provider { tasks.getByName("test").inputs.files })
    classpath = source["test"].runtimeClasspath
    mainClass = "BenchKt"
    jvmArgs("-Xms6g", "-Xmx6g")
    systemProperty("versions", classes)
}
