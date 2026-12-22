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

package co.rsk.core.bc;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import org.bouncycastle.util.BigIntegers;
import org.ethereum.config.Constants;
import org.ethereum.core.Repository;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.SetCodeAuthorizationTransactionExecutor;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.ECDSASignature;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

class PendingAuthorizationsTest {
    private static final ECKey AUTHORITY_KEY = ECKey.fromPrivate(BigInteger.valueOf(7_702));
    private static final RskAddress AUTHORITY = new RskAddress(AUTHORITY_KEY.getAddress());
    private static final RskAddress DELEGATE = new RskAddress("00000000000000000000000000000000000000d1");
    private static final BigInteger MAX_NONCE = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

    static Stream<Arguments> tuples() {
        SetCodeAuthorization valid = signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID);
        return Stream.of(
                Arguments.of("this chain", true, valid),
                Arguments.of("chain id 0", true, signed(BigInteger.ZERO, (byte) 0)),
                Arguments.of("another chain", false, signed(BigInteger.ZERO, (byte) 31)),
                Arguments.of("nonce 2^64-1", false, signed(MAX_NONCE, Constants.REGTEST_CHAIN_ID)),
                Arguments.of("high s", false, Rskip545TestSupport.createHighSAuthorization(
                        AUTHORITY_KEY, DELEGATE, BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)),
                Arguments.of("y parity 4", false, withSignature(valid, valid.getSignature().getR(), valid.getSignature().getS(), (byte) 31)),
                Arguments.of("s = 0", false, withSignature(valid, valid.getSignature().getR(), BigInteger.ZERO, valid.getSignature().getV())),
                Arguments.of("r = 0", false, withSignature(valid, BigInteger.ZERO, valid.getSignature().getS(), valid.getSignature().getV())),
                Arguments.of("r not on the curve", false, withSignature(valid, BigInteger.valueOf(5), valid.getSignature().getS(), valid.getSignature().getV())),
                Arguments.of("r = N-1", false, withSignature(valid, Constants.getSECP256K1N().subtract(BigInteger.ONE),
                        valid.getSignature().getS(), valid.getSignature().getV()))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("tuples")
    void poolRecoversATupleExactlyWhenTheExecutorAppliesIt(String name, boolean applies, SetCodeAuthorization tuple) {
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(
                DELEGATE, BigInteger.valueOf(100_000), Collections.singletonList(tuple));

        Map<RskAddress, List<BigInteger>> recovered = PendingAuthorizations.recoverAuthorities(tx);
        Optional<RskAddress> applied = executorAppliedTo(tuple, tx);

        Assertions.assertEquals(applies ? Optional.of(AUTHORITY) : Optional.empty(), applied);
        Assertions.assertEquals(applied, recovered.keySet().stream().findFirst());
    }

    @Test
    void recoverAuthorities_keepsEveryTupleNoncePerAuthority() {
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ONE, Constants.REGTEST_CHAIN_ID), signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)));

        Assertions.assertEquals(Map.of(AUTHORITY, List.of(BigInteger.ONE, BigInteger.ZERO)), PendingAuthorizations.recoverAuthorities(tx));
    }

    @Test
    void nonceReached_takesATransactionsTuplesInListOrder() {
        BigInteger three = BigInteger.valueOf(3);
        Set<BigInteger> none = Set.of();

        Assertions.assertEquals(BigInteger.TWO, PendingAuthorizations.nonceReached(BigInteger.ZERO, none, List.of(List.of(BigInteger.ZERO, BigInteger.ONE))));
        Assertions.assertEquals(BigInteger.ONE, PendingAuthorizations.nonceReached(BigInteger.ZERO, none, List.of(List.of(BigInteger.ONE, BigInteger.ZERO))));
        Assertions.assertEquals(BigInteger.TWO, PendingAuthorizations.nonceReached(BigInteger.ONE, none, List.of(List.of(BigInteger.ONE, BigInteger.ZERO))));
        // one tuple per transaction: the order the transactions are held in does not matter
        Assertions.assertEquals(BigInteger.TWO, PendingAuthorizations.nonceReached(BigInteger.ZERO, none, List.of(List.of(BigInteger.ONE), List.of(BigInteger.ZERO))));
        Assertions.assertEquals(three, PendingAuthorizations.nonceReached(BigInteger.ZERO, Set.of(BigInteger.ONE), List.of(List.of(BigInteger.ZERO), List.of(BigInteger.TWO))));
        Assertions.assertEquals(BigInteger.ZERO, PendingAuthorizations.nonceReached(BigInteger.ZERO, none, List.of(List.of(BigInteger.ONE))));
    }

    @Test
    void tupleNonces_followTheOrderTransactionsWereAddedIn() {
        Transaction first = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ONE, Constants.REGTEST_CHAIN_ID), signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)));
        Transaction second = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.TWO, Constants.REGTEST_CHAIN_ID)));
        List<BigInteger> firstNonces = List.of(BigInteger.ONE, BigInteger.ZERO);
        List<BigInteger> secondNonces = List.of(BigInteger.TWO);

        PendingAuthorizations index = new PendingAuthorizations();
        index.add(first, DELEGATE);
        index.add(second, DELEGATE);
        PendingAuthorizations reversed = new PendingAuthorizations();
        reversed.add(second, DELEGATE);
        reversed.add(first, DELEGATE);

        Assertions.assertEquals(List.of(firstNonces, secondNonces), index.tupleNonces(AUTHORITY, hash -> true));
        Assertions.assertEquals(List.of(secondNonces, firstNonces), reversed.tupleNonces(AUTHORITY, hash -> true));
    }

    @Test
    void add_leavesOutTheSendersOwnTuplesAtOrBelowTheTransactionNonce() {
        // the unsigned tx has nonce 0; RSKIP-545 raises the sender to 1 before its tuples run
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID), signed(BigInteger.ONE, Constants.REGTEST_CHAIN_ID)));
        PendingAuthorizations asOwnTuples = new PendingAuthorizations();
        asOwnTuples.add(tx, AUTHORITY);
        PendingAuthorizations asAnotherSendersTuples = new PendingAuthorizations();
        asAnotherSendersTuples.add(tx, DELEGATE);

        Assertions.assertEquals(List.of(List.of(BigInteger.ONE)), asOwnTuples.tupleNonces(AUTHORITY, hash -> true));
        Assertions.assertEquals(List.of(List.of(BigInteger.ZERO, BigInteger.ONE)), asAnotherSendersTuples.tupleNonces(AUTHORITY, hash -> true));
    }

    @Test
    void add_dropsTheSenderWhenNoneOfItsOwnTuplesCanApply() {
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)));
        PendingAuthorizations index = new PendingAuthorizations();
        index.add(tx, AUTHORITY);

        Assertions.assertEquals(Set.of(), index.authoritiesOf(tx.getHash()));
        Assertions.assertEquals(List.of(), index.tupleNonces(AUTHORITY, hash -> true));
    }

    @Test
    void tupleNonces_countOnlyWhileTheTransactionIsPending() {
        PendingAuthorizations index = new PendingAuthorizations();
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ONE, Constants.REGTEST_CHAIN_ID)));
        Set<Keccak256> pending = new HashSet<>(Set.of(tx.getHash()));
        index.add(tx, DELEGATE);

        Assertions.assertEquals(List.of(List.of(BigInteger.ONE)), index.tupleNonces(AUTHORITY, pending::contains));

        pending.clear();
        Assertions.assertEquals(List.of(), index.tupleNonces(AUTHORITY, pending::contains));
        // back in pending, for example after a reorg, it counts again
        pending.add(tx.getHash());
        Assertions.assertEquals(List.of(List.of(BigInteger.ONE)), index.tupleNonces(AUTHORITY, pending::contains));
    }

    @Test
    void removeNotPending_forgetsTransactionsThatLeftPending() {
        PendingAuthorizations index = new PendingAuthorizations();
        Transaction tx = Rskip545TestSupport.unsignedType4WithAuthorizations(DELEGATE, BigInteger.valueOf(100_000),
                List.of(signed(BigInteger.ZERO, Constants.REGTEST_CHAIN_ID)));
        index.add(tx, DELEGATE);

        index.removeNotPending(hash -> false);

        Assertions.assertEquals(List.of(), index.tupleNonces(AUTHORITY, hash -> true));
        index.add(tx, DELEGATE);
        Assertions.assertEquals(List.of(List.of(BigInteger.ZERO)), index.tupleNonces(AUTHORITY, hash -> true));
    }

    // the authority the executor bumps for this tuple, or empty when it skips it
    private static Optional<RskAddress> executorAppliedTo(SetCodeAuthorization tuple, Transaction tx) {
        Repository repository = Mockito.mock(Repository.class);
        Mockito.when(repository.getBalance(Mockito.any())).thenReturn(Coin.ZERO);
        Mockito.when(repository.getCode(Mockito.any())).thenReturn(new byte[0]);
        Mockito.when(repository.getNonce(Mockito.any())).thenReturn(tuple.getNonceAsInteger());
        BigInteger txChainId = BigInteger.valueOf(Byte.toUnsignedInt(tx.getChainId()));
        try {
            new SetCodeAuthorizationTransactionExecutor().processAuthorizationTuple(repository, txChainId, tuple);
        } catch (IllegalStateException | IllegalArgumentException e) {
            return Optional.empty();
        }
        ArgumentCaptor<RskAddress> bumped = ArgumentCaptor.forClass(RskAddress.class);
        Mockito.verify(repository).increaseNonce(bumped.capture());
        return Optional.of(bumped.getValue());
    }

    private static SetCodeAuthorization signed(BigInteger nonce, byte chainId) {
        return Rskip545TestSupport.createSignedAuthorization(AUTHORITY_KEY, DELEGATE, nonce, chainId);
    }

    private static SetCodeAuthorization withSignature(SetCodeAuthorization tuple, BigInteger r, BigInteger s, byte v) {
        return new SetCodeAuthorization(tuple.getChainId(), tuple.getAddress(), tuple.getNonceBytes(),
                ECDSASignature.fromComponents(BigIntegers.asUnsignedByteArray(r), BigIntegers.asUnsignedByteArray(s), v));
    }
}
