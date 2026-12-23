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
package co.rsk.remasc;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.core.bc.BlockExecutor;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.peg.PegTestUtils;
import co.rsk.peg.RepositoryBtcBlockStoreWithCache;
import co.rsk.test.builders.BlockChainBuilder;
import org.ethereum.TestUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.AccountState;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.Blockchain;
import org.ethereum.core.Genesis;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.Keccak256Helper;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.ethereum.core.Rskip545TestSupport.INDICATOR_TO_SLOT_0_INCREMENTER;
import static org.ethereum.core.Rskip545TestSupport.SLOT_0_INCREMENTER;
import static org.ethereum.core.Rskip545TestSupport.SLOT_0_INCREMENTING_CODE;
import static org.ethereum.core.Rskip545TestSupport.storageSlot0;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * RSKIP-545: a REMASC miner payout to a delegated account adds to its balance without running the
 * delegated code. The coinbase is delegated in the genesis state to a contract whose code adds 1 to
 * storage slot 0. The block whose fees the coinbase later earns holds a call to the coinbase, which
 * runs that code once, so slot 0 is 1 before the payout and must still be 1 after it.
 */
class RemascPayoutToDelegatedAccountTest {

    private static final long TX_GAS_LIMIT = 100_000;
    private static final ECKey COW_KEY = ECKey.fromPrivate(Keccak256Helper.keccak256("cow".getBytes()));
    private static final RskAddress COINBASE = TestUtils.generateAddress("delegatedCoinbase");

    private final TestSystemProperties config = spy(new TestSystemProperties());
    private Genesis genesis;
    private BlockChainBuilder blockchainBuilder;

    @BeforeEach
    void setUp() {
        // The activation set of the existing REMASC fee tests, which RSKIP-545 is part of.
        when(config.getActivationConfig()).thenReturn(ActivationConfigsForTest.allBut(ConsensusRule.RSKIP85));
        assertTrue(config.getActivationConfig().isActive(ConsensusRule.RSKIP545, 0));
        genesis = genesisWithDelegatedCoinbase();
        blockchainBuilder = new BlockChainBuilder().setGenesis(genesis).setConfig(config).setTesting(true);
    }

    @Test
    void minerPayoutToADelegatedCoinbase_raisesItsBalanceWithoutRunningTheDelegatedCode() {
        Blockchain blockchain = blockchainBuilder.build();
        RepositoryLocator repositoryLocator = blockchainBuilder.getRepositoryLocator();
        BlockExecutor blockExecutor = blockExecutor(repositoryLocator, blockchainBuilder);

        List<Block> blocks = simpleBlocks(genesis, 4);
        Block blockWithFees = RemascTestRunner.createBlock(genesis, blocks.get(blocks.size() - 1), PegTestUtils.createHash3(),
                COINBASE, Collections.emptyList(), null, callToCoinbase());
        blocks.add(blockWithFees);
        blocks.addAll(simpleBlocks(blockWithFees, 10));
        for (Block block : blocks) {
            blockExecutor.executeAndFillAll(block, blockchain.getBestBlock().getHeader());
            assertTrue(blockchain.tryToConnect(block).isSuccessful());
        }

        RepositorySnapshot afterCall = repositoryLocator.snapshotAt(blockWithFees.getHeader());
        assertEquals(DataWord.ONE, storageSlot0(afterCall, COINBASE), "the call to the coinbase ran the delegated code once");

        RepositorySnapshot afterPayout = repositoryLocator.snapshotAt(blockchain.getBestBlock().getHeader());
        assertTrue(afterPayout.getBalance(COINBASE).compareTo(afterCall.getBalance(COINBASE)) > 0, "the miner payout raised the balance");
        assertArrayEquals(INDICATOR_TO_SLOT_0_INCREMENTER, afterPayout.getCode(COINBASE), "the coinbase is still delegated");
        assertEquals(DataWord.ONE, storageSlot0(afterPayout, COINBASE), "the payout did not run the delegated code");
    }

    /** A plain call from the cow account to the coinbase, paying a gas price of 1. */
    private static Transaction callToCoinbase() {
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.ZERO)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(TX_GAS_LIMIT))
                .receiveAddress(COINBASE)
                .chainId(Constants.REGTEST_CHAIN_ID)
                .value(BigInteger.ZERO)
                .build();
        tx.sign(COW_KEY.getPrivKeyBytes());
        return tx;
    }

    private Genesis genesisWithDelegatedCoinbase() {
        Genesis base = (Genesis) new BlockGenerator(config.getNetworkConstants(), config.getActivationConfig())
                .getNewGenesisBlock(10_000_000L, Collections.singletonMap(COW_KEY.getAddress(), new BigInteger("1000000000000000000")));
        Map<RskAddress, AccountState> accounts = new HashMap<>(base.getAccounts());
        AccountState coinbaseState = new AccountState(BigInteger.ZERO, Coin.ZERO);
        coinbaseState.setDelegationAuthority();
        accounts.put(COINBASE, coinbaseState);
        accounts.put(SLOT_0_INCREMENTER, new AccountState(BigInteger.ZERO, Coin.ZERO));
        Map<RskAddress, byte[]> codes = Map.of(COINBASE, INDICATOR_TO_SLOT_0_INCREMENTER, SLOT_0_INCREMENTER, SLOT_0_INCREMENTING_CODE);
        Map<RskAddress, Map<DataWord, byte[]>> storages = Map.of(COINBASE, Map.of(), SLOT_0_INCREMENTER, Map.of());
        return new Genesis(config.getActivationConfig().isActive(ConsensusRule.RSKIP126, 0), accounts, codes, storages, base.getHeader());
    }

    private List<Block> simpleBlocks(Block parent, int size) {
        List<Block> chain = new ArrayList<>();
        while (chain.size() < size) {
            Block block = RemascTestRunner.createBlock(genesis, parent, PegTestUtils.createHash3(),
                    TestUtils.generateAddress("simpleBlock"), Collections.emptyList(), null);
            chain.add(block);
            parent = block;
        }
        return chain;
    }

    private BlockExecutor blockExecutor(RepositoryLocator repositoryLocator, BlockChainBuilder builder) {
        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                new RepositoryBtcBlockStoreWithCache.Factory(config.getNetworkConstants().getBridgeConstants().getBtcParams()),
                config.getNetworkConstants().getBridgeConstants(),
                config.getActivationConfig(),
                signatureCache);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(
                config,
                builder.getBlockStore(),
                null,
                new BlockFactory(config.getActivationConfig()),
                new ProgramInvokeFactoryImpl(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                signatureCache);
        return new BlockExecutor(repositoryLocator, transactionExecutorFactory, config);
    }
}
