/*
 * This file is part of RskJ
 * Copyright (C) 2017 RSK Labs Ltd.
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

package co.rsk.validators;

import co.rsk.core.Coin;
import co.rsk.crypto.Keccak256;
import org.ethereum.core.Block;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Created by mario on 26/12/16.
 */
class TxsMinGasPriceValidatorTest {

    private static final Coin BLOCK_MGP = Coin.valueOf(10);

    /** A mocked block whose minimum gas price is {@code mgp}, the floor the rule checks every transaction against. */
    private static Block blockWithMinimumGasPrice(Coin mgp) {
        Block block = Mockito.mock(Block.class);
        Mockito.when(block.getMinimumGasPrice()).thenReturn(mgp);
        return block;
    }

    @Test
    void blockWithEmptyTxList() {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        Mockito.when(block.getTransactionsList()).thenReturn(new ArrayList<>());
        TxsMinGasPriceRule tmgpv = new TxsMinGasPriceRule();

        Assertions.assertTrue(tmgpv.isValid(block));
    }

    @Test
    void blockWithNullMGP() {
        Block block = Mockito.mock(Block.class);
        TxsMinGasPriceRule tmgpv = new TxsMinGasPriceRule();

        Assertions.assertFalse(tmgpv.isValid(block));
    }

    @Test
    void blockWithAllValidTx() {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        List<Transaction> txs = buildTxList(10, 0, BLOCK_MGP);
        Mockito.when(block.getTransactionsList()).thenReturn(txs);

        TxsMinGasPriceRule tmgpv = new TxsMinGasPriceRule();

        Assertions.assertTrue(tmgpv.isValid(block));
    }

    @Test
    void blockWithAllInvalidTx() {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        List<Transaction> txs = buildTxList(0, 10, BLOCK_MGP);
        Mockito.when(block.getTransactionsList()).thenReturn(txs);

        TxsMinGasPriceRule tmgpv = new TxsMinGasPriceRule();

        Assertions.assertFalse(tmgpv.isValid(block));
    }

    @Test
    void blockWithSomeInvalidTx() {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        List<Transaction> txs = buildTxList(10, 10, BLOCK_MGP);
        Mockito.when(block.getTransactionsList()).thenReturn(txs);

        TxsMinGasPriceRule tmgpv = new TxsMinGasPriceRule();

        Assertions.assertFalse(tmgpv.isValid(block));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void blockWithADynamicFeeTxWhoseMaxFeePerGasIsUnderTheMgpIsInvalid(TransactionType type) {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        Transaction tx = dynamicFeeTx(type, Coin.valueOf(5), BLOCK_MGP.subtract(Coin.valueOf(1)));
        Mockito.when(block.getTransactionsList()).thenReturn(Collections.singletonList(tx));

        Assertions.assertFalse(new TxsMinGasPriceRule().isValid(block));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void blockWithADynamicFeeTxWhoseMaxFeePerGasEqualsTheMgpIsValidAndPaysTheMgp(TransactionType type) {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        Transaction tx = dynamicFeeTx(type, Coin.valueOf(5), BLOCK_MGP);
        Mockito.when(block.getTransactionsList()).thenReturn(Collections.singletonList(tx));

        Assertions.assertTrue(new TxsMinGasPriceRule().isValid(block));
        Assertions.assertEquals(BLOCK_MGP, tx.effectiveGasPrice(BLOCK_MGP), "maxFeePerGas leaves no room for a tip");
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void blockWithADynamicFeeTxWhoseTipIsUnderTheMgpIsValid(TransactionType type) {
        Block block = blockWithMinimumGasPrice(BLOCK_MGP);
        Transaction tx = dynamicFeeTx(type, Coin.valueOf(1), BLOCK_MGP.add(Coin.valueOf(20)));
        Mockito.when(block.getTransactionsList()).thenReturn(Collections.singletonList(tx));

        Assertions.assertTrue(new TxsMinGasPriceRule().isValid(block));
    }

    /** The last row of the fee table of RSKIP-546, which RSKIP-545 applies to Type 4 as well. */
    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void blockCannotIncludeTheRskip546FeeTableTxAtAMgpOverItsMaxFeePerGas(TransactionType type) {
        Block block = blockWithMinimumGasPrice(Coin.valueOf(2_500_000_000L));
        Transaction tx = dynamicFeeTx(type, Coin.valueOf(1_000_000_000L), Coin.valueOf(2_000_000_000L));
        Mockito.when(block.getTransactionsList()).thenReturn(Collections.singletonList(tx));

        Assertions.assertFalse(new TxsMinGasPriceRule().isValid(block));
    }

    private static Transaction dynamicFeeTx(TransactionType type, Coin maxPriorityFeePerGas, Coin maxFeePerGas) {
        if (type == TransactionType.TYPE_4) {
            return Rskip545TestSupport.unsignedType4(Rskip545TestSupport.DEFAULT_RECEIVER, maxPriorityFeePerGas, maxFeePerGas,
                    new byte[0], Rskip545TestSupport.EMPTY_ACCESS_LIST);
        }
        return Transaction.builder()
                .type(type)
                .chainId((byte) 33)
                .nonce(new byte[]{1})
                .gasLimit(new byte[]{0x52, 0x08})
                .receiveAddress("0000000000000000000000000000000000000001")
                .value(Coin.ZERO)
                .data(new byte[0])
                .maxPriorityFeePerGas(maxPriorityFeePerGas)
                .maxFeePerGas(maxFeePerGas)
                .build();
    }

    private List<Transaction> buildTxList(int validTxNbr, int invalidTxNbr, Coin blockGasPrice) {
        List<Transaction> ret = new ArrayList<>();

        for(int i = 0; i < validTxNbr; i++) {
            Transaction tx = Mockito.mock(Transaction.class);
            Mockito.when(tx.getGasPrice()).thenReturn(blockGasPrice.add(Coin.valueOf(1)));
            ret.add(tx);
        }

        for(int i = 0; i < invalidTxNbr; i++) {
            Transaction tx = Mockito.mock(Transaction.class);
            Mockito.when(tx.getGasPrice()).thenReturn(blockGasPrice.subtract(Coin.valueOf(1)));
            Mockito.when(tx.getHash()).thenReturn(Keccak256.ZERO_HASH);
            ret.add(tx);
        }
        return ret;
    }
}
