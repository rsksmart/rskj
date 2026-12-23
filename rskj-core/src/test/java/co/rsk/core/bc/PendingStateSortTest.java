/*
 * This file is part of RskJ
 * Copyright (C) 2018 RSK Labs Ltd.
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
package co.rsk.core.bc;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import org.ethereum.TestUtils;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.SignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;

class PendingStateSortTest {

    private final SignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());

    @Test
    void sortWithNonCanonicalNonce_discardsAndReturnsSortedValidTxs() {
        byte[] addressBytes = TestUtils.generateBytes("addr", 20);
        RskAddress sender = new RskAddress(addressBytes);

        Transaction validTx1 = mockTransaction(sender, new byte[]{0x01}, Coin.valueOf(10), hashFromByte((byte) 1));
        Transaction validTx2 = mockTransaction(sender, new byte[]{0x02}, Coin.valueOf(5), hashFromByte((byte) 2));
        Transaction nonCanonicalTx = mockTransaction(sender, new byte[9], Coin.valueOf(20), hashFromByte((byte) 3));

        List<Transaction> txs = new LinkedList<>();
        txs.add(validTx1);
        txs.add(nonCanonicalTx);
        txs.add(validTx2);

        List<Transaction> discardedTxs = new ArrayList<>();
        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, discardedTxs);

        Assertions.assertEquals(2, result.size());
        Assertions.assertEquals(validTx1, result.get(0));
        Assertions.assertEquals(validTx2, result.get(1));

        Assertions.assertEquals(1, discardedTxs.size());
        Assertions.assertEquals(nonCanonicalTx, discardedTxs.get(0));
    }

    @Test
    void sortWithAllValidTxs_returnsAllSorted() {
        byte[] addressBytes = TestUtils.generateBytes("addr", 20);
        RskAddress sender = new RskAddress(addressBytes);

        Transaction tx1 = mockTransaction(sender, new byte[]{0x02}, Coin.valueOf(5), hashFromByte((byte) 1));
        Transaction tx2 = mockTransaction(sender, new byte[]{0x01}, Coin.valueOf(10), hashFromByte((byte) 2));

        List<Transaction> txs = new LinkedList<>();
        txs.add(tx1);
        txs.add(tx2);

        List<Transaction> discardedTxs = new ArrayList<>();
        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, discardedTxs);

        Assertions.assertEquals(2, result.size());
        Assertions.assertEquals(tx2, result.get(0));
        Assertions.assertEquals(tx1, result.get(1));
        Assertions.assertTrue(discardedTxs.isEmpty());
    }

    @Test
    void sortWithEmptyList_returnsEmpty() {
        List<Transaction> txs = new LinkedList<>();

        List<Transaction> discardedTxs = new ArrayList<>();
        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, discardedTxs);

        Assertions.assertTrue(result.isEmpty());
        Assertions.assertTrue(discardedTxs.isEmpty());
    }

    @Test
    void sortWithTxThrowingRuntimeException_discardsAndReturnsSortedValidTxs() {
        byte[] addressBytes = TestUtils.generateBytes("addr", 20);
        RskAddress sender = new RskAddress(addressBytes);

        Transaction validTx = mockTransaction(sender, new byte[]{0x01}, Coin.valueOf(10), hashFromByte((byte) 1));
        Transaction throwingTx = Mockito.mock(Transaction.class);
        Mockito.when(throwingTx.getNonce()).thenReturn(new byte[]{0x02});
        Mockito.when(throwingTx.getSender(any(SignatureCache.class))).thenThrow(new RuntimeException("malformed signature"));

        List<Transaction> txs = new LinkedList<>();
        txs.add(validTx);
        txs.add(throwingTx);

        List<Transaction> discardedTxs = new ArrayList<>();
        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, discardedTxs);

        Assertions.assertEquals(1, result.size());
        Assertions.assertEquals(validTx, result.get(0));
        Assertions.assertEquals(1, discardedTxs.size());
        Assertions.assertEquals(throwingTx, discardedTxs.get(0));
    }

    @Test
    void sortWithTxThrowingOutOfMemoryError_discardsAndReturnsSortedValidTxs() {
        byte[] addressBytes = TestUtils.generateBytes("addr", 20);
        RskAddress sender = new RskAddress(addressBytes);

        Transaction validTx = mockTransaction(sender, new byte[]{0x01}, Coin.valueOf(10), hashFromByte((byte) 1));
        Transaction throwingTx = Mockito.mock(Transaction.class);
        Mockito.when(throwingTx.getNonce()).thenReturn(new byte[]{0x02});
        Mockito.when(throwingTx.getSender(any(SignatureCache.class))).thenThrow(new OutOfMemoryError("heap space"));

        List<Transaction> txs = new LinkedList<>();
        txs.add(validTx);
        txs.add(throwingTx);

        List<Transaction> discardedTxs = new ArrayList<>();
        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, discardedTxs);

        Assertions.assertEquals(1, result.size());
        Assertions.assertEquals(validTx, result.get(0));
        Assertions.assertEquals(1, discardedTxs.size());
        Assertions.assertEquals(throwingTx, discardedTxs.get(0));
    }

    @Test
    void sortWithNullDiscardedList_doesNotThrow() {
        byte[] addressBytes = TestUtils.generateBytes("addr", 20);
        RskAddress sender = new RskAddress(addressBytes);

        Transaction validTx = mockTransaction(sender, new byte[]{0x01}, Coin.valueOf(10), hashFromByte((byte) 1));
        Transaction nonCanonicalTx = mockTransaction(sender, new byte[9], Coin.valueOf(20), hashFromByte((byte) 2));

        List<Transaction> txs = new LinkedList<>();
        txs.add(validTx);
        txs.add(nonCanonicalTx);

        List<Transaction> result = PendingState.sortByPriceTakingIntoAccountSenderAndNonce(txs, Coin.ZERO, signatureCache, null);

        Assertions.assertEquals(1, result.size());
        Assertions.assertEquals(validTx, result.get(0));
    }

    @Test
    void feeCappedTxsAreOrderedByWhatTheyPayAtTheBaseFeeTheyAreSortedFor() {
        Transaction cappedEarly = feeCappedTx(ECKey.fromPrivate(BigInteger.valueOf(1001)), Coin.valueOf(100), Coin.valueOf(120));
        Transaction roomToGrow = feeCappedTx(ECKey.fromPrivate(BigInteger.valueOf(1002)), Coin.valueOf(90), Coin.valueOf(200));

        assertOrder(sorted(Coin.ZERO, cappedEarly, roomToGrow), cappedEarly, roomToGrow);
        assertOrder(sorted(Coin.valueOf(50), cappedEarly, roomToGrow), roomToGrow, cappedEarly);
    }

    private List<Transaction> sorted(Coin baseFee, Transaction... txs) {
        return PendingState.sortByPriceTakingIntoAccountSenderAndNonce(new LinkedList<>(List.of(txs)), baseFee, signatureCache);
    }

    private void assertOrder(List<Transaction> actual, Transaction... expected) {
        Assertions.assertEquals(expected.length, actual.size());
        for (int i = 0; i < expected.length; i++) {
            Assertions.assertEquals(expected[i].getHash(), actual.get(i).getHash(), "position " + i);
        }
    }

    private Transaction feeCappedTx(ECKey key, Coin maxPriorityFeePerGas, Coin maxFeePerGas) {
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.ONE.toByteArray())
                .gasLimit(BigInteger.valueOf(21000).toByteArray())
                .receiveAddress("0000000000000000000000000000000000000001")
                .value(Coin.ZERO)
                .data(new byte[0])
                .chainId((byte) 33)
                .type(TransactionType.TYPE_2)
                .maxPriorityFeePerGas(maxPriorityFeePerGas)
                .maxFeePerGas(maxFeePerGas)
                .build();
        tx.sign(key.getPrivKeyBytes());
        return tx;
    }

    private Transaction mockTransaction(RskAddress sender, byte[] nonce, Coin gasPrice, Keccak256 hash) {
        Transaction tx = Mockito.mock(Transaction.class);
        Mockito.when(tx.getSender(any(SignatureCache.class))).thenReturn(sender);
        Mockito.when(tx.getNonce()).thenReturn(nonce);
        Mockito.when(tx.getGasPrice()).thenReturn(gasPrice);
        Mockito.when(tx.effectiveGasPrice(any(Coin.class))).thenReturn(gasPrice);
        Mockito.when(tx.getHash()).thenReturn(hash);
        return tx;
    }

    private Keccak256 hashFromByte(byte b) {
        byte[] hash = new byte[32];
        hash[0] = b;
        return new Keccak256(hash);
    }
}
