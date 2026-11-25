package clockharbor.journal

import clockharbor.calendar.ActionSpec
import clockharbor.claims.EffectReceipt
import clockharbor.planner.OccurrenceKey
import clockharbor.zones.Digest
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.ResultSet

class Effects(val home: Path) {
    private val file = home.resolve("effects.sqlite")
    private val sqlite = Sqlite(file, EFFECTS_ID, effectsSchema)

    fun initialize() = sqlite.initialize()

    fun open() {
        check(Files.isRegularFile(file)) { "effect ledger does not exist at $home" }
        sqlite.initialize()
    }

    fun find(key: OccurrenceKey): EffectReceipt? =
        sqlite.read { db -> db.one("SELECT * FROM effects WHERE occurrence_key=?", key.external(), read = ::effectRow) }

    fun commit(key: OccurrenceKey, action: ActionSpec, digest: String, actualNow: () -> Long): EffectReceipt {
        require(V1Json.actionDigest(action) == digest) { "action does not match its bound digest" }
        return sqlite.write { db ->
            val current = db.one("SELECT * FROM effects WHERE occurrence_key=?", key.external(), read = ::effectRow)
            if (current != null) {
                check(matches(current, action, digest)) { "previous effect conflicts with action for ${key.external()}" }
                return@write current
            }
            val effect = EffectReceipt(key, receiptID(key, digest), digest, actualNow(), action.subject, action.text)
            requireRuntimeClock(effect.firedAt)
            check(db.update(
                "INSERT INTO effects VALUES(?,?,?,?,?,?)",
                key.external(), effect.receiptId, digest, effect.firedAt, action.subject, action.text,
            ) == 1)
            effect
        }
    }

    fun matches(effect: EffectReceipt, action: ActionSpec, digest: String): Boolean {
        return effect.actionSha256 == digest && effect.receiptId == receiptID(effect.key, digest) &&
            effect.subject == action.subject && effect.text == action.text
    }

    internal fun <T> exclusive(action: (Connection) -> T): T = sqlite.write(action)

    companion object {
        internal fun receiptID(key: OccurrenceKey, digest: String): String =
            Digest.text("clockharbor-effect-v1\n${key.external()}\n$digest")
    }
}

internal fun effectRow(row: ResultSet): EffectReceipt {
    return EffectReceipt(
        OccurrenceKey.parse(row.getString("occurrence_key")), row.getString("receipt_id"),
        row.getString("action_digest"), row.getLong("fired_at"), row.getString("subject"), row.getString("effect_text"),
    )
}
