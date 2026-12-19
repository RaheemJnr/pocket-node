package com.rjnr.pocketnode.core.format

/**
 * en-US amount symbols for tests that pin English output. Human formatters take a locale with
 * no default, so a test that means "the en-US form" says so through this value.
 */
internal val EN_US_AMOUNTS: AmountLocale = requireNotNull(AmountLocale.of(".", ",", "0"))
