package ballarch

import java.io.Serializable

/** What is known about a call. Silence is [Unknown], never a failure, except for a `Read` (rule B6). */
sealed interface Outcome<out A> : Serializable

/** The effect happened. */
data class Done<out A>(val value: A) : Outcome<A>

/** There is evidence that the effect did not happen. [retry] says that another attempt may succeed. */
data class NotDone(val reason: Any?, val retry: Boolean = false) : Outcome<Nothing>

/** The effect may have happened. */
data class Unknown(val reason: Any?) : Outcome<Nothing>

/** What a follow-up step receives: what the call was [about], and its [outcome]. */
data class Answer<out T, out A>(val about: T, val outcome: Outcome<A>) : Serializable

/** One attempt of a call, as the port sees it. The [id] is the same for all attempts; [millisLeft] is the time until the deadline. */
class Call<out Q>(val id: Long, val request: Q, val key: String?, val attempt: Int, val millisLeft: Long)

/**
 * A way to touch a cell that this Ball does not own: a payment, a mail, a motor, another Ball.
 *
 * [access] is what the target does with a request, and it decides whether a silent attempt may be repeated: a `Read`
 * and a `Set` may; a `Merge` may if [repeats]; anything else only within [keyForMillis], the time for which the target
 * recognizes the key of a call, also before it refuses one, counted from the commit that made the call. [lingerMillis] is
 * how long a request may still arrive, counted from the moment when [send] is called: a repeat that could arrive after the
 * key is forgotten is not sent, and the next call to a target waits for an attempt that got no answer. [lookup] asks the
 * target what became of a call, and may say [NotDone] only if the effect can no longer happen. A call ends [withinMillis]
 * after it was made, unless the step says otherwise, or later if it still waits for an earlier call to the same target. If
 * [send] throws, the attempt got no answer.
 */
class Port<Q, A>(
    internal val name: String,
    internal val access: Access,
    internal val withinMillis: Long = 30_000,
    internal val repeats: Boolean = access == Access.Read || access == Access.Set,
    internal val keyForMillis: Long = 0,
    internal val lingerMillis: Long = 0,
    internal val lookup: ((Call<Q>) -> Outcome<A>)? = null,
    internal val send: (Call<Q>) -> Outcome<A>,
) {
    init {
        require(name.isNotEmpty()) { "a port needs a name" }
        require(access != Access.Update || !repeats) { "an update is not repeatable; declare keyForMillis instead" }
    }

    /** Whether an attempt that is sent at [now] arrives while the target knows the key. Then the ones before it did, too. */
    internal fun keyed(call: CallRecord, now: Long) = call.key != null && keyForMillis > 0 && now later lingerMillis <= call.since later keyForMillis
    internal fun repeatable(call: CallRecord, now: Long) = repeats || keyed(call, now)
}

/** This moment plus [millis]; `Long.MAX_VALUE` stands for ever. */
internal infix fun Long.later(millis: Long): Long = (this + millis).let { if (millis > 0 && it < this) Long.MAX_VALUE else it }

/** An open call or timer. It is a cell of the Ball until its follow-up commits. */
internal data class CallRecord(
    val port: String, val then: String, val request: Any?, val about: Any?, val key: String?, val to: Any?,
    val since: Long, val until: Long, val sent: Boolean = false, val outcome: Outcome<Any?>? = null,
) : Serializable
