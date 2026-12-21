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
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.db.BlockStoreDummy;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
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

class EffectiveGasPriceExecutionTest {

    private static final long BASE_FEE = 10L;
    private static final long TIP = 100L;
    private static final long LOOSE_FEE_CAP = 300L;
    private static final long BINDING_FEE_CAP = 105L;
    private static final long PRICE_WITH_WHOLE_TIP = BASE_FEE + TIP;

    private static final long TRANSFER_GAS = 21_000L;
    private static final long GAS_LIMIT = 100_000L;
    private static final long VALUE = 1_000L;
    private static final Coin SENDER_INITIAL_BALANCE = Coin.valueOf(100_000_000L);

    private TestSystemProperties config;
    private Repository track;
    private Account sender;
    private RskAddress receiver;
    private Block block;
    private TransactionExecutorFactory transactionExecutorFactory;

    @BeforeEach
    void setUp() {
        config = new TestSystemProperties();
        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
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

    static Stream<Arguments> feeCappedCases() {
        return Stream.of(
                Arguments.of(TransactionType.TYPE_2, LOOSE_FEE_CAP, PRICE_WITH_WHOLE_TIP),
                Arguments.of(TransactionType.TYPE_2, BINDING_FEE_CAP, BINDING_FEE_CAP),
                Arguments.of(TransactionType.TYPE_4, LOOSE_FEE_CAP, PRICE_WITH_WHOLE_TIP),
                Arguments.of(TransactionType.TYPE_4, BINDING_FEE_CAP, BINDING_FEE_CAP)
        );
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("feeCappedCases")
    void aSuccessfulCallPaysTheEffectivePriceForTheGasItUsedAndGetsTheRestBack(
            TransactionType type, long maxFeePerGas, long expectedPrice) {
        TransactionExecutor executor = execute(feeCapped(type, maxFeePerGas, receiver, new byte[0]));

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
        TransactionExecutor executor = execute(feeCapped(TransactionType.TYPE_2, LOOSE_FEE_CAP, receiver, new byte[0]));

        assertEquals(TRANSFER_GAS, executor.getGasConsumed());
        assertEquals(Coin.valueOf(PRICE_WITH_WHOLE_TIP * TRANSFER_GAS), executor.getPaidFees());
    }

    @ParameterizedTest(name = "{0} with maxFeePerGas {1} pays {2}")
    @MethodSource("feeCappedCases")
    void aFailingPrecompileCallPaysTheEffectivePriceForTheWholeGasLimit(
            TransactionType type, long maxFeePerGas, long expectedPrice) {
        TransactionExecutor executor = execute(
                feeCapped(type, maxFeePerGas, FAILING_PRECOMPILE_ADDR, new byte[]{WRITE_STORAGE}));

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

    @Test
    void aBalanceOneShortOfTheFeeCapTimesTheGasLimitIsRejected() {
        setSenderBalance(mostTheTransactionCanCost().subtract(Coin.valueOf(1)));
        Coin balanceBefore = track.getBalance(sender.getAddress());

        TransactionExecutor executor = transactionExecutorFactory.newInstance(
                feeCapped(TransactionType.TYPE_2, LOOSE_FEE_CAP, receiver, new byte[0]),
                0, block.getCoinbase(), track, block, 0L);

        assertFalse(executor.executeTransaction(),
                "the balance must cover gasLimit * maxFeePerGas, not gasLimit * the price charged");
        assertEquals(balanceBefore, track.getBalance(sender.getAddress()));
    }

    @Test
    void aBalanceOfExactlyTheFeeCapTimesTheGasLimitIsAcceptedAndChargedTheEffectivePrice() {
        setSenderBalance(mostTheTransactionCanCost());
        Coin balanceBefore = track.getBalance(sender.getAddress());

        TransactionExecutor executor = execute(feeCapped(TransactionType.TYPE_2, LOOSE_FEE_CAP, receiver, new byte[0]));

        Coin fee = Coin.valueOf(PRICE_WITH_WHOLE_TIP * TRANSFER_GAS);
        assertEquals(fee, executor.getPaidFees());
        assertEquals(balanceBefore.subtract(fee).subtract(Coin.valueOf(VALUE)), track.getBalance(sender.getAddress()));
    }

    private static Coin mostTheTransactionCanCost() {
        return Coin.valueOf(LOOSE_FEE_CAP * GAS_LIMIT + VALUE);
    }

    private void setSenderBalance(Coin balance) {
        track.addBalance(sender.getAddress(), balance.subtract(track.getBalance(sender.getAddress())));
    }

    private Transaction feeCapped(TransactionType type, long maxFeePerGas, RskAddress to, byte[] data) {
        TransactionBuilder builder = baseBuilder(to, data)
                .type(type)
                .maxPriorityFeePerGas(Coin.valueOf(TIP))
                .maxFeePerGas(Coin.valueOf(maxFeePerGas));

        if (type == TransactionType.TYPE_4) {
            byte chainId = config.getNetworkConstants().getChainId();
            RskAddress delegate = new RskAddress(new ECKey().getAddress());
            builder.authorizationList(List.of(
                    Rskip545TestSupport.createSignedAuthorization(new ECKey(), delegate, BigInteger.ZERO, chainId)));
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
