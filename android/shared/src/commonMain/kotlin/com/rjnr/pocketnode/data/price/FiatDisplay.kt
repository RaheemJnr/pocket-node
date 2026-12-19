package com.rjnr.pocketnode.data.price

import com.rjnr.pocketnode.core.format.fiatCents
import com.rjnr.pocketnode.data.gateway.models.NetworkType

/**
 * Whether the balance's fiat line is shown at all. Only on mainnet: testnet CKB has no market
 * price, and pricing it at the mainnet rate would show a value the coins do not have. Hidden
 * as well when the user turned the price service off.
 */
fun isFiatShown(network: NetworkType, priceServiceEnabled: Boolean): Boolean =
    priceServiceEnabled && network == NetworkType.MAINNET

/**
 * The fiat value of [shannons] at [price] in cents on mainnet, or null on testnet, without a
 * price, or when [fiatCents] rejects the inputs.
 */
fun fiatCentsFor(network: NetworkType, shannons: Long, price: Double?): Long? {
    if (network != NetworkType.MAINNET || price == null) return null
    return fiatCents(shannons, price)
}
