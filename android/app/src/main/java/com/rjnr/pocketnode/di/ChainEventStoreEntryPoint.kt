package com.rjnr.pocketnode.di

import com.rjnr.pocketnode.data.events.ChainEventStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/**
 * Makes Hilt resolve [ChainEventStore] at compile time. The store has no injector yet, and an
 * unrequested binding is never checked: without a request, a missing piece of its chain (such as
 * the `EventDao` provider) only shows up when the first consumer is written. This entry point is
 * that request, so `:app:hiltJavaCompileDebug` fails if the chain breaks. Nothing calls it.
 */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface ChainEventStoreEntryPoint {
    fun chainEventStore(): ChainEventStore
}
