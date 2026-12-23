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
package org.ethereum.core;

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.db.RepositorySnapshot;
import co.rsk.rpc.modules.trace.TraceModuleImpl;
import co.rsk.test.World;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import com.fasterxml.jackson.databind.JsonNode;
import com.typesafe.config.ConfigValueFactory;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.HashUtil;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.DataWord;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;

import static org.ethereum.core.Rskip545TestSupport.initCodeReturning;
import static org.ethereum.core.Rskip545TestSupport.snapshotAtBest;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Block-level checks of the account state a delegation leaves behind, with the real VM and repository.
 */
class Rskip545DelegationStateEndToEndTest {

    private static final byte CHAIN_ID = Constants.REGTEST_CHAIN_ID;
    // Both deployments of the look-alike test land in the blocks before this one
    private static final long DELEGATION_ACTIVATION_BLOCK = 3;
    // slot0 += 1
    private static final byte[] COUNTER_RUNTIME = Hex.decode("60005460010160005500");
    private static final long CALL_GAS_LIMIT = 100_000L;

    @Test
    void type4Delegation_isVisibleToExtcodehash_andStoresTheAuthorityFlag() {
        World world = newWorld(0);
        Account sponsor = world.getAccountByName("sponsor");
        Account authority = new AccountBuilder(world).name("authority").build();

        RskAddress counter = deploy(world, sponsor, 0, COUNTER_RUNTIME);
        RskAddress probe = deploy(world, sponsor, 1, extcodehashProbeRuntime(authority.getAddress()));

        Transaction delegation = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .nonce(BigInteger.valueOf(2))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .gasLimit(BigInteger.valueOf(200_000))
                .receiveAddress(sponsor.getAddress())
                .value(Coin.ZERO)
                .chainId(CHAIN_ID)
                .accessList(Rskip545TestSupport.EMPTY_ACCESS_LIST)
                .authorizationList(List.of(Rskip545TestSupport.createSignedAuthorization(
                        authority.getEcKey(), counter, BigInteger.valueOf(0), CHAIN_ID)))
                .build();
        delegation.sign(sponsor.getEcKey().getPrivKeyBytes());
        connect(world, delegation);

        connect(world, legacyCall(sponsor, 3, probe));

        byte[] designator = DelegationCodeResolver.createDelegatedCode(counter);
        RepositorySnapshot state = snapshotAtBest(world);

        assertArrayEquals(designator, state.getCode(authority.getAddress()));
        assertArrayEquals(HashUtil.keccak256(designator), state.getStorageValue(probe, DataWord.ZERO).getData(),
                "EXTCODEHASH of the authority must be the hash of the delegation designator");
        assertTrue(state.hasDelegationAuthority(authority.getAddress()));
        assertTrue(state.getAccountState(authority.getAddress()).hasDelegationAuthority(),
                "the stored account state must carry the delegation authority flag");
        assertEquals(BigInteger.ONE, state.getNonce(authority.getAddress()));
    }

    /**
     * RSKIP-545 requires RSKIP-544, so both activate after the deployments, as for a contract created before
     * vetiver.
     */
    @Test
    void codeOnlyDesignatorWithoutAuthorityFlag_isNotExecutedAsDelegation() {
        // RSKIP-544 and RSKIP-545 activate at the block of the call, after the two deployments: before that, as
        // before vetiver, a contract can still be created with 0xEF-prefixed code
        World world = newWorld(DELEGATION_ACTIVATION_BLOCK);
        Account sponsor = world.getAccountByName("sponsor");

        RskAddress counter = deploy(world, sponsor, 0, COUNTER_RUNTIME);
        RskAddress lookalike = deploy(world, sponsor, 1, DelegationCodeResolver.createDelegatedCode(counter));

        RepositorySnapshot before = snapshotAtBest(world);
        assertArrayEquals(DelegationCodeResolver.createDelegatedCode(counter), before.getCode(lookalike));
        assertFalse(before.hasDelegationAuthority(lookalike), "the lookalike never signed an authorization");

        assertEquals(DELEGATION_ACTIVATION_BLOCK - 1, world.getBlockChain().getBestBlock().getNumber(),
                "both deployments precede the activation");
        Transaction call = legacyCall(sponsor, 2, lookalike);
        Block block = connect(world, call);

        TransactionReceipt receipt = receipt(world, block, call);
        assertFalse(receipt.isSuccessful(), "the designator bytes must be executed as code, and 0xEF halts the call");
        assertEquals(CALL_GAS_LIMIT, ByteUtil.byteArrayToLong(receipt.getGasUsed()), "an invalid opcode consumes the whole gas limit, unlike a revert");
        assertTrue(traceError(world, call).contains("Invalid operation code: opcode[ef]"),
                "the halt must come from the 0xEF of the designator, not from any other failure");

        RepositorySnapshot after = snapshotAtBest(world);
        assertNotEquals(DataWord.ONE, after.getStorageValue(lookalike, DataWord.ZERO),
                "the pointer must not be followed: the counter code must not run in the lookalike's storage");
        assertNotEquals(DataWord.ONE, after.getStorageValue(counter, DataWord.ZERO),
                "and it must not run in the counter's own storage either");
        assertFalse(after.hasDelegationAuthority(lookalike));
    }

    @Test
    void lookalikeDeployedBeforeRskip544_keepsRunningItsOwnCodeOnceRskip545Activates() {
        // RSKIP-544 from block 3, RSKIP-545 from block 5: the order the upgrades follow on a live network.
        World world = newWorld(3, 5);
        Account sponsor = world.getAccountByName("sponsor");

        RskAddress counter = deploy(world, sponsor, 0, COUNTER_RUNTIME);
        byte[] designator = DelegationCodeResolver.createDelegatedCode(counter);
        RskAddress lookalike = deploy(world, sponsor, 1, designator);
        assertEquals(2, world.getBlockChain().getBestBlock().getNumber(), "the lookalike must be created before RSKIP-544");

        Transaction lateCreate = createDeployTx(sponsor, 2, designator);
        Block lateBlock = connect(world, lateCreate);
        assertFalse(receipt(world, lateBlock, lateCreate).isSuccessful(), "from block 3 on, RSKIP-544 refuses the same code");

        Transaction callBefore = legacyCall(sponsor, 3, lookalike);
        Block blockBefore = connect(world, callBefore);
        assertEquals(4, blockBefore.getNumber());
        assertFalse(receipt(world, blockBefore, callBefore).isSuccessful(), "before RSKIP-545 the lookalike runs its own code and halts on 0xEF");

        Transaction callAfter = legacyCall(sponsor, 4, lookalike);
        Block blockAfter = connect(world, callAfter);
        assertEquals(5, blockAfter.getNumber());
        assertFalse(receipt(world, blockAfter, callAfter).isSuccessful(),
                "once RSKIP-545 is active the lookalike must still run its own code, not the counter it points to");

        RepositorySnapshot after = snapshotAtBest(world);
        assertArrayEquals(designator, after.getCode(lookalike));
        assertFalse(after.hasDelegationAuthority(lookalike));
        assertNotEquals(DataWord.ONE, after.getStorageValue(lookalike, DataWord.ZERO),
                "the counter code must not have run in the lookalike's storage");
    }

    private static byte[] extcodehashProbeRuntime(RskAddress target) {
        // PUSH20 target, EXTCODEHASH, PUSH1 0, SSTORE, STOP
        return ByteUtil.merge(new byte[]{0x73}, target.getBytes(), Hex.decode("3f60005500"));
    }

    private static Transaction createDeployTx(Account sender, long nonce, byte[] runtime) {
        Transaction create = Transaction.builder()
                .nonce(BigInteger.valueOf(nonce))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(300_000))
                .value(Coin.ZERO)
                .chainId(CHAIN_ID)
                .data(initCodeReturning(runtime))
                .build();
        create.sign(sender.getEcKey().getPrivKeyBytes());
        return create;
    }

    private static RskAddress deploy(World world, Account sender, long nonce, byte[] runtime) {
        connect(world, createDeployTx(sender, nonce, runtime));
        RskAddress address = new RskAddress(HashUtil.calcNewAddr(sender.getAddress().getBytes(), BigInteger.valueOf(nonce).toByteArray()));
        assertArrayEquals(runtime, snapshotAtBest(world).getCode(address), "deployment must store the runtime code");
        return address;
    }

    private static Transaction legacyCall(Account sender, long nonce, RskAddress to) {
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.valueOf(nonce))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(CALL_GAS_LIMIT))
                .receiveAddress(to)
                .value(Coin.ZERO)
                .chainId(CHAIN_ID)
                .build();
        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private static Block connect(World world, Transaction tx) {
        Block best = world.getBlockChain().getBestBlock();
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(best)
                .transactions(Collections.singletonList(tx))
                .build(world.getConfig());
        assertEquals(1, block.getTransactionsList().size());
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        return block;
    }

    private static TransactionReceipt receipt(World world, Block block, Transaction tx) {
        assertArrayEquals(tx.getHash().getBytes(), block.getTransactionsList().get(0).getHash().getBytes());
        return world.getReceiptStore()
                .getInMainChain(tx.getHash().getBytes(), world.getBlockStore())
                .orElseThrow()
                .getReceipt();
    }

    private static String traceError(World world, Transaction tx) {
        TraceModuleImpl traceModule = new TraceModuleImpl(world.getBlockChain(), world.getBlockStore(),
                world.getReceiptStore(), world.getBlockExecutor(), null, world.getBlockTxSignatureCache(),
                world.getConfig());
        JsonNode traces = traceModule.traceTransaction(tx.getHash().toJsonString());
        assertEquals(1, traces.size(), "the call must leave a single frame: nothing was delegated to");
        return traces.get(0).get("error").asText();
    }

    private static World newWorld(long delegationActivation) {
        return newWorld(delegationActivation, delegationActivation);
    }

    private static World newWorld(long rskip544Activation, long aaActivation) {
        TestSystemProperties config = new TestSystemProperties(rawConfig -> rawConfig
                .withValue("blockchain.config.consensusRules.rskip543", ConfigValueFactory.fromAnyRef(aaActivation))
                .withValue("blockchain.config.consensusRules.rskip546", ConfigValueFactory.fromAnyRef(aaActivation))
                .withValue("blockchain.config.consensusRules.rskip545", ConfigValueFactory.fromAnyRef(aaActivation))
                .withValue("blockchain.config.consensusRules.rskip544", ConfigValueFactory.fromAnyRef(rskip544Activation)));
        World world = new World(config);
        world.saveAccount("sponsor", new AccountBuilder(world).name("sponsor").balance(Coin.valueOf(1_000_000_000_000L)).build());
        return world;
    }
}
