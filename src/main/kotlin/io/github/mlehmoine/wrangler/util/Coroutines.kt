package io.github.mlehmoine.wrangler.util

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob

/** A scope that ends with this one, or earlier when cancelled itself; one failed child doesn't end the others. */
fun CoroutineScope.childScope(): CoroutineScope = CoroutineScope(coroutineContext + SupervisorJob(coroutineContext[Job]))
