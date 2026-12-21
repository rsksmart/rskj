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

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.Outcome;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.Repository;
import org.ethereum.core.SetCodeAuthorizationTransactionExecutor;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.Secp256k1;
import org.ethereum.crypto.signature.Secp256k1Service;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.stream.IntStream;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.AMPLE_GAS_LIMIT;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.OTHER_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.address;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.authorization;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.gasUsed;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.key;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.setCodeTransaction;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.withSignature;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;

/**
 * Known-answer tests for the "Skipped tuples" vectors of the RSKIP-545 spec. Each transaction carries
 * one tuple from an authority that is not empty, because it holds a balance or code, so an applied
 * tuple would be refunded. A skipped tuple leaves the code and nonce of the authority unchanged, the
 * transaction still executes, and the tuple is still charged: gas used is
 * {@code 21000 + 25000 = 46000} with no refund.
 */
class Rskip545SkippedTupleVectorTest {

    /** secp256k1n, from SEC 2. */
    private static final BigInteger SECP256K1N = new BigInteger("FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
    private static final BigInteger HALF_N = SECP256K1N.shiftRight(1);
    /** {@code r} of the spec's signed authorization, a valid curve x coordinate. */
    private static final BigInteger SPEC_R = new BigInteger("1ee45ad498fc0c39f6abb56072a4a6fd35a21053ed245b4bafee8f67b2d3dab1", 16);

    private static final ECKey SENDER = key("rskip545SkippedTupleSender");
    private static final ECKey AUTHORITY = key("rskip545SkippedTupleAuthority");
    private static final RskAddress DESTINATION = address(key("rskip545SkippedTupleDestination"));
    private static final BigInteger MAX_UINT64 = new BigInteger("ffffffffffffffff", 16);
    private static final byte[] PLAIN_CODE = Hex.decode("6000");

    private final Rskip545BlockLevelSupport harness = new Rskip545BlockLevelSupport();

    @BeforeEach
    void fundAccounts() {
        harness.fund(address(SENDER), Rskip545BlockLevelSupport.SENDER_FUNDS);
        harness.fund(address(AUTHORITY), Coin.valueOf(1));
    }

    @Test
    void chainIdOfAnotherNetwork_isSkipped() {
        assertSkipped(authorization(AUTHORITY, BigInteger.valueOf(Constants.TESTNET_CHAIN_ID), DELEGATE, BigInteger.ZERO), new byte[0]);
    }

    /** Step 1 accepts chain_id 0 on any network, so the tuple is applied. */
    @Test
    void chainIdOfZero_isApplied() {
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, BigInteger.ZERO, DELEGATE, BigInteger.ZERO)));

        assertAll(
                () -> assertTrue(outcome.valid(), "transaction valid"),
                () -> assertArrayEquals(INDICATOR_TO_DELEGATE, harness.codeOf(address(AUTHORITY)), "tuple applied"),
                () -> assertEquals(BigInteger.ONE, harness.nonceOf(address(AUTHORITY)), "authority nonce"));
    }

    /** The authority's nonce equals the tuple's, so only the range check can skip it. */
    @Test
    void nonceOf2Pow64Minus1_isSkipped() {
        harness.setNonce(address(AUTHORITY), MAX_UINT64);

        assertSkipped(authorization(AUTHORITY, DELEGATE, MAX_UINT64), new byte[0], MAX_UINT64);
    }

    /**
     * Every y_parity outside {0, 1} that fits the tuple's byte range below 6 is skipped.
     *
     * <p>y_parity 4 and 5 recover the same key as 0 and 1, so the test starts from a valid tuple
     * whose y_parity is {@code yParity - 4}: only the y_parity check can skip it. y_parity 2 and 3
     * ask for a recovery that fails for these signatures, so key recovery skips them as well and the
     * test does not show which check fired.
     */
    @ParameterizedTest(name = "y_parity {0}")
    @ValueSource(ints = {2, 3, 4, 5})
    void yParityOutsideZeroAndOne_isSkipped(int yParity) {
        SetCodeAuthorization valid = validTupleWithYParity(yParity % 2);
        assertSkipped(withSignature(valid, r(valid), s(valid), Transaction.LOWER_REAL_V + yParity), new byte[0]);
    }

    @Test
    void rOfZero_isSkipped() {
        SetCodeAuthorization valid = validTuple();
        assertSkippedAndRejected(withSignature(valid, BigInteger.ZERO, s(valid), v(valid)));
    }

    @Test
    void rOfSecp256k1n_isSkipped() {
        SetCodeAuthorization valid = validTuple();
        assertSkippedAndRejected(withSignature(valid, SECP256K1N, s(valid), v(valid)));
    }

    @Test
    void sOfZero_isSkipped() {
        SetCodeAuthorization valid = validTuple();
        assertSkippedAndRejected(withSignature(valid, r(valid), BigInteger.ZERO, v(valid)));
    }

    @Test
    void sOfSecp256k1n_isSkipped() {
        SetCodeAuthorization valid = validTuple();
        assertSkippedAndRejected(withSignature(valid, r(valid), SECP256K1N, v(valid)));
    }

    /** {@code (r, n - s)} with the parity flipped recovers the same authority, so only the low-s rule can skip it. */
    @Test
    void sAboveHalfOfSecp256k1n_isSkipped() {
        SetCodeAuthorization valid = validTuple();
        int flippedV = v(valid) == 27 ? 28 : 27;
        assertSkipped(withSignature(valid, r(valid), SECP256K1N.subtract(s(valid)), flippedV), new byte[0]);
    }

    @Test
    void sOfExactlyHalfOfSecp256k1n_isAccepted() {
        SetCodeAuthorization halfN = withSignature(validTuple(), SPEC_R, HALF_N, 27);
        Repository repository = createRepository();

        assertDoesNotThrow(() -> new SetCodeAuthorizationTransactionExecutor()
                .processAuthorizationTuple(repository, Rskip545BlockLevelSupport.CHAIN_ID, halfN));
        // The recovered authority is whatever key (SPEC_R, n/2) recovers to, so find it by its new state.
        long delegatedAccounts = repository.getAccountsKeys().stream()
                .filter(account -> Arrays.equals(INDICATOR_TO_DELEGATE, repository.getCode(account)))
                .filter(account -> BigInteger.ONE.equals(repository.getNonce(account)))
                .count();
        assertEquals(1, delegatedAccounts, "one authority delegated to the spec address with nonce 1");
    }

    @Test
    void sOfHalfOfSecp256k1nPlusOne_isRejected() {
        SetCodeAuthorization aboveHalfN = withSignature(validTuple(), SPEC_R, HALF_N.add(BigInteger.ONE), 27);
        Repository repository = createRepository();

        assertThrows(IllegalStateException.class, () -> new SetCodeAuthorizationTransactionExecutor()
                .processAuthorizationTuple(repository, Rskip545BlockLevelSupport.CHAIN_ID, aboveHalfN));
    }

    /** No known key recovers to the zero address, so recovery is stubbed to return it. */
    @Test
    void signatureRecoveringToTheZeroAddress_isSkipped() throws Exception {
        SetCodeAuthorization tuple = validTuple();
        ECKey zeroAddressKey = mock(ECKey.class);
        doReturn(new byte[20]).when(zeroAddressKey).getAddress();
        Secp256k1Service realService = Secp256k1.getInstance();
        Secp256k1Service stubbedService = mock(Secp256k1Service.class, delegatesTo(realService));
        doReturn(zeroAddressKey).when(stubbedService).signatureToKey(any(), eq(tuple.getSignature()));

        Outcome outcome;
        try (MockedStatic<Secp256k1> secp256k1 = mockStatic(Secp256k1.class)) {
            secp256k1.when(Secp256k1::getInstance).thenReturn(stubbedService);
            outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION, tuple));
        }

        assertAll(
                () -> assertTrue(outcome.valid(), "the transaction is still valid"),
                () -> assertTrue(outcome.executor().getReceipt().isSuccessful(), "the transaction still executes"),
                () -> assertEquals(0, harness.codeOf(RskAddress.ZERO_ADDRESS).length, "zero address code"),
                () -> assertEquals(BigInteger.ZERO, harness.nonceOf(RskAddress.ZERO_ADDRESS), "zero address nonce"),
                () -> assertEquals(46_000, gasUsed(outcome), "the skipped tuple is charged and not refunded"));
    }

    @Test
    void authorityWithNonDelegatedCode_isSkipped() {
        harness.saveContract(address(AUTHORITY), PLAIN_CODE);

        assertSkipped(validTuple(), PLAIN_CODE);
    }

    /** Indicator code without the delegation authority flag, as a contract deployed before Vetiver can have. */
    @Test
    void authorityWithIndicatorCodeButNoDelegationFlag_isSkipped() {
        harness.saveContract(address(AUTHORITY), INDICATOR_TO_DELEGATE);

        assertSkipped(authorization(AUTHORITY, OTHER_DELEGATE, BigInteger.ZERO),
                INDICATOR_TO_DELEGATE);
    }

    @Test
    void nonceDifferentFromTheAuthorityNonce_isSkipped() {
        assertSkipped(authorization(AUTHORITY, DELEGATE, BigInteger.ONE), new byte[0]);
    }

    /**
     * The spec skips a tuple whose r or s is 0 or not less than secp256k1n. This checks that the
     * tuple is skipped in a block and that processing it on its own rejects it. Key recovery and the
     * low-s rule can reject some of these tuples too, so this does not tell which check rejected it.
     */
    private void assertSkippedAndRejected(SetCodeAuthorization tuple) {
        assertThrows(IllegalStateException.class, () -> new SetCodeAuthorizationTransactionExecutor()
                .processAuthorizationTuple(createRepository(), Rskip545BlockLevelSupport.CHAIN_ID, tuple));
        assertSkipped(tuple, new byte[0]);
    }

    private void assertSkipped(SetCodeAuthorization tuple, byte[] codeBefore) {
        assertSkipped(tuple, codeBefore, BigInteger.ZERO);
    }

    private void assertSkipped(SetCodeAuthorization tuple, byte[] codeBefore, BigInteger nonceBefore) {
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION, tuple));

        assertAll(
                () -> assertTrue(outcome.valid(), "the transaction is still valid"),
                () -> assertTrue(outcome.executor().getReceipt().isSuccessful(), "the transaction still executes"),
                () -> assertArrayEquals(codeBefore, harness.codeOf(address(AUTHORITY)), "authority code unchanged"),
                () -> assertEquals(nonceBefore, harness.nonceOf(address(AUTHORITY)), "authority nonce unchanged"),
                () -> assertEquals(46_000, gasUsed(outcome), "the skipped tuple is charged and not refunded"));
    }

    private static SetCodeAuthorization validTuple() {
        return authorization(AUTHORITY, DELEGATE, BigInteger.ZERO);
    }

    /** A tuple from AUTHORITY with nonce 0, delegating to the first of a fixed list of addresses whose signature has the given y_parity. Signing is deterministic. */
    private static SetCodeAuthorization validTupleWithYParity(int yParity) {
        return IntStream.rangeClosed(1, 32)
                .mapToObj(i -> new RskAddress(String.format("%040x", i)))
                .map(delegate -> authorization(AUTHORITY, delegate, BigInteger.ZERO))
                .filter(tuple -> v(tuple) - Transaction.LOWER_REAL_V == yParity)
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no candidate tuple has y_parity " + yParity));
    }

    private static BigInteger r(SetCodeAuthorization tuple) {
        return tuple.getSignature().getR();
    }

    private static BigInteger s(SetCodeAuthorization tuple) {
        return tuple.getSignature().getS();
    }

    private static int v(SetCodeAuthorization tuple) {
        return tuple.getSignature().getV();
    }
}
