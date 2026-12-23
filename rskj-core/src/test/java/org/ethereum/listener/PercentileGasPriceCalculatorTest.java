/*
 * This file is part of RskJ
 * Copyright (C) 2026 RSK Labs Ltd.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program. If not, see <http://www.gnu.org/licenses/>.
 */
package org.ethereum.listener;

import co.rsk.core.Coin;
import org.ethereum.core.Block;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PercentileGasPriceCalculatorTest {

    private static final int WINDOW_SIZE = 512;

    @Test
    void dynamicFeeTxsAreTrackedAtThePriceTheyPay() {
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_2)
                .chainId((byte) 33)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress("0000000000000000000000000000000000000001")
                .value(Coin.ZERO)
                .data(new byte[0])
                .maxPriorityFeePerGas(Coin.valueOf(5))
                .maxFeePerGas(Coin.valueOf(30))
                .build();
        Block block = mock(Block.class);
        when(block.getMinimumGasPrice()).thenReturn(Coin.valueOf(10));
        when(block.getTransactionsList()).thenReturn(Collections.nCopies(WINDOW_SIZE, tx));
        PercentileGasPriceCalculator calculator = new PercentileGasPriceCalculator();

        calculator.onBlock(block, Collections.emptyList());

        // the minimum gas price of 10 plus the tip of 5, under the maxFeePerGas of 30
        assertEquals(Optional.of(Coin.valueOf(15)), calculator.getGasPrice());
    }
}
