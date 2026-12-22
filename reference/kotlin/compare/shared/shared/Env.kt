package shared

import ballarch.Store
import ballarch.Time
import java.io.Serializable
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Everything that a version of the program gets from outside. Each version is one function from this to a request handler. */
class Env(
    val store: Store = Store.None,
    val time: Time = Time.System(),
    val executor: Executor = Executors.newVirtualThreadPerTaskExecutor(),
    val mailer: Mailer = Mailer { _, _ -> true },
    val threshold: Long = 10_000,
    val onFault: (String, Throwable) -> Unit = { where, e -> System.err.println("$where: $e") },
)

const val DAY = 86_400_000L
const val DAILY_LIMIT = 5_000L
const val FEE = 1L
const val FEES = "fees"

/** The month of a time in milliseconds, as `2026-12`. */
fun month(at: Long): String = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).toLocalDate().toString().take(7)

data class Mail(val to: String, val text: String) : Serializable

/**
 * The mail service. It answers whether it accepted the mail, and throws if there was no answer, in which case the mail may
 * have been sent. For a day it remembers the [key][send] and does not send a second mail for it.
 */
fun interface Mailer { fun send(mail: Mail, key: String): Boolean }
