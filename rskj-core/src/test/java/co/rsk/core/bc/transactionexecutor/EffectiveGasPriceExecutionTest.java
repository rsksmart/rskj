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

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.core.BlockDifficulty;
import co.rsk.rpc.modules.eth.subscribe.BlockHeaderNotification;
import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import org.ethereum.config.Constants;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionBuilder;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.db.BlockStore;
import org.ethereum.db.BlockStoreDummy;
import org.ethereum.db.TransactionInfo;
import org.ethereum.rpc.dto.BlockResultDTO;
import org.ethereum.rpc.dto.TransactionReceiptDTO;
import org.ethereum.rpc.dto.TransactionResultDTO;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.Collections;
import java.util.List;
import java.util.stream.Stream;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.core.bc.BlockExecutorTest.createAccount;
import static co.rsk.core.bc.transactionexecutor.FailingTestPrecompile.FAILING_PRECOMPILE_ADDR;
import static co.rsk.core.bc.transactionexecutor.FailingTestPrecompile.WRITE_STORAGE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EffectiveGasPriceExecutionTest {

    private static final long BASE_FEE = 10L;
    private static final long TIP = 100L;
    private static final long HIGH_MAX_FEE_PER_GAS = 300L;
    private static final long LOW_MAX_FEE_PER_GAS = 105L;
    private static final long PRICE_WITH_WHOLE_TIP = BASE_FEE + TIP;

    private static final long TRANSFER_GAS = 21_000L;
    private static final long GAS_LIMIT = 100_000L;
    private static final long VALUE = 1_000L;
    private static final Coin SENDER_INITIAL_BALANCE = Coin.valueOf(100_000_000L);

    private static final DataWord GASPRICE_SLOT = DataWord.ZERO;
    private static final DataWord BASEFEE_SLOT = DataWord.ONE;

    private TestSystemProperties config;
    private Repository track;
    private Account sender;
    private RskAddress receiver;
    private Block block;
    private TransactionExecutorFactory transactionExecutorFactory;
    private BlockTxSignatureCache signatureCache;

    @BeforeEach
    void setUp() {
        config = new TestSystemProperties();
        signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        transactionExecutorFactory = new TransactionExecutorFactory(
                config,
                new BlockStoreDummy(),
                null,
                new BlockFactory(config.getActivationConfig()),
                new ProgramInvokeFactoryImpl(),
                new FailingTestPrecompile.PrecompiledContractsWithFailingContract(config, signatureCache),
                signatureCache
        );

        track = createRepository().startTracking();
        sender = createAccount("effectiveGasPriceSender", track, SENDER_INITIAL_BALANCE);
        receiver = createAccount("effectiveGasPriceReceiver", track, Coin.ZERO).getAddress();
        track.createAccount(FAILING_PRECOMPILE_ADDR);
        track.initializeStorage(FAILING_PRECOMPILE_ADDR);
        track.commit();

        BlockGenerator blockGenerator = new BlockGenerator(Constants.regtest(), config.getActivationConfig());
        Block genesis = blockGenerator.getGenesisBlock();
        genesis.setStateRoot(track.getRoot());
        block = blockGenerator.createChildBlock(genesis, Collections.emptyList(), Collections.emptyList(), 1,
                BigInteger.valueOf(BASE_FEE));
        assertEquals(Coin.valueOf(BASE_FEE), block.getMinimumGasPrice());
    }

    static Stream<Arguments> dynamicFeeCases() {
        return Stream.of(
                Arguments.of(TransactionType.TYPE_2, HIGH_MAX_FEE_PER_GAS, PRICE_WITH_WHOLE_TIP),
                Arguments.of(TransactionType.TYPE_2, LOW_MAX_FEE_PER_GAS, LOW_MAX_FEE_PER_GAS),
                Arguments.of(TransactionType.TYPE_4, HIGH_MAX_FEE_PER_GAS, PRICE_WITH_WHOLE_TIP),
                Arguments.of(TransactionType.TYPE_4, LOW_MAX_FEE_PER_GAS, LOW_MAX_FEE_PER_GAS)
        );
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("dynamicFeeCases")
    void aSuccessfulCallPaysTheEffectivePriceForTheGasItUsedAndGetsTheRestBack(
            TransactionType type, long maxFeePerGas, long expectedPrice) {
        TransactionExecutor executor = execute(dynamicFeeTx(type, maxFeePerGas, receiver, new byte[0]));

        assertNull(executor.getResult().getException());
        long gasUsed = executor.getGasConsumed();
        assertTrue(gasUsed >= TRANSFER_GAS && gasUsed < GAS_LIMIT, "some gas must be left to refund: " + gasUsed);
        Coin fee = Coin.valueOf(expectedPrice * gasUsed);
        assertEquals(fee, executor.getPaidFees());
        assertEquals(SENDER_INITIAL_BALANCE.subtract(fee).subtract(Coin.valueOf(VALUE)),
                track.getBalance(sender.getAddress()));
        assertEquals(Coin.valueOf(VALUE), track.getBalance(receiver));
    }

    @Test
    void aType2TransferUsesExactlyTheIntrinsicGas() {
        TransactionExecutor executor = execute(dynamicFeeTx(TransactionType.TYPE_2, HIGH_MAX_FEE_PER_GAS, receiver, new byte[0]));

        assertEquals(TRANSFER_GAS, executor.getGasConsumed());
        assertEquals(Coin.valueOf(PRICE_WITH_WHOLE_TIP * TRANSFER_GAS), executor.getPaidFees());
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("dynamicFeeCases")
    void aFailingPrecompileCallPaysTheEffectivePriceForTheWholeGasLimit(
            TransactionType type, long maxFeePerGas, long expectedPrice) {
        TransactionExecutor executor = execute(
                dynamicFeeTx(type, maxFeePerGas, FAILING_PRECOMPILE_ADDR, new byte[]{WRITE_STORAGE}));

        assertNotNull(executor.getResult().getException());
        Coin fee = Coin.valueOf(expectedPrice * GAS_LIMIT);
        assertEquals(fee, executor.getPaidFees());
        // nothing is refunded and the value is never transferred
        assertEquals(SENDER_INITIAL_BALANCE.subtract(fee), track.getBalance(sender.getAddress()));
        assertEquals(Coin.ZERO, track.getBalance(FAILING_PRECOMPILE_ADDR));
    }

    @Test
    void aLegacyTransactionPaysItsStatedPriceWhateverTheBaseFee() {
        long gasPrice = 50L;
        Transaction tx = signed(baseBuilder(receiver, new byte[0]).gasPrice(BigInteger.valueOf(gasPrice)));

        TransactionExecutor executor = execute(tx);

        Coin fee = Coin.valueOf(gasPrice * TRANSFER_GAS);
        assertEquals(fee, executor.getPaidFees());
        assertEquals(SENDER_INITIAL_BALANCE.subtract(fee).subtract(Coin.valueOf(VALUE)),
                track.getBalance(sender.getAddress()));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void aBalanceOneShortOfMaxFeePerGasTimesTheGasLimitIsRejected(TransactionType type) {
        setSenderBalance(mostTheTransactionCanCost().subtract(Coin.valueOf(1)));
        Coin balanceBefore = track.getBalance(sender.getAddress());

        TransactionExecutor executor = transactionExecutorFactory.newInstance(
                dynamicFeeTx(type, HIGH_MAX_FEE_PER_GAS, receiver, new byte[0]),
                0, block.getCoinbase(), track, block, 0L);

        assertFalse(executor.executeTransaction(), "the balance must cover gasLimit * maxFeePerGas, not gasLimit * the price charged");
        assertEquals("Not enough cash: Require: 30001000, Sender cash: 30000999", executor.getExecutionError());
        assertEquals(balanceBefore, track.getBalance(sender.getAddress()));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_2", "TYPE_4"})
    void aBalanceOfExactlyMaxFeePerGasTimesTheGasLimitIsAcceptedAndChargedTheEffectivePrice(TransactionType type) {
        setSenderBalance(mostTheTransactionCanCost());
        Coin balanceBefore = track.getBalance(sender.getAddress());

        TransactionExecutor executor = execute(dynamicFeeTx(type, HIGH_MAX_FEE_PER_GAS, receiver, new byte[0]));

        Coin fee = Coin.valueOf(PRICE_WITH_WHOLE_TIP * executor.getGasConsumed());
        assertEquals(fee, executor.getPaidFees());
        assertEquals(balanceBefore.subtract(fee).subtract(Coin.valueOf(VALUE)), track.getBalance(sender.getAddress()));
    }

    @Test
    void aType1TransactionPaysItsStatedPriceWhateverTheBaseFee() {
        long gasPrice = 50L;
        Transaction tx = signed(baseBuilder(receiver, new byte[0])
                .type(TransactionType.TYPE_1)
                .gasPrice(BigInteger.valueOf(gasPrice)));

        TransactionExecutor executor = execute(tx);

        Coin fee = Coin.valueOf(gasPrice * executor.getGasConsumed());
        assertEquals(fee, executor.getPaidFees());
        assertEquals(SENDER_INITIAL_BALANCE.subtract(fee).subtract(Coin.valueOf(VALUE)),
                track.getBalance(sender.getAddress()));
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("dynamicFeeCases")
    void theFeeCollectedForTheMinersIsTheEffectivePriceTimesTheGasUsed(
            TransactionType type, long maxFeePerGas, long expectedPrice) {
        assertTrue(config.isRemascEnabled());
        Coin collectedBefore = track.getBalance(PrecompiledContracts.REMASC_ADDR);

        TransactionExecutor executor = execute(dynamicFeeTx(type, maxFeePerGas, receiver, new byte[0]));

        assertEquals(Coin.valueOf(expectedPrice * executor.getGasConsumed()),
                track.getBalance(PrecompiledContracts.REMASC_ADDR).subtract(collectedBefore),
                "what the sender is charged and what is collected must be the same amount");
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("dynamicFeeCases")
    void gasPriceOpcodeReceiptAndMinedTransactionReportThePriceCharged(TransactionType type, long maxFeePerGas, long expectedPrice) {
        RskAddress probe = deployPriceProbe();
        Transaction tx = dynamicFeeTx(type, maxFeePerGas, probe, new byte[0]);

        TransactionExecutor executor = execute(tx);

        assertNull(executor.getResult().getException());
        String expectedHex = "0x" + Long.toHexString(expectedPrice);
        assertEquals(DataWord.valueOf(expectedPrice), track.getStorageValue(probe, GASPRICE_SLOT));
        assertEquals(Coin.valueOf(expectedPrice * executor.getGasConsumed()), executor.getPaidFees());
        assertEquals(expectedHex, receiptOf(executor, tx).getEffectiveGasPrice());
        assertEquals(expectedHex, new TransactionResultDTO(block, 0, tx, false, signatureCache).getGasPrice());
    }

    @Test
    void theTipAContractCanDeriveIsGasPriceMinusBaseFee() {
        RskAddress probe = deployPriceProbe();

        execute(dynamicFeeTx(TransactionType.TYPE_2, HIGH_MAX_FEE_PER_GAS, probe, new byte[0]));

        long gasPrice = track.getStorageValue(probe, GASPRICE_SLOT).longValue();
        long baseFee = track.getStorageValue(probe, BASEFEE_SLOT).longValue();
        assertEquals(TIP, gasPrice - baseFee);
    }


    @Test
    void baseFeeOpcodeBlockResultAndNewHeadsReportTheBlocksMinimumGasPrice() {
        RskAddress probe = deployPriceProbe();
        BlockStore blockStore = mock(BlockStore.class);
        when(blockStore.getTotalDifficultyForHash(any())).thenReturn(BlockDifficulty.ONE);

        execute(dynamicFeeTx(TransactionType.TYPE_2, HIGH_MAX_FEE_PER_GAS, probe, new byte[0]));

        String expectedHex = "0x" + Long.toHexString(BASE_FEE);
        BlockResultDTO blockResult = BlockResultDTO.fromBlock(block, false, blockStore, false, false, signatureCache, config.getActivationConfig());
        assertEquals(DataWord.valueOf(BASE_FEE), track.getStorageValue(probe, BASEFEE_SLOT));
        assertEquals(expectedHex, blockResult.getBaseFeePerGas());
        assertEquals(expectedHex, blockResult.getMinimumGasPrice());
        assertEquals(expectedHex, new BlockHeaderNotification(block, config.getActivationConfig()).getBaseFeePerGas());
    }

    private RskAddress deployPriceProbe() {
        // GASPRICE PUSH1 0 SSTORE, BASEFEE PUSH1 1 SSTORE, STOP: keeps what the two opcodes return in slots 0 and 1
        final byte[] PRICE_PROBE_CODE = {0x3a, 0x60, 0x00, 0x55, 0x48, 0x60, 0x01, 0x55, 0x00};
        RskAddress probe = createAccount("effectiveGasPriceProbe").getAddress();
        track.createAccount(probe);
        track.initializeStorage(probe);
        track.saveCode(probe, PRICE_PROBE_CODE);
        return probe;
    }

    private TransactionReceiptDTO receiptOf(TransactionExecutor executor, Transaction tx) {
        TransactionReceipt receipt = executor.getReceipt();
        receipt.setTransaction(tx);
        TransactionInfo txInfo = new TransactionInfo(receipt, block.getHash().getBytes(), 0);
        return new TransactionReceiptDTO(block, txInfo, signatureCache);
    }

    private static Coin mostTheTransactionCanCost() {
        return Coin.valueOf(HIGH_MAX_FEE_PER_GAS * GAS_LIMIT + VALUE);
    }

    private void setSenderBalance(Coin balance) {
        track.addBalance(sender.getAddress(), balance.subtract(track.getBalance(sender.getAddress())));
    }

    private Transaction dynamicFeeTx(TransactionType type, long maxFeePerGas, RskAddress to, byte[] data) {
        TransactionBuilder builder = baseBuilder(to, data)
                .type(type)
                .maxPriorityFeePerGas(Coin.valueOf(TIP))
                .maxFeePerGas(Coin.valueOf(maxFeePerGas));

        if (type == TransactionType.TYPE_4) {
            byte chainId = config.getNetworkConstants().getChainId();
            RskAddress delegate = new RskAddress(new ECKey().getAddress());
            builder.authorizationList(List.of(Rskip545TestSupport.createSignedAuthorization(new ECKey(), delegate, BigInteger.ZERO, chainId)));
        }

        return signed(builder);
    }

    private TransactionBuilder baseBuilder(RskAddress to, byte[] data) {
        return Transaction.builder()
                .chainId(config.getNetworkConstants().getChainId())
                .nonce(track.getNonce(sender.getAddress()))
                .gasLimit(BigInteger.valueOf(GAS_LIMIT))
                .receiveAddress(to)
                .value(BigInteger.valueOf(VALUE))
                .data(data);
    }

    private Transaction signed(TransactionBuilder builder) {
        Transaction tx = builder.build();
        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private TransactionExecutor execute(Transaction tx) {
        TransactionExecutor executor = transactionExecutorFactory.newInstance(tx, 0, block.getCoinbase(), track, block, 0L);
        assertTrue(executor.executeTransaction());
        return executor;
    }
}
