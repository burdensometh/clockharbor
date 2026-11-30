package clockharbor.zones

/**
 * A v2 zone artifact keeps two independent identities:
 *
 *  - [sha256] is the legacy binding digest. It is derived from the canonical v1 text, which
 *    includes the zone ID and version. Revisions, revisions payloads and historical occurrence
 *    rows therefore keep pointing at exactly the same binding they were published against.
 *  - [rulesSha256] covers only the rules (coverage, initial offset and transitions). Two
 *    versions whose offsets happen to be identical share this digest but still retain their own
 *    binding digest because the version is part of [sha256].
 *
 * Both digests are verified from canonical text every time an artifact is read, so a v2
 * artifact can be checked on its own without opening a journal.
 */
enum class ZoneArtifactFormat(val wire: String) {
    V1("clockharbor-zone-v1"),
    V2("clockharbor-zone-v2"),
    ;

    companion object {
        fun of(wire: String): ZoneArtifactFormat =
            entries.firstOrNull { it.wire == wire }
                ?: throw IllegalArgumentException("unsupported zone format: $wire")
    }
}

class ZoneArtifact(val snapshot: ZoneSnapshot, val format: ZoneArtifactFormat) {
    val zoneId: String get() = snapshot.zoneId
    val version: String get() = snapshot.version
    val sha256: String get() = snapshot.sha256
    val rulesSha256: String get() = snapshot.rulesSha256

    companion object {
        fun of(snapshot: ZoneSnapshot): ZoneArtifact = ZoneArtifact(snapshot, ZoneArtifactFormat.V2)

        /**
         * Canonical rules text deliberately excludes the zone ID and version. It is the part of
         * an artifact that describes what the clock does, not which binding claims it.
         */
        fun rulesCanonical(snapshot: ZoneSnapshot): String = buildString {
            appendLine("clockharbor-zone-rules-v2")
            appendLine(snapshot.from)
            appendLine(snapshot.until)
            appendLine(snapshot.initialOffsetMinutes)
            for (transition in snapshot.transitions) {
                append(transition.at)
                append(' ')
                appendLine(transition.offsetMinutes)
            }
        }

        fun rulesDigest(snapshot: ZoneSnapshot): String = Digest.text(rulesCanonical(snapshot))
    }
}
