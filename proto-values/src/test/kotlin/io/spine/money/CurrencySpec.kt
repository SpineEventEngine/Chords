/*
 * Copyright 2026, TeamDev. All rights reserved.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Redistribution and use in source and/or binary forms, with or without
 * modification, must retain the above copyright notice and the following
 * disclaimer.
 *
 * THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS
 * "AS IS" AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT
 * LIMITED TO, THE IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR
 * A PARTICULAR PURPOSE ARE DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT
 * OWNER OR CONTRIBUTORS BE LIABLE FOR ANY DIRECT, INDIRECT, INCIDENTAL,
 * SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES (INCLUDING, BUT NOT
 * LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES; LOSS OF USE,
 * DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON ANY
 * THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
 * (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
 * OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
 */

package io.spine.money

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.spine.chords.proto.value.money.identifyCurrency
import io.spine.money.Currencies.CAD
import io.spine.money.Currencies.EUR
import io.spine.money.Currencies.GBP
import io.spine.money.Currencies.JPY
import io.spine.money.Currencies.USD
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * Covers currency identification from the symbol at the start of a monetary amount.
 */
@DisplayName("`Currency` should")
internal class CurrencySpec {

    /**
     * The built-in provider distinguishes the Canadian dollar from the unqualified dollar sign.
     */
    @ParameterizedTest(name = "{0} identifies {1}")
    @MethodSource("amounts")
    fun `match the leading currency symbol`(amount: String, expected: Currency) {
        identifyCurrency(amount) shouldBe expected
    }

    /**
     * A missing amount cannot identify a currency.
     */
    @ParameterizedTest
    @ValueSource(strings = ["", "  "])
    fun `reject blank input`(amount: String) {
        shouldThrow<IllegalArgumentException> { identifyCurrency(amount) }
    }

    /**
     * A symbol that the provider does not recognize leaves the currency unknown.
     */
    @Test
    fun `leave an unknown symbol unmatched`() {
        identifyCurrency("?10") shouldBe null
    }

    /**
     * Supplies the built-in provider's English symbols and their expected currencies.
     */
    companion object {

        /**
         * Includes a multi-character symbol and surrounding whitespace.
         */
        @JvmStatic
        fun amounts(): List<Arguments> = listOf(
            Arguments.of("$10", USD),
            Arguments.of("€5", EUR),
            Arguments.of("  CA$1  ", CAD),
            Arguments.of("£2", GBP),
            Arguments.of("¥3", JPY)
        )
    }
}
