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
import org.ethereum.core.Transaction;
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.AMPLE_GAS_LIMIT;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_OTHER_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.address;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.authorization;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.gasUsed;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.key;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.setCodeTransaction;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Known-answer tests for the "Gas used by authorizations" vectors of the RSKIP-545 spec. The sender is
 * not an authority, the destination is an EOA with no code, value and data are empty and the access
 * list is empty. Every expected number is a spec literal.
 */
class Rskip545AuthorizationGasVectorTest {

    private static final ECKey SENDER = key("rskip545GasVectorSender");
    private static final ECKey AUTHORITY = key("rskip545GasVectorAuthority");
    private static final ECKey SECOND_AUTHORITY = key("rskip545GasVectorSecondAuthority");
    private static final RskAddress DESTINATION = address(key("rskip545GasVectorDestination"));

    private final Rskip545BlockLevelSupport harness = new Rskip545BlockLevelSupport();

    @BeforeEach
    void fundSender() {
        harness.fund(address(SENDER), Rskip545BlockLevelSupport.SENDER_FUNDS);
    }

    @Test
    void intrinsicGas_withOneTuple_is46000() {
        Transaction tx = setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO));

        assertEquals(46_000, harness.intrinsicGas(tx));
    }

    @Test
    void intrinsicGas_withTwoTuples_is71000() {
        Transaction tx = setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO),
                authorization(SECOND_AUTHORITY, DELEGATE, BigInteger.ZERO));

        assertEquals(71_000, harness.intrinsicGas(tx));
    }

    @Test
    void emptyAuthority_isNotRefunded_gasUsed46000() {
        assertGasUsed(46_000);
    }

    @Test
    void firstDelegationOfAuthorityWithBalance_isRefunded_gasUsed36500() {
        harness.fund(address(AUTHORITY), Coin.valueOf(1));

        assertGasUsed(36_500);
    }

    @Test
    void firstDelegationOfAuthorityWithNonce_isRefunded_gasUsed36500() {
        harness.fund(address(AUTHORITY), Coin.ZERO);
        harness.setNonce(address(AUTHORITY), BigInteger.ONE);

        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ONE)));

        assertApplied(outcome, INDICATOR_TO_DELEGATE);
        assertEquals(36_500, gasUsed(outcome));
    }

    @Test
    void reDelegationOfDelegatedAuthority_isRefunded_gasUsed36500() {
        harness.saveDelegation(address(AUTHORITY), INDICATOR_TO_OTHER_DELEGATE);

        assertGasUsed(36_500);
    }

    @Test
    void clearingDelegatedAuthority_isRefunded_gasUsed36500() {
        harness.saveDelegation(address(AUTHORITY), INDICATOR_TO_OTHER_DELEGATE);
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, RskAddress.ZERO_ADDRESS, BigInteger.ZERO)));

        assertAll(
                () -> assertTrue(outcome.executor().getReceipt().isSuccessful(), "receipt status"),
                () -> assertEquals(0, harness.codeOf(address(AUTHORITY)).length, "delegation cleared"),
                () -> assertEquals(36_500, gasUsed(outcome), "gas used"));
    }

    @Test
    void gasLimit45999_isInvalid() {
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, 45_999, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO)));

        assertFalse(outcome.valid(), "a gas limit below the intrinsic gas makes the transaction invalid");
        assertEquals(BigInteger.ZERO, harness.nonceOf(address(SENDER)), "an invalid transaction is not applied");
    }

    @Test
    void gasLimit46000_isValid() {
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, 46_000, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO)));

        assertApplied(outcome, INDICATOR_TO_DELEGATE);
        assertEquals(46_000, gasUsed(outcome));
    }

    private void assertGasUsed(long expected) {
        Outcome outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, AMPLE_GAS_LIMIT, DESTINATION,
                authorization(AUTHORITY, DELEGATE, BigInteger.ZERO)));

        assertApplied(outcome, INDICATOR_TO_DELEGATE);
        assertEquals(expected, gasUsed(outcome), "gas used");
    }

    private void assertApplied(Outcome outcome, byte[] indicator) {
        assertTrue(outcome.valid(), "transaction valid");
        assertTrue(outcome.executor().getReceipt().isSuccessful(), "receipt status");
        assertArrayEquals(indicator, harness.codeOf(address(AUTHORITY)), "tuple applied");
    }
}
