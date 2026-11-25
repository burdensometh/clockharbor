package clockharbor.service

import clockharbor.journal.record
import com.google.gson.JsonObject
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.sql.SQLException
import java.time.DateTimeException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class ClockHarborServer(
    private val state: RuntimeState,
    port: Int,
    private val tickMillis: Long = 1000,
    private val pageSize: Int = 128,
    private val pages: Int = 8,
) : AutoCloseable {
    private val server: HttpServer
    private val pool: ExecutorService
    private val timer: ScheduledExecutorService
    private val stopped = AtomicBoolean()
    private val routes = HttpRoutes(state, pageSize, pages)

    init {
        require(port in 0..65535 && tickMillis in 25..60_000 && pageSize in 1..512 && pages in 1..128) {
            "invalid server parameters"
        }
        server = HttpServer.create(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 64)
        pool = Executors.newVirtualThreadPerTaskExecutor()
        timer = Executors.newSingleThreadScheduledExecutor()
        server.executor = pool
        server.createContext("/") { exchange -> handle(exchange) }
    }

    val address: InetSocketAddress get() = server.address
    val url: String get() = "http://127.0.0.1:${address.port}"

    fun start() {
        server.start()
        if (!state.manual) {
            timer.scheduleWithFixedDelay({ tick() }, 0, tickMillis, TimeUnit.MILLISECONDS)
        }
    }

    private fun tick() {
        try {
            state.sweep.step(state.now(), pageSize, pages)
        } catch (error: Exception) {
            System.err.println("planner tick failed: ${error.message}")
        }
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            if (!exchange.remoteAddress.address.isLoopbackAddress) {
                respond(exchange, 403, record("error" to "loopback requests only"))
                return
            }
            val host = exchange.requestHeaders.getFirst("Host").orEmpty()
            if (host != "127.0.0.1" && host != "127.0.0.1:${address.port}") {
                respond(exchange, 400, record("error" to "numeric loopback Host is required"))
                return
            }
            val (status, body) = try {
                200 to routes.handle(exchange)
            } catch (error: HttpProblem) {
                error.status to record("error" to error.message)
            } catch (error: DateTimeException) {
                400 to record("error" to (error.message ?: "invalid timestamp"))
            } catch (error: IllegalArgumentException) {
                400 to record("error" to (error.message ?: "invalid request"))
            } catch (error: CharacterCodingException) {
                400 to record("error" to "invalid UTF-8")
            } catch (error: IllegalStateException) {
                409 to record("error" to (error.message ?: "state conflict"))
            } catch (error: SQLException) {
                if (error.errorCode == 5 || error.errorCode == 6) {
                    503 to record("error" to "journal busy")
                } else {
                    System.err.println("journal request failed: ${error.message}")
                    500 to record("error" to "journal failed")
                }
            } catch (error: Exception) {
                System.err.println("request failed: ${error.message}")
                500 to record("error" to "request failed")
            }
            respond(exchange, status, body)
        }
    }

    private fun respond(exchange: HttpExchange, status: Int, body: JsonObject) {
        val bytes = (body.toString() + "\n").toByteArray(UTF_8)
        exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.responseHeaders.add("X-Content-Type-Options", "nosniff")
        exchange.sendResponseHeaders(status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    override fun close() {
        if (!stopped.compareAndSet(false, true)) {
            return
        }
        timer.shutdownNow()
        server.stop(0)
        pool.shutdownNow()
    }
}
