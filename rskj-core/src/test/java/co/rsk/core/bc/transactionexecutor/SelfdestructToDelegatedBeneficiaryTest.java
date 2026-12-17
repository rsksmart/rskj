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

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.Account;
import org.ethereum.core.Repository;
import org.ethereum.vm.DataWord;
import org.junit.jupiter.api.Test;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.core.bc.BlockExecutorTest.createAccount;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.callFromNewSender;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.executeLegacyCall;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.rskip545Active;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.saveCode;
import static org.ethereum.core.Rskip545TestSupport.INDICATOR_TO_SLOT_0_INCREMENTER;
import static org.ethereum.core.Rskip545TestSupport.delegateToSlot0Incrementer;
import static org.ethereum.core.Rskip545TestSupport.storageSlot0;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * RSKIP-545: a contract that self-destructs and names a delegated account as beneficiary adds to that
 * account's balance without running the delegated code. The beneficiary is delegated to a contract
 * whose code adds 1 to storage slot 0. A call to the beneficiary runs that code once before the
 * SELFDESTRUCT, so slot 0 must still be 1 after it.
 */
class SelfdestructToDelegatedBeneficiaryTest {

    private static final Coin HERITAGE = Coin.valueOf(5_000);

    @Test
    void selfdestructToADelegatedBeneficiary_raisesItsBalanceWithoutRunningTheDelegatedCode() {
        TestSystemProperties config = rskip545Active();
        Repository track = createRepository().startTracking();

        Account sender = createAccount("selfdestructToDelegatedSender", track, Coin.valueOf(6_000_000));
        Account destructing = createAccount("selfdestructToDelegatedContract", track, HERITAGE);
        Account beneficiary = createAccount("selfdestructToDelegatedBeneficiary", track, Coin.ZERO);

        delegateToSlot0Incrementer(track, beneficiary.getAddress());
        // PUSH20 beneficiary SELFDESTRUCT
        saveCode(track, destructing, Hex.decode("73" + beneficiary.getAddress().toHexString() + "ff"));
        track.commit();

        callFromNewSender(track, beneficiary.getAddress());
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the call to the beneficiary ran the delegated code once");

        executeLegacyCall(config, track, sender, destructing);

        assertEquals(HERITAGE, track.getBalance(beneficiary.getAddress()), "the heritage raised the balance");
        assertArrayEquals(INDICATOR_TO_SLOT_0_INCREMENTER, track.getCode(beneficiary.getAddress()), "the beneficiary is still delegated");
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the SELFDESTRUCT did not run the delegated code");
    }
}
