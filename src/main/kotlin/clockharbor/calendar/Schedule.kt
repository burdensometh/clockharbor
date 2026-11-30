package clockharbor.calendar

enum class GapPolicy { SKIP, SHIFT_BY_GAP }
enum class FoldPolicy { EARLY, LATE, BOTH }
enum class LatenessMode { ALL, MAX_AGE }

data class Lateness(val mode: LatenessMode, val maxAgeMillis: Long = 0) {
    init {
        require(
            (mode == LatenessMode.ALL && maxAgeMillis == 0L) ||
                (mode == LatenessMode.MAX_AGE && maxAgeMillis in 0..366 * DAY_MILLIS),
        ) { "invalid lateness policy" }
    }

    fun expired(due: Long, asOf: Long): Boolean {
        return mode == LatenessMode.MAX_AGE && due < asOf - maxAgeMillis
    }
}

data class RetryPolicy(val maxAttempts: Int, val delayMillis: Long) {
    init {
        require(maxAttempts in 1..16) { "maxAttempts must be 1–16" }
        require(delayMillis in 1..DAY_MILLIS) { "retry delay must be from 1 ms through 24 hours" }
    }

    fun nextAt(now: Long, attempt: Int): Long {
        check(attempt in 1..maxAttempts) { "attempt falls outside its revision retry policy" }
        return now + (delayMillis * (1L shl minOf(10, attempt - 1))).coerceAtMost(DAY_MILLIS)
    }
}

/**
 * Explicit parameter contract for the controlled record action.
 *
 * Version 1 is the frozen legacy contract: its parameters are exactly the
 * `id`, `subject` and `text` fields and its digest never mentions a contract
 * version. Every v1 archive ever produced therefore keeps its original
 * digest, occurrence binding, effect identity and receipt identity.
 *
 * Later versions carry their version in the canonical parameter encoding, so
 * two actions with identical `id`/`subject`/`text` under different contracts
 * are distinct bindings and can never share an effect or receipt.
 */
object ActionContract {
    const val LEGACY: Int = 1
    const val CURRENT: Int = 2
    val supported: Set<Int> = setOf(LEGACY, CURRENT)

    fun isSupported(version: Int): Boolean = version in supported

    fun requireSupported(version: Int): Int {
        require(isSupported(version)) { "unsupported record action contract version: $version" }
        return version
    }
}

data class ActionSpec(
    val id: String,
    val subject: String,
    val text: String,
    val contractVersion: Int = ActionContract.LEGACY,
) {
    /** Short alias for [contractVersion]. */
    val version: Int get() = contractVersion

    init {
        require(id == "record") { "unknown controlled action: $id" }
        require(contractVersion >= 1) { "record action contract version must be positive" }
        checkedId(subject, "action subject")
        require(text.length <= 1024 && '\u0000' !in text) { "action text exceeds its bound" }
        require(Charsets.UTF_8.newEncoder().canEncode(text)) { "action text is invalid Unicode" }
    }

    fun requireSupportedContract(): ActionSpec {
        ActionContract.requireSupported(contractVersion)
        return this
    }
}

data class RevisionDraft(
    val scheduleId: String,
    val expectedRevision: Int,
    val effectiveAt: Long,
    val cron: Cron,
    val zoneId: String,
    val zoneVersion: String,
    val zoneSha256: String,
    val gapPolicy: GapPolicy,
    val foldPolicy: FoldPolicy,
    val lateness: Lateness,
    val action: ActionSpec,
    val retry: RetryPolicy,
) {
    init {
        checkedId(scheduleId, "schedule ID")
        require(expectedRevision in 0 until Int.MAX_VALUE) { "invalid expected revision" }
        require(CivilTime.isMinute(effectiveAt)) { "revision activation must align to a minute" }
        require(effectiveAt in CivilTime.firstInstant.toEpochMilli() until CivilTime.endInstant.toEpochMilli()) {
            "revision activation is outside the v1 time domain"
        }
        require(zoneId.length in 1..80 && zoneId.split("/").all { validZonePart(it) }) {
            "invalid zone ID"
        }
        checkedId(zoneVersion, "zone version")
        require(isDigest(zoneSha256)) { "zone digest must be lowercase SHA-256" }
    }
}

fun validZonePart(value: String): Boolean {
    return value.length in 1..40 &&
        value.first() in ('A'..'Z') + ('a'..'z') &&
        value.all { it.isLetterOrDigit() && it.code < 128 || it == '_' || it == '-' || it == '+' }
}

fun isDigest(value: String): Boolean {
    return value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }
}

data class Revision(
    val draft: RevisionDraft,
    val number: Int,
    val publication: Long,
    val actionSha256: String,
) {
    val scheduleId: String get() = draft.scheduleId
    val effectiveAt: Long get() = draft.effectiveAt
}

data class RevisionSlice(val revision: Revision, val from: Long, val until: Long) {
    init {
        require(from < until) { "revision slice must have a nonempty interval" }
    }
}
