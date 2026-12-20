package com.suarez.coder.vps.routing

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * Identifies the job that issues an LLM call. [ModelRateBudgetScheduler] keeps failover pins per job, so one job's
 * 429 pin never redirects another job that runs on the same runner. The runner installs this element for each job.
 */
class JobPinScope(
    val jobId: String,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<JobPinScope>
}
