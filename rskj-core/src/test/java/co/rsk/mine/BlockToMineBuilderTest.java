/*
 * This file is part of RskJ
 * Copyright (C) 2019 RSK Labs Ltd.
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
package co.rsk.mine;

import co.rsk.bitcoinj.params.RegTestParams;
import co.rsk.config.GasLimitConfig;
import co.rsk.config.MiningConfig;
import co.rsk.core.BlockDifficulty;
import co.rsk.core.Coin;
import co.rsk.core.DifficultyCalculator;
import co.rsk.core.bc.BlockExecutor;
import co.rsk.core.bc.BlockResult;
import co.rsk.core.bc.FamilyUtils;
import co.rsk.crypto.Keccak256;
import co.rsk.db.RepositoryLocator;
import co.rsk.validators.BlockValidationRule;
import org.ethereum.TestUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.*;
import org.ethereum.db.BlockStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.ArrayList;
import java.util.Collections;
import java.util.function.Consumer;

import static org.ethereum.crypto.HashUtil.EMPTY_TRIE_HASH;
import static org.ethereum.util.ByteUtil.EMPTY_BYTE_ARRAY;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BlockToMineBuilderTest {

    private BlockToMineBuilder blockBuilder;
    private BlockValidationRule validationRules;
    private BlockExecutor blockExecutor;
    private ActivationConfig activationConfig;
    private MinerUtils minerUtils;

    /** What MinimumGasPriceCalculator derives for the block being built, distinct from the parent's own. */
    private static final Coin BLOCK_MIN_GAS_PRICE = Coin.valueOf(42);

    @BeforeEach
    void setUp() {
        validationRules = mock(BlockValidationRule.class);

        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        MiningConfig miningConfig = mock(MiningConfig.class);
        DifficultyCalculator difficultyCalculator = mock(DifficultyCalculator.class);
        MinimumGasPriceCalculator minimumGasPriceCalculator = mock(MinimumGasPriceCalculator.class);
        minerUtils = mock(MinerUtils.class);
        SignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        activationConfig = mock(ActivationConfig.class);

        blockExecutor = mock(BlockExecutor.class);
        blockBuilder = new BlockToMineBuilder(
                activationConfig,
                miningConfig,
                repositoryLocator,
                mock(BlockStore.class),
                mock(TransactionPool.class),
                difficultyCalculator,
                new GasLimitCalculator(Constants.mainnet()),
                new ForkDetectionDataCalculator(RegTestParams.get()),
                validationRules,
                mock(MinerClock.class),
                new BlockFactory(activationConfig),
                blockExecutor,
                minimumGasPriceCalculator,
                minerUtils,
                signatureCache
        );

        BlockDifficulty blockDifficulty = mock(BlockDifficulty.class);
        Repository snapshot = mock(Repository.class);
        GasLimitConfig gasLimitConfig = new GasLimitConfig(0,0,false);

        when(minerUtils.getAllTransactions(any(), any(), any(), any())).thenReturn(new ArrayList<>());
        when(minerUtils.filterTransactions(any(), any(), any(), any(), any(), any())).thenReturn(new ArrayList<>());
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);
        when(minimumGasPriceCalculator.calculate(any())).thenReturn(BLOCK_MIN_GAS_PRICE);
        when(miningConfig.getGasLimit()).thenReturn(gasLimitConfig);
        when(miningConfig.getUncleListLimit()).thenReturn(10);
        when(miningConfig.getCoinbaseAddress()).thenReturn(TestUtils.generateAddress("coinbaseAddress"));
        when(difficultyCalculator.calcDifficulty(any(), any())).thenReturn(blockDifficulty);
    }

    @Test
    void BuildBlockHasEmptyUnclesWhenCreateAnInvalidBlock() {
        Consumer<BlockHeader> test = (parent) -> {
            BlockResult expectedResult = mock(BlockResult.class);
            ArgumentCaptor<Block> blockCaptor = ArgumentCaptor.forClass(Block.class);

            when(validationRules.isValid(any())).thenReturn(false);
            when(blockExecutor.executeAndFill(blockCaptor.capture(), any())).thenReturn(expectedResult);

            blockBuilder.build(new ArrayList<>(Collections.singletonList(parent)), new byte[0]);

            assertThat(blockCaptor.getValue().getUncleList(), empty());
        };

        runMocked(test);
    }

    @Test
    void BuildBlockHasUnclesWhenCreateAnInvalidBlock() {
        Consumer<BlockHeader> test = (parent) -> {
            BlockResult expectedResult = mock(BlockResult.class);
            ArgumentCaptor<Block> blockCaptor = ArgumentCaptor.forClass(Block.class);
            when(validationRules.isValid(any())).thenReturn(true);
            when(blockExecutor.executeAndFill(blockCaptor.capture(), any())).thenReturn(expectedResult);

            blockBuilder.build(new ArrayList<>(Collections.singletonList(parent)), new byte[0]);

            assertThat(blockCaptor.getValue().getUncleList(), hasSize(1));
        };

        runMocked(test);
    }

    private Block prepareForActivationTest() {
        Keccak256 parentHash = TestUtils.generateHash("parentHash");

        BlockHeader parent = mock(BlockHeader.class);
        when(parent.getNumber()).thenReturn(500L);
        when(parent.getHash()).thenReturn(parentHash);
        when(parent.getGasLimit()).thenReturn(new byte[0]);
        when(parent.getMinimumGasPrice()).thenReturn(mock(Coin.class));

        when(validationRules.isValid(any())).thenReturn(true);

        BlockResult expectedResult = mock(BlockResult.class);
        ArgumentCaptor<Block> blockCaptor = ArgumentCaptor.forClass(Block.class);
        when(blockExecutor.executeAndFill(blockCaptor.capture(), any())).thenReturn(expectedResult);

        blockBuilder.build(new ArrayList<>(Collections.singletonList(parent)), new byte[0]);

        return blockCaptor.getValue();
    }

    @Test
    void buildBlockBeforeUMMActivation() {
        when(activationConfig.isActive(ConsensusRule.RSKIPUMM, 501L)).thenReturn(false);
        Block actualBlock = this.prepareForActivationTest();
        assertNull(actualBlock.getHeader().getUmmRoot());
    }

    @Test
    void buildBlockAfterUMMActivation() {
        Keccak256 parentHash = TestUtils.generateHash("parentHash");

        BlockHeader parent = mock(BlockHeader.class);
        when(parent.getNumber()).thenReturn(500L);
        when(parent.getHash()).thenReturn(parentHash);
        when(parent.getGasLimit()).thenReturn(new byte[0]);
        when(parent.getMinimumGasPrice()).thenReturn(mock(Coin.class));

        when(validationRules.isValid(any())).thenReturn(true);
        when(activationConfig.isActive(ConsensusRule.RSKIPUMM, 501L)).thenReturn(true);

        BlockResult expectedResult = mock(BlockResult.class);
        ArgumentCaptor<Block> blockCaptor = ArgumentCaptor.forClass(Block.class);
        when(blockExecutor.executeAndFill(blockCaptor.capture(), any())).thenReturn(expectedResult);

        blockBuilder.build(new ArrayList<>(Collections.singletonList(parent)), new byte[0]);

        Block actualBlock = blockCaptor.getValue();
        assertThat(actualBlock.getHeader().getUmmRoot(), is(new byte[0]));
    }

    @Test
    void build_filtersTransactionsWithTheActivationsOfTheBlockBeingBuilt() {
        ActivationConfig.ForBlock activationsForNewBlock = mock(ActivationConfig.ForBlock.class);
        when(activationConfig.forBlock(501L)).thenReturn(activationsForNewBlock);

        prepareForActivationTest();

        verify(minerUtils).filterTransactions(any(), any(), any(), any(), same(activationsForNewBlock), any());
    }

    @Test
    void buildBlockBeforeRskip351() {
        when(activationConfig.getHeaderVersion(501L)).thenReturn((byte) 0x0);
        Block actualBlock = this.prepareForActivationTest();
        assertEquals(0, actualBlock.getHeader().getVersion());
    }

    @Test
    void buildBlockAfterRskip351() {
        when(activationConfig.getHeaderVersion(501L)).thenReturn((byte) 0x1);
        Block actualBlock = this.prepareForActivationTest();
        assertEquals(1, actualBlock.getHeader().getVersion());
    }


    @Test
    void transactionsAreSortedForTheMinimumGasPriceOfTheBlockBeingBuilt() {
        Consumer<BlockHeader> test = (parent) -> {
            when(validationRules.isValid(any())).thenReturn(true);
            when(blockExecutor.executeAndFill(any(), any())).thenReturn(mock(BlockResult.class));

            blockBuilder.build(new ArrayList<>(Collections.singletonList(parent)), new byte[0]);

            ArgumentCaptor<Coin> baseFee = ArgumentCaptor.forClass(Coin.class);
            verify(minerUtils).getAllTransactions(any(), baseFee.capture(), any(), any());

            assertThat(baseFee.getValue(), is(BLOCK_MIN_GAS_PRICE));
            assertThat(baseFee.getValue(), not(parent.getMinimumGasPrice()));
        };

        runMocked(test);
    }

    private void runMocked(Consumer<BlockHeader> task) {
        BlockHeader blockHeader = mock(BlockHeader.class);
        long blockNumber = 42L;
        when(blockHeader.getNumber()).thenReturn(blockNumber);
        Keccak256 blockHash = TestUtils.generateHash("mockedHash");
        when(blockHeader.getHash()).thenReturn(blockHash);
        when(blockHeader.getMinimumGasPrice()).thenReturn(mock(Coin.class));
        when(blockHeader.getGasLimit()).thenReturn(new byte[0]);
        BlockHeader relative = createBlockHeader();

        try (MockedStatic<FamilyUtils> familyUtilsMocked = mockStatic(FamilyUtils.class)) {
            familyUtilsMocked.when(() -> FamilyUtils.getUnclesHeaders(any(), eq(blockNumber + 1L), eq(blockHash), anyInt()))
                    .thenReturn(Collections.singletonList(relative));

            task.accept(blockHeader);
        }
    }

    private BlockHeader createBlockHeader() {
        return new BlockHeaderV0(
                EMPTY_BYTE_ARRAY, EMPTY_BYTE_ARRAY, TestUtils.generateAddress("blockHeader"),
                EMPTY_TRIE_HASH, null, EMPTY_TRIE_HASH,
                new Bloom().getData(), BlockDifficulty.ZERO, 1L,
                EMPTY_BYTE_ARRAY, 0L, 0L, EMPTY_BYTE_ARRAY, Coin.ZERO,
                EMPTY_BYTE_ARRAY, EMPTY_BYTE_ARRAY, EMPTY_BYTE_ARRAY, EMPTY_BYTE_ARRAY,
                Coin.ZERO, 0, false, true, false,
                new byte[0], new byte[0],null
        );
    }
}
