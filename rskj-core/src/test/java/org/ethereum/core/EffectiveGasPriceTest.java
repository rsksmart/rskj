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
package org.ethereum.core;

import co.rsk.core.Coin;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

import static org.ethereum.core.Rskip545TestSupport.minimalAuthorization;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The price a transaction pays per unit of gas, resolved against the base fee of the block it runs in: Rootstock's
 * base fee is the block's minimum gas price (RSKIP-412), and Type 2 and Type 4 carry fee caps rather than a price
 * (RSKIP-546).
 */
class EffectiveGasPriceTest {

    private static final Coin BASE_FEE = Coin.valueOf(10);
    private static final byte[] NONCE = BigInteger.ONE.toByteArray();
    private static final byte[] GAS_LIMIT = BigInteger.valueOf(21000).toByteArray();
    private static final String RECEIVE_ADDRESS = "0000000000000000000000000000000000000001";
    private static final byte CHAIN_ID = 33;

    private final BlockFactory blockFactory = new BlockFactory(ActivationConfigsForTest.all());

    @Test
    void type2PaysTheWholeTipOnTopOfTheBaseFee() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(300));

        assertEquals(Coin.valueOf(110), tx.effectiveGasPrice(BASE_FEE));
    }

    @Test
    void type2IsCappedByMaxFeePerGas() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(105));

        assertEquals(Coin.valueOf(105), tx.effectiveGasPrice(BASE_FEE));
    }

    @Test
    void type2PaysMaxFeePerGasExactlyWhenTheTipFillsItUp() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(110));

        assertEquals(Coin.valueOf(110), tx.effectiveGasPrice(BASE_FEE));
    }

    @Test
    void type2PaysTheTipAloneWhereThereIsNoBaseFee() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(300));

        assertEquals(Coin.valueOf(100), tx.effectiveGasPrice(Coin.ZERO));
    }

    @Test
    void type4ResolvesLikeType2() {
        Transaction tx = feeCapped(TransactionType.TYPE_4, Coin.valueOf(100), Coin.valueOf(300));

        assertEquals(Coin.valueOf(110), tx.effectiveGasPrice(BASE_FEE));
    }

    /** The fee table of RSKIP-546, which RSKIP-545 applies to Type 4 as well. */
    @ParameterizedTest
    @CsvSource({
            "TYPE_2,   60000000, 1060000000",
            "TYPE_2, 1500000000, 2000000000",
            "TYPE_4,   60000000, 1060000000",
            "TYPE_4, 1500000000, 2000000000"
    })
    void feeCappedTypesPayThePricesOfTheRskip546FeeTable(TransactionType type, long minimumGasPrice, long expectedPrice) {
        Transaction tx = feeCapped(type, Coin.valueOf(1_000_000_000L), Coin.valueOf(2_000_000_000L));

        assertEquals(Coin.valueOf(expectedPrice), tx.effectiveGasPrice(Coin.valueOf(minimumGasPrice)));
    }

    @Test
    void legacyStatesItsPriceAndTheBaseFeeDoesNotEnter() {
        Transaction tx = priced(TransactionType.LEGACY, Coin.valueOf(50));

        assertEquals(Coin.valueOf(50), tx.effectiveGasPrice(BASE_FEE));
    }

    @Test
    void type1StatesItsPriceAndTheBaseFeeDoesNotEnter() {
        Transaction tx = priced(TransactionType.TYPE_1, Coin.valueOf(50));

        assertEquals(Coin.valueOf(50), tx.effectiveGasPrice(BASE_FEE));
    }

    @Test
    void aBlocksMinimumGasPriceIsTheBaseFeeToResolveAgainst() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(300));

        assertEquals(Coin.valueOf(110), tx.effectiveGasPrice(blockWithMinimumGasPrice(BASE_FEE).getMinimumGasPrice()));
        assertEquals(Coin.valueOf(140),
                tx.effectiveGasPrice(blockWithMinimumGasPrice(Coin.valueOf(40)).getMinimumGasPrice()));
    }

    /**
     * What a transaction with no block reports: the cap it committed to, which unlike the effective price does not
     * move with the base fee.
     */
    @Test
    void feeCappedTypesReportMaxFeePerGasAsTheirCeiling() {
        Transaction type2 = feeCapped(Coin.valueOf(100), Coin.valueOf(300));
        Transaction type4 = feeCapped(TransactionType.TYPE_4, Coin.valueOf(100), Coin.valueOf(300));

        assertEquals(Coin.valueOf(300), type2.getGasPrice());
        assertEquals(Coin.valueOf(300), type4.getGasPrice());
    }

    @Test
    void typesThatStateAPriceReportItAsTheirCeiling() {
        assertEquals(Coin.valueOf(50), priced(TransactionType.LEGACY, Coin.valueOf(50)).getGasPrice());
        assertEquals(Coin.valueOf(50), priced(TransactionType.TYPE_1, Coin.valueOf(50)).getGasPrice());
    }

    /**
     * The balance checks reserve {@code gasLimit * getGasPrice()} while execution charges
     * {@code gasLimit * effectiveGasPrice(baseFee)}, so the ceiling must never fall below the price charged, at
     * any base fee. Otherwise a transaction could be charged more than it was checked for.
     */
    @Test
    void theCeilingIsNeverBelowThePriceCharged() {
        Transaction tx = feeCapped(Coin.valueOf(100), Coin.valueOf(300));

        for (long baseFee : new long[]{0, 10, 199, 200, 201, 1_000}) {
            assertTrue(tx.getGasPrice().compareTo(tx.effectiveGasPrice(Coin.valueOf(baseFee))) >= 0,
                    "ceiling fell below the charged price at base fee " + baseFee);
        }
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void aDecodedDynamicFeeTransactionKeepsItsBytesHashSenderAndPrices(TransactionType type) {
        Transaction signed = feeCapped(type, Coin.valueOf(100), Coin.valueOf(300));
        signed.sign(new ECKey().getPrivKeyBytes());

        Transaction decoded = Transaction.fromRaw(signed.getEncoded());

        assertArrayEquals(signed.getEncoded(), decoded.getEncoded());
        assertEquals(signed.getHash(), decoded.getHash());
        assertEquals(signed.getSender(), decoded.getSender());
        assertNull(decoded.getDecodedGasPrice());
        assertEquals(Coin.valueOf(300), decoded.getGasPrice());
        assertEquals(Coin.valueOf(110), decoded.effectiveGasPrice(BASE_FEE));
    }

    private Transaction feeCapped(Coin maxPriorityFeePerGas, Coin maxFeePerGas) {
        return feeCapped(TransactionType.TYPE_2, maxPriorityFeePerGas, maxFeePerGas);
    }

    private Transaction feeCapped(TransactionType type, Coin maxPriorityFeePerGas, Coin maxFeePerGas) {
        TransactionBuilder builder = baseBuilder(type)
                .maxPriorityFeePerGas(maxPriorityFeePerGas)
                .maxFeePerGas(maxFeePerGas);

        if (type == TransactionType.TYPE_4) {
            builder.authorizationList(List.of(minimalAuthorization(CHAIN_ID)));
        }

        return builder.build();
    }

    private Transaction priced(TransactionType type, Coin gasPrice) {
        return baseBuilder(type).gasPrice(gasPrice).build();
    }

    private TransactionBuilder baseBuilder(TransactionType type) {
        return Transaction.builder()
                .nonce(NONCE)
                .gasLimit(GAS_LIMIT)
                .receiveAddress(RECEIVE_ADDRESS)
                .value(Coin.ZERO)
                .data(new byte[0])
                .chainId(CHAIN_ID)
                .type(type);
    }

    private Block blockWithMinimumGasPrice(Coin minimumGasPrice) {
        BlockHeader header = blockFactory.getBlockHeaderBuilder()
                .setNumber(1)
                .setMinimumGasPrice(minimumGasPrice)
                .build();

        return blockFactory.newBlock(header, Collections.emptyList(), Collections.emptyList());
    }
}
