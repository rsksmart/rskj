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

package co.rsk.net.handler.txvalidator;

import co.rsk.core.Coin;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.AccountState;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigInteger;

class TxValidatorAccountBalanceValidatorTest {

    @Test
    void validAccountBalance() {
        Transaction tx1 = Mockito.mock(Transaction.class);
        Transaction tx2 = Mockito.mock(Transaction.class);
        Transaction tx3 = Mockito.mock(Transaction.class);
        AccountState as = Mockito.mock(AccountState.class);

        Mockito.when(tx1.getGasLimitAsInteger()).thenReturn(BigInteger.valueOf(1));
        Mockito.when(tx2.getGasLimitAsInteger()).thenReturn(BigInteger.valueOf(1));
        Mockito.when(tx3.getGasLimitAsInteger()).thenReturn(BigInteger.valueOf(2));
        Mockito.when(tx1.getGasPrice()).thenReturn(Coin.valueOf(1));
        Mockito.when(tx2.getGasPrice()).thenReturn(Coin.valueOf(10000));
        Mockito.when(tx3.getGasPrice()).thenReturn(Coin.valueOf(5000));
        Mockito.when(as.getBalance()).thenReturn(Coin.valueOf(10000));

        TxValidatorAccountBalanceValidator tvabv = new TxValidatorAccountBalanceValidator();

        Assertions.assertTrue(tvabv.validate(tx1, as, null, null, Long.MAX_VALUE, false).transactionIsValid());
        Assertions.assertTrue(tvabv.validate(tx2, as, null, null, Long.MAX_VALUE, false).transactionIsValid());
        Assertions.assertTrue(tvabv.validate(tx3, as, null, null, Long.MAX_VALUE, false).transactionIsValid());
    }

    @Test
    void invalidAccountBalance() {
        Transaction tx1 = Mockito.mock(Transaction.class);
        Transaction tx2 = Mockito.mock(Transaction.class);
        AccountState as = Mockito.mock(AccountState.class);

        Mockito.when(tx1.getGasLimitAsInteger()).thenReturn(BigInteger.valueOf(1));
        Mockito.when(tx2.getGasLimitAsInteger()).thenReturn(BigInteger.valueOf(2));
        Mockito.when(tx1.getGasPrice()).thenReturn(Coin.valueOf(20));
        Mockito.when(tx2.getGasPrice()).thenReturn(Coin.valueOf(10));
        Mockito.when(as.getBalance()).thenReturn(Coin.valueOf(19));

        TxValidatorAccountBalanceValidator tvabv = new TxValidatorAccountBalanceValidator();

        Assertions.assertFalse(tvabv.validate(tx1, as, null, null, Long.MAX_VALUE, false).transactionIsValid());
        Assertions.assertFalse(tvabv.validate(tx2, as, null, null, Long.MAX_VALUE, false).transactionIsValid());
    }

    @Test
    void type2BalanceIsReservedAgainstTheMaxFeePerGasCeiling() {
        Coin baseFee = Coin.valueOf(10);
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new ECKey().getAddress())
                .data(new byte[0])
                .chainId(Constants.REGTEST_CHAIN_ID)
                .value(BigInteger.ZERO)
                .type(TransactionType.TYPE_2)
                .maxPriorityFeePerGas(Coin.valueOf(100))
                .maxFeePerGas(Coin.valueOf(300))
                .build();

        // what the block charges is 110 per gas, but what has to be reserved is the 300 ceiling
        Assertions.assertEquals(Coin.valueOf(110), tx.effectiveGasPrice(baseFee));
        Assertions.assertEquals(Coin.valueOf(300), tx.getGasPrice());

        TxValidatorAccountBalanceValidator validator = new TxValidatorAccountBalanceValidator();

        Assertions.assertFalse(
                validator.validate(tx, balanceOf(21_000L * 110), null, baseFee, Long.MAX_VALUE, false).transactionIsValid(),
                "covering only what the block charges must not be enough");
        Assertions.assertTrue(
                validator.validate(tx, balanceOf(21_000L * 300), null, baseFee, Long.MAX_VALUE, false).transactionIsValid(),
                "covering the maxFeePerGas ceiling must be enough");
    }

    private static AccountState balanceOf(long weis) {
        AccountState state = Mockito.mock(AccountState.class);
        Mockito.when(state.getBalance()).thenReturn(Coin.valueOf(weis));
        return state;
    }

    @Test
    void balanceIsNotValidatedIfFreeTx() {
        Transaction tx = Transaction
                .builder()
                .nonce(BigInteger.ZERO)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21071))
                .receiveAddress(new ECKey().getAddress())
                .data(Hex.decode("0001"))
                .chainId(Constants.REGTEST_CHAIN_ID)
                .value(BigInteger.ZERO)
                .build();

        tx.sign(new ECKey().getPrivKeyBytes());

        TxValidatorAccountBalanceValidator tv = new TxValidatorAccountBalanceValidator();

        Assertions.assertTrue(tv.validate(tx, new AccountState(), BigInteger.ONE, Coin.valueOf(1L), Long.MAX_VALUE, true).transactionIsValid());
    }

}
