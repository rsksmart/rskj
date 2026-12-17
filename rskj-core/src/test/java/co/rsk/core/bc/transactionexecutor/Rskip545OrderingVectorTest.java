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
package co.rsk.core.bc.transactionexecutor;

import co.rsk.core.RskAddress;
import co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.Outcome;
import org.ethereum.config.Constants;
import org.ethereum.core.Transaction;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.AMPLE_GAS_LIMIT;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.OTHER_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_OTHER_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.address;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.authorization;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.key;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.setCodeTransaction;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Known-answer tests for the "Ordering and nonces" vectors of the RSKIP-545 spec. */
class Rskip545OrderingVectorTest {

    private static final ECKey SENDER = key("rskip545OrderingSender");
    private static final ECKey AUTHORITY = key("rskip545OrderingAuthority");
    private static final ECKey OTHER_AUTHORITY = key("rskip545OrderingOtherAuthority");
    private static final RskAddress DESTINATION = address(key("rskip545OrderingDestination"));
    private static final RskAddress SECOND_DELEGATE = OTHER_DELEGATE;
    private static final byte[] INDICATOR_TO_SECOND_DELEGATE = INDICATOR_TO_OTHER_DELEGATE;
    private static final byte[] NO_CODE = new byte[0];

    private final Rskip545BlockLevelSupport harness = new Rskip545BlockLevelSupport();

    @BeforeEach
    void fundSender() {
        harness.fund(address(SENDER), Rskip545BlockLevelSupport.SENDER_FUNDS);
    }

    @Test
    void selfSponsoring_withTupleNonce1_appliesTheTupleAndEndsAtNonce2() {
        execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(SENDER, DELEGATE, BigInteger.ONE)));

        assertAll(
                () -> assertArrayEquals(INDICATOR_TO_DELEGATE, harness.codeOf(address(SENDER)), "tuple applied"),
                () -> assertEquals(BigInteger.TWO, nonceOf(SENDER), "sender nonce"));
    }

    @Test
    void selfSponsoring_withTupleNonce0_skipsTheTupleAndEndsAtNonce1() {
        execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(SENDER, DELEGATE, BigInteger.ZERO)));

        assertAll(
                () -> assertArrayEquals(NO_CODE, harness.codeOf(address(SENDER)), "tuple skipped"),
                () -> assertEquals(BigInteger.ONE, nonceOf(SENDER), "sender nonce"));
    }

    @Test
    void externalAuthority_withNonce0_appliesTheTupleAndIncrementsBothNonces() {
        execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO)));

        assertAll(
                () -> assertArrayEquals(INDICATOR_TO_DELEGATE, harness.codeOf(address(AUTHORITY)), "tuple applied"),
                () -> assertEquals(BigInteger.ONE, nonceOf(AUTHORITY), "authority nonce"),
                () -> assertEquals(BigInteger.ONE, nonceOf(SENDER), "sender nonce"));
    }

    @Test
    void twoTuplesFromOneAuthority_withNonces0And1_applyBothAndTheSecondAddressWins() {
        execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO),
                authorization(AUTHORITY, SECOND_DELEGATE, BigInteger.ONE)));

        assertAll(
                () -> assertArrayEquals(INDICATOR_TO_SECOND_DELEGATE, harness.codeOf(address(AUTHORITY)), "second address is the delegation"),
                () -> assertEquals(BigInteger.TWO, nonceOf(AUTHORITY), "authority nonce"));
    }

    @Test
    void twoIdenticalTuples_withNonce0_applyTheFirstSkipTheSecondAndChargeBoth() {
        Transaction tx = setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO),
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO));

        assertEquals(71_000, harness.intrinsicGas(tx), "both tuples are charged");
        execute(tx);
        assertAll(
                () -> assertArrayEquals(INDICATOR_TO_DELEGATE, harness.codeOf(address(AUTHORITY)), "first tuple applied"),
                () -> assertEquals(BigInteger.ONE, nonceOf(AUTHORITY), "second tuple skipped for its stale nonce"));
    }

    @Test
    void invalidTupleFollowedByValidTupleFromAnotherAuthority_appliesTheSecond() {
        execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, BigInteger.valueOf(Constants.TESTNET_CHAIN_ID), DELEGATE, BigInteger.ZERO),
                authorization(OTHER_AUTHORITY, DELEGATE, BigInteger.ZERO)));

        assertAll(
                () -> assertArrayEquals(NO_CODE, harness.codeOf(address(AUTHORITY)), "first tuple skipped"),
                () -> assertArrayEquals(INDICATOR_TO_DELEGATE, harness.codeOf(address(OTHER_AUTHORITY)), "second tuple applied"),
                () -> assertEquals(BigInteger.ONE, nonceOf(OTHER_AUTHORITY), "second authority nonce"));
    }

    private void execute(Transaction tx) {
        Outcome outcome = harness.execute(tx);
        assertTrue(outcome.valid(), "transaction valid");
    }

    private BigInteger nonceOf(ECKey account) {
        return harness.nonceOf(address(account));
    }
}
