package clockharbor.executor

import clockharbor.claims.ClaimWork
import clockharbor.claims.Claims
import clockharbor.claims.EffectReceipt
import clockharbor.journal.Effects
import clockharbor.journal.V1Json
import clockharbor.journal.fields
import clockharbor.journal.record
import clockharbor.journal.string
import clockharbor.planner.OccurrenceKey
import com.google.gson.JsonObject

sealed interface ExecuteResult {
    data object InvalidClaim : ExecuteResult
    data class Committed(val effect: EffectReceipt) : ExecuteResult
}

enum class ChildFault { NONE, BEFORE_EFFECT, AFTER_EFFECT }

class ExecuteAction(
    private val claims: Claims,
    private val effects: Effects,
    private val actualNow: () -> Long = System::currentTimeMillis,
    private val beforeEffect: (ClaimWork) -> Unit = {},
    private val afterEffect: (EffectReceipt) -> Unit = {},
) {
    fun run(key: OccurrenceKey, token: String): ExecuteResult {
        val receipt = claims.withAuthorization(key, token) { authorized ->
            beforeEffect(authorized)
            effects.commit(
                authorized.occurrence.key, authorized.revision.draft.action, authorized.occurrence.actionSha256, actualNow,
            )
        } ?: return ExecuteResult.InvalidClaim
        afterEffect(receipt)
        return ExecuteResult.Committed(receipt)
    }
}

object ResultEnvelope {
    private val keys = setOf("format", "key", "receiptId")

    fun encode(effect: EffectReceipt): JsonObject =
        record("format" to "clockharbor-worker-v1", "key" to effect.key.external(), "receiptId" to effect.receiptId)

    fun decode(text: String, expected: OccurrenceKey): String {
        val value = V1Json.objectText(text).fields(keys)
        require(value.string("format") == "clockharbor-worker-v1") { "invalid worker result format" }
        require(OccurrenceKey.parse(value.string("key")) == expected) { "worker result belongs to another occurrence" }
        val receipt = value.string("receiptId")
        require(clockharbor.calendar.isDigest(receipt)) { "worker result has an invalid receipt ID" }
        return receipt
    }
}
