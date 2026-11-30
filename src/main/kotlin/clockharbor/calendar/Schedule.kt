package clockharbor.calendar

import java.time.LocalDateTime

enum class GapPolicy { SKIP, SHIFT_BY_GAP }
enum class FoldPolicy { EARLY, LATE, BOTH }
enum class LatenessMode { ALL, MAX_AGE }

/** Why a nominal label belongs to a revision. A label may carry both at once. */
enum class OccurrenceSource { CRON, EXPLICIT }

const val MAX_EXPLICIT_MINUTES = 64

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

data class ActionSpec(val id: String, val subject: String, val text: String) {
    init {
        require(id == "record") { "unknown controlled action: $id" }
        checkedId(subject, "action subject")
        require(text.length <= 1024 && '\u0000' !in text) { "action text exceeds its bound" }
        require(Charsets.UTF_8.newEncoder().canEncode(text)) { "action text is invalid Unicode" }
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
    val explicitMinutes: List<LocalDateTime> = emptyList(),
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
        require(explicitMinutes.size <= MAX_EXPLICIT_MINUTES) { "revision exceeds $MAX_EXPLICIT_MINUTES explicit minutes" }
        require(explicitMinutes.all { CivilTime.isMinute(CivilTime.millis(it)) }) {
            "explicit minutes must align to a minute"
        }
        require(explicitMinutes.toSet().size == explicitMinutes.size) { "revision repeats an explicit minute" }
    }

    /** Why [label] belongs to this revision: cron, an explicit minute, or both (empty if neither). */
    fun sources(label: LocalDateTime): Set<OccurrenceSource> {
        val matched = LinkedHashSet<OccurrenceSource>(2)
        if (cron.matches(label)) {
            matched += OccurrenceSource.CRON
        }
        if (label in explicitMinutes) {
            matched += OccurrenceSource.EXPLICIT
        }
        return matched
    }

    /** Labels ordered by nominal minute, merged from cron and explicit minutes without duplication. */
    fun labels(from: LocalDateTime, until: LocalDateTime): Sequence<LocalDateTime> = sequence {
        val explicit = explicitMinutes.filter { it >= from && it < until }.sorted().iterator()
        val cron = cron.between(from, until).iterator()
        var pendingExplicit: LocalDateTime? = if (explicit.hasNext()) explicit.next() else null
        var pendingCron: LocalDateTime? = if (cron.hasNext()) cron.next() else null
        while (true) {
            val next = when {
                pendingExplicit == null && pendingCron == null -> null
                pendingExplicit == null -> pendingCron
                pendingCron == null -> pendingExplicit
                pendingExplicit!! <= pendingCron!! -> pendingExplicit
                else -> pendingCron
            } ?: break
            if (next == pendingExplicit) {
                pendingExplicit = if (explicit.hasNext()) explicit.next() else null
            }
            if (next == pendingCron) {
                pendingCron = if (cron.hasNext()) cron.next() else null
            }
            yield(next)
        }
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
