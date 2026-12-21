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
import org.ethereum.crypto.ECKey;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.INDICATOR_TO_OTHER_DELEGATE;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.address;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.authorization;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.gasUsed;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.key;
import static co.rsk.core.bc.transactionexecutor.Rskip545BlockLevelSupport.setCodeTransaction;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Known-answer tests for the "Failed execution" vector of the RSKIP-545 spec. {@code A} is already
 * delegated. A set-code transaction with gas limit 200000, in a block with minimum gas price 1,
 * re-delegates {@code A} and calls a non-delegated contract whose code is {@code 0xfe} (INVALID).
 */
class Rskip545FailedExecutionVectorTest {

    private static final ECKey SENDER = key("rskip545FailedExecutionSender");
    private static final ECKey AUTHORITY = key("rskip545FailedExecutionAuthority");
    private static final RskAddress INVALID_CONTRACT = address(key("rskip545FailedExecutionContract"));
    private static final byte[] INDICATOR_TO_OLD_DELEGATE = INDICATOR_TO_OTHER_DELEGATE;
    private static final RskAddress NEW_DELEGATE = DELEGATE;
    private static final byte[] INDICATOR_TO_NEW_DELEGATE = INDICATOR_TO_DELEGATE;
    private static final Coin SENDER_FUNDS = Coin.valueOf(1_000_000);

    private final Rskip545BlockLevelSupport harness = new Rskip545BlockLevelSupport();
    private Outcome outcome;

    @BeforeEach
    void executeReDelegationThatCallsInvalid() {
        harness.fund(address(SENDER), SENDER_FUNDS);
        harness.saveDelegation(address(AUTHORITY), INDICATOR_TO_OLD_DELEGATE);
        harness.saveContract(INVALID_CONTRACT, Hex.decode("fe"));

        outcome = harness.execute(setCodeTransaction(SENDER, BigInteger.ZERO, 200_000, INVALID_CONTRACT,
                authorization(AUTHORITY, NEW_DELEGATE, BigInteger.ZERO)));
        assertTrue(outcome.valid(), "transaction valid");
    }

    @Test
    void receiptStatusIsFailure() {
        assertFalse(outcome.executor().getReceipt().isSuccessful());
    }

    @Test
    void newDelegationIsNotRolledBack() {
        assertArrayEquals(INDICATOR_TO_NEW_DELEGATE, harness.codeOf(address(AUTHORITY)));
    }

    @Test
    void authorityNonceIncrementIsNotRolledBack() {
        assertEquals(BigInteger.ONE, harness.nonceOf(address(AUTHORITY)));
    }

    @Test
    void refundStillApplies_gasUsed190500() {
        assertEquals(190_500, gasUsed(outcome));
    }

    @Test
    void senderPays190500() {
        assertEquals(SENDER_FUNDS.subtract(Coin.valueOf(190_500)), harness.balanceOf(address(SENDER)));
    }
}
