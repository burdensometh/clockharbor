package clockharbor.executor

import clockharbor.calendar.checkedId
import clockharbor.claims.ClaimWork
import clockharbor.claims.Claims
import clockharbor.claims.CompletionResult
import clockharbor.claims.WorkOutcome
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

data class WorkerOptions(
    val name: String,
    val leaseMillis: Long = 10_000,
    val timeoutMillis: Long = 30_000,
    val childFault: ChildFault = ChildFault.NONE,
) {
    init {
        checkedId(name, "worker ID")
        require(leaseMillis in 500..300_000) { "worker lease must be 500 ms through 5 minutes" }
        require(timeoutMillis in 100..300_000) { "worker timeout must be 100 ms through 5 minutes" }
    }
}

data class WorkerResult(val work: ClaimWork, val process: ProcessObservation, val completion: CompletionResult)

data class ProcessObservation(
    val outcome: WorkOutcome,
    val exitCode: Int?,
    val runtimeMillis: Long,
)

class Worker(
    private val home: Path,
    private val claims: Claims,
    private val launch: (List<String>, Path, Path) -> Process = ::launchProcess,
    private val monotonicNanos: () -> Long = System::nanoTime,
    private val afterProcess: (ProcessObservation) -> Unit = {},
) {
    fun once(options: WorkerOptions): WorkerResult? {
        val work = claims.acquire(options.name, options.leaseMillis) ?: return null
        val observation = start(work, options)
        afterProcess(observation)
        val complete = claims.complete(work.claim.key, work.claim.token, observation.outcome)
        return WorkerResult(work, observation, complete)
    }

    private fun start(work: ClaimWork, options: WorkerOptions): ProcessObservation {
        val folder = home.resolve(".worker-tmp")
        Files.createDirectories(folder)
        val output = Files.createTempFile(folder, "worker-", ".out")
        val errors = Files.createTempFile(folder, "worker-", ".err")
        val start = monotonicNanos()
        var process: Process? = null
        try {
            val argv = javaCommand(home, work, options.childFault)
            val child = try {
                launch(argv, output, errors)
            } catch (failure: IOException) {
                return observation(WorkOutcome.NoEffect("cannot-launch-worker"), null, start)
            }
            process = child
            child.outputStream.close()
            val waitMillis = (options.leaseMillis / 3).coerceIn(100, 1000)
            val limitNanos = start + options.timeoutMillis * 1_000_000
            while (true) {
                val remaining = TimeUnit.NANOSECONDS.toMillis(limitNanos - monotonicNanos())
                if (remaining <= 0) {
                    return stopUnknown(child, "worker-timeout", start)
                }
                if (child.waitFor(minOf(waitMillis, remaining), TimeUnit.MILLISECONDS)) {
                    return readResult(work, child.exitValue(), output, start)
                }
                if (claims.renew(work.claim.key, work.claim.token, options.leaseMillis) == null) {
                    return stopUnknown(child, "claim-fenced-during-execution", start)
                }
            }
        } finally {
            if (process?.isAlive == true) {
                process.destroyForcibly()
                process.waitFor(2, TimeUnit.SECONDS)
            }
            Files.deleteIfExists(output)
            Files.deleteIfExists(errors)
        }
    }

    private fun readResult(work: ClaimWork, exitCode: Int, path: Path, start: Long): ProcessObservation {
        if (exitCode == 65 || exitCode == 66) {
            return observation(WorkOutcome.NoEffect(if (exitCode == 65) "worker-start-fenced" else "fault-before-effect"), exitCode, start)
        }
        if (exitCode != 0) {
            return observation(WorkOutcome.Uncertain("worker-exited-$exitCode"), exitCode, start)
        }
        if (Files.size(path) > 4096) {
            return observation(WorkOutcome.Uncertain("worker-result-too-large"), exitCode, start)
        }
        val output = Files.readString(path, StandardCharsets.UTF_8)
        val receiptId = try {
            ResultEnvelope.decode(output.trim(), work.claim.key)
        } catch (error: Exception) {
            return observation(WorkOutcome.Uncertain("invalid-worker-result"), exitCode, start)
        }
        return observation(WorkOutcome.Reported(receiptId), exitCode, start)
    }

    private fun stopUnknown(child: Process, reason: String, start: Long): ProcessObservation {
        child.destroyForcibly()
        val finished = child.waitFor(2, TimeUnit.SECONDS)
        return observation(WorkOutcome.Uncertain(reason), if (finished) child.exitValue() else null, start)
    }

    private fun observation(outcome: WorkOutcome, exit: Int?, start: Long): ProcessObservation {
        return ProcessObservation(outcome, exit, TimeUnit.NANOSECONDS.toMillis(monotonicNanos() - start))
    }
}

private fun javaCommand(home: Path, work: ClaimWork, fault: ChildFault): List<String> {
    val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
    return listOf(
        java, "-XX:ActiveProcessorCount=2", "-cp", System.getProperty("java.class.path"), "clockharbor.service.MainKt",
        "worker-exec", home.toAbsolutePath().normalize().toString(),
        work.claim.key.external(), work.claim.token, fault.name,
    )
}

private fun launchProcess(argv: List<String>, output: Path, errors: Path): Process {
    Files.newOutputStream(output, StandardOpenOption.TRUNCATE_EXISTING).close()
    return ProcessBuilder(argv)
        .redirectInput(ProcessBuilder.Redirect.PIPE)
        .redirectOutput(output.toFile())
        .redirectError(errors.toFile())
        .start()
}
