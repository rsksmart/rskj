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
import co.rsk.test.World;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import com.typesafe.config.ConfigValueFactory;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.HashUtil;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.GasCost;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.ethereum.core.Rskip545TestSupport.snapshotAtBest;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;


class Rskip545ExecutorDelegationResolutionBlockTest {

    private static final byte CHAIN_ID = Constants.REGTEST_CHAIN_ID;
    private static final long INTRINSIC = GasCost.TRANSACTION;
    private static final RskAddress CODELESS_DELEGATE = new RskAddress("0x1234567890123456789012345678901234567890");


    @ParameterizedTest(name = "a destination delegated to {0} pays the resolution over the intrinsic cost")
    @MethodSource("destinationDelegatesResolvingToEmptyCode")
    void aTransferToADelegatedEoaPaysTheResolutionOverTheIntrinsicCost(String shape, Function<World, RskAddress> delegateFor) {
        World world = newWorld();
        Account sponsor = world.getAccountByName("sponsor");
        Account authority = new AccountBuilder(world).name("authority").build();
        // The delegate is resolved against this World: one of the shapes has to be built in it.
        RskAddress delegateTarget = delegateFor.apply(world);

        long roomyLimit = INTRINSIC + 9_000L;

        Transaction toPlain = transfer(sponsor, 0, new RskAddress("0x00000000000000000000000000000000000000aa"), roomyLimit);
        TransactionReceipt plainReceipt = receipt(world, connect(world, toPlain), toPlain);
        assertEquals(INTRINSIC, ByteUtil.byteArrayToLong(plainReceipt.getGasUsed()));

        delegate(world, sponsor, 1, authority, delegateTarget);
        assertTrue(snapshotAtBest(world).isActiveDelegatedEOA(authority.getAddress()), "fixture must model a destination whose delegation is resolved");

        Transaction toDelegated = transfer(sponsor, 2, authority.getAddress(), roomyLimit);
        TransactionReceipt delegatedReceipt = receipt(world, connect(world, toDelegated), toDelegated);

        assertTrue(delegatedReceipt.isSuccessful(), "the delegate resolves to empty code, which runs and succeeds");
        assertEquals(INTRINSIC + GasCost.DELEGATION_RESOLUTION_COST,
                ByteUtil.byteArrayToLong(delegatedReceipt.getGasUsed()), "the destination's delegation is charged, unlike in EIP-7702");
    }


    static Stream<Arguments> destinationDelegatesResolvingToEmptyCode() {
        return Stream.of(
                Arguments.of("an account that does not exist", (Function<World, RskAddress>) world -> CODELESS_DELEGATE),
                Arguments.of("a precompiled contract", (Function<World, RskAddress>) world -> PrecompiledContracts.IDENTITY_ADDR),
                Arguments.of("an account that exists with no code", (Function<World, RskAddress>) world -> new AccountBuilder(world).name("codelessDelegate").balance(Coin.valueOf(1_000)).build().getAddress()));
    }


    @Test
    void aDelegatedDestinationWithCodePaysTheResolutionOnTopOfExecution() {
        World world = newWorld();
        Account sponsor = world.getAccountByName("sponsor");
        Account authority = new AccountBuilder(world).name("authority").build();

        // slot0 += 1, so the frame really executes
        RskAddress counter = deploy(world, sponsor, 0, Hex.decode("60005460010160005500"));
        delegate(world, sponsor, 1, authority, counter);

        long roomyLimit = INTRINSIC + 60_000L;

        Transaction toContract = transfer(sponsor, 2, counter, roomyLimit);
        TransactionReceipt direct = receipt(world, connect(world, toContract), toContract);

        Transaction toDelegated = transfer(sponsor, 3, authority.getAddress(), roomyLimit);
        TransactionReceipt delegated = receipt(world, connect(world, toDelegated), toDelegated);

        assertTrue(direct.isSuccessful() && delegated.isSuccessful(), "both calls run the counter");
        assertEquals(GasCost.DELEGATION_RESOLUTION_COST, ByteUtil.byteArrayToLong(delegated.getGasUsed()) - ByteUtil.byteArrayToLong(direct.getGasUsed()), "running the delegate's code must cost the same plus the resolution");
    }

    private RskAddress deploy(World world, Account sender, long nonce, byte[] runtime) {
        Transaction create = Transaction.builder()
                .nonce(BigInteger.valueOf(nonce))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(300_000))
                .value(Coin.ZERO)
                .chainId(CHAIN_ID)
                .data(Rskip545TestSupport.initCodeReturning(runtime))
                .build();
        create.sign(sender.getEcKey().getPrivKeyBytes());
        connect(world, create);
        return new RskAddress(HashUtil.calcNewAddr(sender.getAddress().getBytes(), BigInteger.valueOf(nonce).toByteArray()));
    }

    private void delegate(World world, Account sponsor, long nonce, Account authority, RskAddress target) {
        Transaction delegation = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .nonce(BigInteger.valueOf(nonce))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .gasLimit(BigInteger.valueOf(200_000))
                .receiveAddress(sponsor.getAddress())
                .value(Coin.ZERO)
                .chainId(CHAIN_ID)
                .accessList(Rskip545TestSupport.EMPTY_ACCESS_LIST)
                .authorizationList(List.of(Rskip545TestSupport.createSignedAuthorization(
                        authority.getEcKey(), target, BigInteger.ZERO, CHAIN_ID)))
                .build();
        delegation.sign(sponsor.getEcKey().getPrivKeyBytes());
        connect(world, delegation);
    }

    private Transaction transfer(Account sender, long nonce, RskAddress to, long gasLimit) {
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.valueOf(nonce))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(gasLimit))
                .receiveAddress(to)
                .value(Coin.valueOf(1))
                .chainId(CHAIN_ID)
                .build();
        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private Block connect(World world, Transaction tx) {
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(world.getBlockChain().getBestBlock())
                .transactions(Collections.singletonList(tx))
                .build(world.getConfig());
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        return block;
    }

    private TransactionReceipt receipt(World world, Block block, Transaction tx) {
        assertArrayEquals(tx.getHash().getBytes(), block.getTransactionsList().get(0).getHash().getBytes());
        return world.getReceiptStore()
                .getInMainChain(tx.getHash().getBytes(), world.getBlockStore())
                .orElseThrow()
                .getReceipt();
    }

    private World newWorld() {
        TestSystemProperties worldConfig = new TestSystemProperties(rawConfig -> rawConfig
                .withValue("blockchain.config.consensusRules.rskip543", ConfigValueFactory.fromAnyRef(0))
                .withValue("blockchain.config.consensusRules.rskip544", ConfigValueFactory.fromAnyRef(0))
                .withValue("blockchain.config.consensusRules.rskip545", ConfigValueFactory.fromAnyRef(0))
                .withValue("blockchain.config.consensusRules.rskip546", ConfigValueFactory.fromAnyRef(0)));
        World world = new World(worldConfig);
        world.saveAccount("sponsor", new AccountBuilder(world).name("sponsor").balance(Coin.valueOf(1_000_000_000_000L)).build());
        return world;
    }
}
