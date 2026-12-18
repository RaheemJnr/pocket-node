package com.rjnr.pocketnode.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class IosRuntimeTest {
    @Test fun ioContextIsDispatchersIoAndNotDefault() {
        assertSame(Dispatchers.IO, IosRuntime.ioContext[ContinuationInterceptor])
        assertSame(Dispatchers.IO, IosRuntime.ioDispatcher)
        assertNotEquals<Any?>(SharedRuntime.defaultContext[ContinuationInterceptor], IosRuntime.ioContext[ContinuationInterceptor])
    }

    @Test fun workInTheProvidedContextRunsOnIt() = runBlocking {
        val interceptor = withContext(IosRuntime.ioContext) { currentInterceptor() }
        assertEquals<Any?>(Dispatchers.IO, interceptor)
    }

    private suspend fun currentInterceptor(): Any? =
        kotlin.coroutines.coroutineContext[ContinuationInterceptor]
}
