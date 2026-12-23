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
import co.rsk.core.RskAddress;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Account;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.vm.DataWord;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.core.bc.BlockExecutorTest.createAccount;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.GAS_LIMIT;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.callFromNewSender;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.execute;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.executeLegacyCall;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.rskip545Active;
import static co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport.saveCode;
import static org.ethereum.core.Rskip545TestSupport.INDICATOR_TO_SLOT_0_INCREMENTER;
import static org.ethereum.core.Rskip545TestSupport.delegateToSlot0Incrementer;
import static org.ethereum.core.Rskip545TestSupport.storageSlot0;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RSKIP-545: a contract that self-destructs and names a delegated account as beneficiary adds to that
 * account's balance without running the delegated code. The beneficiary is delegated to a contract
 * whose code adds 1 to storage slot 0. A call to the beneficiary runs that code once before the
 * SELFDESTRUCT, so slot 0 must still be 1 after it.
 *
 * <p>RSKIP-701 decides what happens to the contract that self-destructs: one created in the same transaction is
 * deleted, and one created earlier with a nonce above zero is cleared and keeps its nonce. The credit to the
 * beneficiary must be the same in both cases.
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

    @Test
    void selfdestructOfAContractCreatedEarlier_withRskip701_clearsTheContractAndCreditsTheBeneficiaryWithoutRunningTheDelegatedCode() {
        TestSystemProperties config = rskip545Active();
        assertTrue(config.getActivationConfig().isActive(ConsensusRule.RSKIP701, 1), "RSKIP-701 must be active in the block of the SELFDESTRUCT");
        Repository track = createRepository().startTracking();

        Account sender = createAccount("selfdestructClearedSender", track, Coin.valueOf(6_000_000));
        Account destructing = createAccount("selfdestructClearedContract", track, HERITAGE);
        Account beneficiary = createAccount("selfdestructClearedBeneficiary", track, Coin.ZERO);

        delegateToSlot0Incrementer(track, beneficiary.getAddress());
        // PUSH20 beneficiary SELFDESTRUCT
        saveCode(track, destructing, Hex.decode("73" + beneficiary.getAddress().toHexString() + "ff"));
        // A nonce above zero makes RSKIP-701 clear the contract instead of deleting it
        track.setNonce(destructing.getAddress(), BigInteger.ONE);
        track.commit();

        callFromNewSender(track, beneficiary.getAddress());
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the call to the beneficiary ran the delegated code once");

        executeLegacyCall(config, track, sender, destructing);

        assertEquals(HERITAGE, track.getBalance(beneficiary.getAddress()), "the heritage raised the balance");
        assertArrayEquals(INDICATOR_TO_SLOT_0_INCREMENTER, track.getCode(beneficiary.getAddress()), "the beneficiary is still delegated");
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the SELFDESTRUCT did not run the delegated code");

        assertTrue(track.isExist(destructing.getAddress()), "RSKIP-701 clears the contract instead of deleting it");
        assertEquals(BigInteger.ONE, track.getNonce(destructing.getAddress()), "the cleared contract keeps its nonce");
        assertEquals(0, track.getCodeLength(destructing.getAddress()), "the cleared contract has no code");
        assertEquals(Coin.ZERO, track.getBalance(destructing.getAddress()), "the cleared contract has no balance");
    }

    @Test
    void selfdestructOfAContractCreatedInTheSameTransaction_withRskip701_deletesTheContractAndCreditsTheBeneficiaryWithoutRunningTheDelegatedCode() {
        TestSystemProperties config = rskip545Active();
        assertTrue(config.getActivationConfig().isActive(ConsensusRule.RSKIP701, 1), "RSKIP-701 must be active in the block of the SELFDESTRUCT");
        Repository track = createRepository().startTracking();

        Account sender = createAccount("selfdestructCreatedSender", track, Coin.valueOf(6_000_000).add(HERITAGE));
        Account beneficiary = createAccount("selfdestructCreatedBeneficiary", track, Coin.ZERO);

        delegateToSlot0Incrementer(track, beneficiary.getAddress());
        track.commit();

        callFromNewSender(track, beneficiary.getAddress());
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the call to the beneficiary ran the delegated code once");

        // The init code creates an empty child, which raises the new contract's nonce to 1, and then self-destructs:
        // PUSH1 0 PUSH1 0 PUSH1 0 CREATE POP PUSH20 beneficiary SELFDESTRUCT. With nonce 1, only the
        // created-in-this-transaction rule of RSKIP-701 deletes the contract.
        Transaction create = Transaction.builder()
                .nonce(BigInteger.ZERO)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(GAS_LIMIT))
                .chainId(config.getNetworkConstants().getChainId())
                .value(HERITAGE)
                .data(Hex.decode("600060006000f050" + "73" + beneficiary.getAddress().toHexString() + "ff"))
                .build();
        create.sign(sender.getEcKey().getPrivKeyBytes());
        RskAddress created = create.getContractAddress();

        TransactionExecutor executor = execute(config, track, create);
        assertNull(executor.getResult().getException(), "the creation must not fail");
        assertFalse(executor.getResult().isRevert());

        assertEquals(HERITAGE, track.getBalance(beneficiary.getAddress()), "the value sent to the new contract reached the beneficiary");
        assertArrayEquals(INDICATOR_TO_SLOT_0_INCREMENTER, track.getCode(beneficiary.getAddress()), "the beneficiary is still delegated");
        assertEquals(DataWord.ONE, storageSlot0(track, beneficiary.getAddress()), "the SELFDESTRUCT did not run the delegated code");

        assertFalse(track.isExist(created), "RSKIP-701 deletes a contract created in the same transaction");
    }
}
