package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * P32c: per-job state for Bedrock overflow routing, carried in the coroutine context so concurrent
 * jobs on one runner never see each other's bindings or budget gate.
 *
 * @param bindings all job bindings, for resolving overflow endpoints.
 * @param budgetGate per-model pre-call gate (P30a guard + hard cap); null means no cap.
 */
class OverflowJobContext(
    val bindings: List<VpsModelBinding>,
    val budgetGate: ((String) -> Boolean)?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OverflowJobContext>
}
