package com.suarez.coder.vps.routing

import com.suarez.coder.vps.VpsModelBinding
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * P32c: per-job state for Bedrock overflow routing, carried in the coroutine context so concurrent
 * jobs on one runner never see each other's bindings or budget gate.
 *
 * @param bindings all job bindings, for resolving overflow endpoints.
 * @param jobId the job id. The rate scheduler keys 429 failover pins by it (P2-3), so one job's pin never reroutes another.
 * @param budgetGate per-model pre-call gate (P30a guard + hard cap); null means no cap.
 */
class OverflowJobContext(
    val bindings: List<VpsModelBinding>,
    val jobId: String = "",
    val budgetGate: ((String) -> Boolean)?,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OverflowJobContext>
}
