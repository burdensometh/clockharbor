package clockharbor.service

import clockharbor.calendar.CivilTime
import clockharbor.executor.ChildFault
import clockharbor.executor.ExecuteResult
import clockharbor.executor.ResultEnvelope
import clockharbor.executor.WorkerOptions
import clockharbor.executor.WorkerLoop
import clockharbor.executor.WorkerLoopOptions
import clockharbor.journal.V1Codec
import clockharbor.journal.V1Json
import clockharbor.journal.record
import clockharbor.journal.string
import clockharbor.journal.dispatchHint
import clockharbor.journal.audit
import clockharbor.planner.OccurrenceKey
import clockharbor.zones.ZoneArtifactFormat
import com.google.gson.JsonObject
import java.nio.file.Path
import kotlin.system.exitProcess

private val usage = """
ClockHarbor v1
  init --home PATH [--manual UTC | --wall | --profile FILE]
  serve --home PATH [--profile FILE] [--port PORT] [--page N] [--pages N] [--tick-ms MS]
  worker --home PATH --name ID [--profile FILE] [--continuous | --tasks N] [--idle-ms MS] [--lease-ms MS] [--timeout-ms MS]
  export --home PATH --file PATH
  restore --home NEW_PATH --file PATH
  zone --file PATH
  check-zone --file PATH
  seed --file PATH [--home PATH | --canonical]
  zone-versions --zone ID
  freeze-zone --zone ID --version VERSION --from UTC --until UTC
  profile [--file PATH]
  inspect --home PATH
  audit --home PATH
  export-receipts --home PATH --file PATH
  check-receipts --file PATH
  bench --home NEW_PATH [--plans N] [--rows N]
""".trimIndent()

fun main(args: Array<String>) {
    try {
        CommandLine().run(args.toList())
    } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        exitProcess(130)
    } catch (error: Exception) {
        System.err.println("clockharbor: ${error.message ?: error::class.simpleName}")
        exitProcess(1)
    }
}

internal class CommandLine(private val emit: (JsonObject) -> Unit = ::emitRecord) {
    fun run(args: List<String>) {
        if (args.isEmpty() || args.first() in setOf("help", "-h", "--help")) {
            println(usage)
            return
        }
        val options = args.drop(1)
        when (args.first()) {
            "init" -> init(options)
            "serve" -> serve(options)
            "worker" -> worker(options)
            "worker-exec" -> workerExec(options)
            "export" -> export(options)
            "restore" -> restore(options)
            "zone" -> zone(options)
            "check-zone" -> checkZone(options)
            "seed" -> seed(options)
            "zone-versions" -> emit(ZoneCommands.available(options))
            "freeze-zone" -> emit(ZoneCommands.freeze(options))
            "profile" -> profile(options)
            "inspect" -> inspect(options)
            "audit" -> audit(options)
            "export-receipts" -> archiveReceipts(options, true)
            "check-receipts" -> archiveReceipts(options, false)
            "bench" -> benchmark(options)
            else -> error("unknown command ${args.first()}")
        }
    }

    private fun init(args: List<String>) {
        val options = Arguments(args, setOf("home", "manual", "profile"), setOf("wall"))
        val manualAt = options.value("manual")
        require(manualAt == null || !options.flag("wall")) { "choose either manual or wall clock" }
        val profile = loadProfile(options)
        require(profile == null || manualAt == null && !options.flag("wall")) { "profile and clock override conflict" }
        val start = profile?.initialAt ?: manualAt?.let { CivilTime.instant(it).toEpochMilli() } ?: System.currentTimeMillis()
        val runtime = RuntimeState.initialize(options.path("home"), start, profile?.manual ?: (manualAt != null))
        emit(runtime.observations.status())
    }

    private fun serve(args: List<String>) {
        val options = Arguments(args, setOf("home", "port", "page", "pages", "tick-ms", "profile"), setOf("halt-after-page", "halt-after-drain"))
        val shutdown = java.util.concurrent.CountDownLatch(1)
        val state = RuntimeState.open(
            options.path("home"),
            afterPage = {
                if (options.flag("halt-after-page")) {
                    emit(record("fault" to "after-page-commit", "window" to V1Json.window(it)))
                    Runtime.getRuntime().halt(71)
                }
            },
            afterBarrier = {
                if (options.flag("halt-after-drain")) {
                    emit(record("fault" to "after-drain-commit", "epoch" to it))
                    Runtime.getRuntime().halt(72)
                }
            },
        )
        val profile = loadProfile(options)
        profile?.checkMode(state.manual)
        val defaults = profile ?: RuntimeProfile()
        val port = options.int("port", defaults.port, 0..65535)
        val page = options.int("page", defaults.pageSize, 1..512)
        val pages = options.int("pages", defaults.tickPages, 1..128)
        val tick = options.long("tick-ms", defaults.tickMillis, 25L..60_000L)
        ClockHarborServer(state, port, tick, page, pages).use { server ->
            val hook = Thread({
                server.close()
                shutdown.countDown()
            }, "clockharbor-shutdown")
            Runtime.getRuntime().addShutdownHook(hook)
            try {
                server.start()
                emit(record("url" to server.url, "manual" to state.manual))
                shutdown.await()
            } finally {
                runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
            }
        }
    }

    private fun worker(args: List<String>) {
        val options = Arguments(
            args,
            setOf("home", "name", "tasks", "idle-ms", "lease-ms", "timeout-ms", "fault", "profile", "poll-ms"),
            setOf("halt-after-process", "continuous"),
        )
        val state = RuntimeState.open(options.path("home"))
        val profile = loadProfile(options)
        profile?.checkMode(state.manual)
        val defaults = profile ?: RuntimeProfile()
        val worker = state.worker { observation ->
            if (options.flag("halt-after-process")) {
                emit(record("fault" to "after-process-before-settlement", "exitCode" to observation.exitCode))
                Runtime.getRuntime().halt(73)
            }
        }
        val config = WorkerOptions(
            options.required("name"),
            options.long("lease-ms", defaults.leaseMillis, 500L..300_000L),
            options.long("timeout-ms", defaults.timeoutMillis, 100L..300_000L),
            options.value("fault")?.let(ChildFault::valueOf) ?: ChildFault.NONE,
        )
        val tasks = options.int("tasks", 1, 1..100_000)
        val idle = options.long("idle-ms", defaults.idleMillis, 0L..300_000L)
        val continuous = options.flag("continuous")
        require(!continuous || options.value("tasks") == null) { "--continuous and --tasks cannot be combined" }
        val polling = options.long("poll-ms", 250, 25L..2000L)
        val loop = WorkerLoop(worker, hint = { state.journal.read { it.dispatchHint() } })
        val stopped = java.util.concurrent.CountDownLatch(1)
        val shutdown = Thread({
            loop.stop()
            stopped.await(minOf(config.timeoutMillis + 2000, 32_000), java.util.concurrent.TimeUnit.MILLISECONDS)
        }, "clockharbor-worker-shutdown")
        Runtime.getRuntime().addShutdownHook(shutdown)
        try {
            val summary = loop.run(WorkerLoopOptions(config, tasks, idle, polling, continuous)) {
                emit(workerResult(it))
            }
            if (summary.stoppedBy == "idle") {
                emit(workerResult(null))
            } else {
                if (continuous) {
                    emit(record("status" to "stopped", "attempted" to summary.attempted, "idlePolls" to summary.idlePolls))
                }
            }
        } finally {
            stopped.countDown()
            runCatching { Runtime.getRuntime().removeShutdownHook(shutdown) }
        }
    }

    private fun workerExec(args: List<String>) {
        require(args.size == 4) { "worker-exec expects state, occurrence key, token and fault mode" }
        val state = RuntimeState.open(Path.of(args[0]).toAbsolutePath().normalize())
        val key = OccurrenceKey.parse(args[1])
        val token = args[2]
        val fault = ChildFault.valueOf(args[3])
        when (val result = state.executor(fault).run(key, token)) {
            ExecuteResult.InvalidClaim -> exitProcess(65)
            is ExecuteResult.Committed -> emit(ResultEnvelope.encode(result.effect))
        }
    }

    private fun export(args: List<String>) {
        val options = Arguments(args, setOf("home", "file"))
        val state = RuntimeState.open(options.path("home"))
        val report = V1Codec().export(state.journal, state.effects, options.path("file"))
        emit(record("rows" to report.rows, "sha256" to report.sha256))
    }

    private fun restore(args: List<String>) {
        val options = Arguments(args, setOf("home", "file"), setOf("fault-before-publish"))
        val report = V1Codec().restore(options.path("file"), options.path("home")) {
            check(!options.flag("fault-before-publish")) { "injected fault before restore activation" }
        }
        emit(record("rows" to report.rows, "sha256" to report.sha256))
    }

    private fun zone(args: List<String>) {
        val options = Arguments(args, setOf("file"))
        val path = options.path("file")
        val text = readText(path, 256 * 1024)
        emit(V1Json.zone(V1Json.readZone(V1Json.objectText(text))))
    }

    /**
     * Verifies one standalone artifact without opening a state directory. Both digests are
     * recomputed from canonical text, which also works for a legacy v1 payload.
     */
    private fun checkZone(args: List<String>) {
        val options = Arguments(args, setOf("file"))
        val text = readText(options.path("file"), 256 * 1024)
        val encoded = V1Json.objectText(text)
        val snapshot = V1Json.readZone(encoded)
        val format = ZoneArtifactFormat.of(encoded.string("format"))
        emit(record(
            "format" to format.wire,
            "zoneId" to snapshot.zoneId,
            "version" to snapshot.version,
            "sha256" to snapshot.sha256,
            "rulesSha256" to snapshot.rulesSha256,
            "verified" to true,
        ))
    }

    private fun profile(args: List<String>) {
        val options = Arguments(args, setOf("file"))
        val config = options.value("file")?.let { RuntimeProfile.load(options.path("file")) } ?: RuntimeProfile()
        emit(config.toRecord())
    }

    private fun seed(args: List<String>) {
        val options = Arguments(args, setOf("file", "home"), setOf("canonical"))
        val expectedHome = !options.flag("canonical")
        require((options.value("home") != null) == expectedHome) { "seed needs either --home or --canonical" }
        val request = SeedView.decode(V1Json.objectText(readText(options.path("file"), 256 * 1024)))
        if (expectedHome) {
            val state = RuntimeState.open(options.path("home"))
            emit(SeedView.report(state.seed.install(request.pack, request.expected, state.now())))
        } else {
            emit(SeedView.encode(request))
        }
    }

    private fun loadProfile(options: Arguments): RuntimeProfile? =
        options.value("profile")?.let { RuntimeProfile.load(options.path("profile")) }

    private fun inspect(args: List<String>) {
        val options = Arguments(args, setOf("home"))
        val state = RuntimeState.open(options.path("home"))
        emit(state.observations.status())
    }

    private fun audit(args: List<String>) {
        val options = Arguments(args, setOf("home"))
        val state = RuntimeState.open(options.path("home"))
        emit(auditRecord(state.journal.audit(state.effects)))
    }

    private fun archiveReceipts(args: List<String>, exporting: Boolean) {
        val keys = if (exporting) setOf("file", "home") else setOf("file")
        val options = Arguments(args, keys)
        val archive = ReceiptArchive()
        val file = options.path("file")
        val result = if (exporting) {
            archive.write(RuntimeState.open(options.path("home")), file)
        } else {
            archive.check(file)
        }
        emit(result.toRecord())
    }

    private fun benchmark(args: List<String>) {
        val options = Arguments(args, setOf("home", "plans", "rows"))
        val plans = options.int("plans", 20_000, 1..20_000)
        val rows = options.int("rows", 100_000, 10..100_000)
        Benchmark(options.path("home"), plans, rows, emit).run()
    }
}

private fun emitRecord(record: JsonObject) {
    println(record)
    System.out.flush()
}

