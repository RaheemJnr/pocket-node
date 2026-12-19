package com.rjnr.pocketnode.data.price

/**
 * The one HTTP call the price lookup needs: GET [url] and return the response body as text.
 *
 * Android implements it on the app's Ktor client, iOS on URLSession. The body is returned
 * whatever the status code, as Ktor's default (non-throwing) client does; an error page simply
 * fails to parse and the next provider is tried. Throw on a transport failure.
 *
 * ## Blocking, not suspending
 *
 * Swift cannot implement a Kotlin `suspend` function (the same reason
 * [com.rjnr.pocketnode.data.gateway.LightClientApi] is blocking), so [get] blocks until the
 * response arrives. [PriceService] always calls it off the main thread, on its `httpContext`;
 * an implementation must never be called from the main thread or the main actor.
 */
fun interface PriceHttp {
    @Throws(Exception::class)
    fun get(url: String): String
}
