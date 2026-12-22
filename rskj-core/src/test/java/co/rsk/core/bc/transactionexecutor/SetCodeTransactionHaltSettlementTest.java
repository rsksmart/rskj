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
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.peg.BtcBlockStoreWithCache;
import co.rsk.peg.RepositoryBtcBlockStoreWithCache;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.db.BlockStoreDummy;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static co.rsk.RskTestUtils.createRepository;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins that a set-code transaction ending in an exceptional halt pays for the gas its receipt reports. Its one valid
 * authorization names an authority that already holds a delegation, so RSKIP545 grants a refund of
 * 25_000 - 15_500 = 9_500. The halt consumes the gas limit and the refund still applies. The gas price is 1, so the fee
 * equals the gas used.
 */
class SetCodeTransactionHaltSettlementTest {

    private static final long INITIAL_BALANCE = 1_000_000L;
    private static final byte[] UNKNOWN_BRIDGE_METHOD = Hex.decode("deadbeef");
    private static final RskAddress PREVIOUS_DELEGATE = new RskAddress("0x00000000000000000000000000000000000000aa");
    private static final RskAddress NEW_DELEGATE = new RskAddress("0x00000000000000000000000000000000000000bb");
    private static final RskAddress HALTING_CONTRACT = new RskAddress("0x00000000000000000000000000000000000000cc");

    private final ECKey senderKey = new ECKey();
    private final ECKey authorityKey = new ECKey();
    private final RskAddress sender = new RskAddress(senderKey.getAddress());
    private final RskAddress authority = new RskAddress(authorityKey.getAddress());

    private TestSystemProperties config;
    private Repository track;

    @BeforeEach
    void setUp() {
        config = new TestSystemProperties();
        track = createRepository().startTracking();
        track.createAccount(sender);
        track.addBalance(sender, Coin.valueOf(INITIAL_BALANCE));
        track.createAccount(authority);
        track.saveCode(authority, DelegationCodeResolver.createDelegatedCode(PREVIOUS_DELEGATE));
        track.createAccount(HALTING_CONTRACT);
        track.saveCode(HALTING_CONTRACT, Hex.decode("fe"));
        track.commit();
    }

    /** RSKIP692 test case 9: the Bridge runs and fails, so gas used and fee are 100_000 - 9_500. */
    @Test
    void failingPrecompile_withAuthorizationRefund_shouldChargeReportedGasUsed() {
        TransactionExecutor executor = execute(PrecompiledContracts.BRIDGE_ADDR, UNKNOWN_BRIDGE_METHOD, 100_000L);

        assertFailedAndCharged(executor, 90_500L);
    }

    /**
     * RSKIP692 test case 10: 60_000 covers the intrinsic 21_000 + 4 * 16 + 25_000 = 46_064, but not the 23_000 more that
     * the Bridge declares, so the Bridge does not run. Gas used and fee are 60_000 - 9_500.
     */
    @Test
    void precompileWithoutEnoughGas_withAuthorizationRefund_shouldChargeReportedGasUsed() {
        TransactionExecutor executor = execute(PrecompiledContracts.BRIDGE_ADDR, UNKNOWN_BRIDGE_METHOD, 60_000L);

        assertFailedAndCharged(executor, 50_500L);
    }

    /** The called code is INVALID, an exceptional halt in the EVM. Gas used and fee are 100_000 - 9_500. */
    @Test
    void invalidOpcode_withAuthorizationRefund_shouldChargeReportedGasUsed() {
        TransactionExecutor executor = execute(HALTING_CONTRACT, new byte[0], 100_000L);

        assertFailedAndCharged(executor, 90_500L);
    }

    private TransactionExecutor execute(RskAddress destination, byte[] data, long gasLimit) {
        byte chainId = config.getNetworkConstants().getChainId();
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(gasLimit))
                .maxPriorityFeePerGas(Coin.valueOf(1L))
                .maxFeePerGas(Coin.valueOf(1L))
                .receiveAddress(destination)
                .value(Coin.ZERO)
                .data(data)
                .authorizationList(List.of(Rskip545TestSupport.createSignedAuthorization(authorityKey, NEW_DELEGATE, BigInteger.ZERO, chainId)))
                .build();
        tx.sign(senderKey.getPrivKeyBytes());

        BlockGenerator blockGenerator = new BlockGenerator(Constants.regtest(), config.getActivationConfig());
        Block genesis = blockGenerator.getGenesisBlock();
        genesis.setStateRoot(track.getRoot());
        Block block = blockGenerator.createChildBlock(genesis, Collections.singletonList(tx), new ArrayList<>(), 1, null);

        TransactionExecutor executor = newTransactionExecutorFactory().newInstance(tx, 0, block.getCoinbase(), track, block, 0L);
        assertTrue(executor.executeTransaction());
        return executor;
    }

    private void assertFailedAndCharged(TransactionExecutor executor, long gasUsed) {
        TransactionReceipt receipt = executor.getReceipt();
        assertFalse(receipt.isSuccessful());
        assertEquals(BigInteger.valueOf(gasUsed), new BigInteger(1, receipt.getGasUsed()), "gas used");
        assertEquals(Coin.valueOf(gasUsed), executor.getPaidFees(), "paid fees");
        assertEquals(Coin.valueOf(INITIAL_BALANCE - gasUsed), track.getBalance(sender), "sender balance");
        assertEquals(Coin.valueOf(gasUsed), track.getBalance(PrecompiledContracts.REMASC_ADDR), "REMASC credit");
        assertArrayEquals(DelegationCodeResolver.createDelegatedCode(NEW_DELEGATE), track.getCode(authority), "delegation");
    }

    private TransactionExecutorFactory newTransactionExecutorFactory() {
        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        BtcBlockStoreWithCache.Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(config.getNetworkConstants().getBridgeConstants().getBtcParams());
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(btcBlockStoreFactory, config.getNetworkConstants().getBridgeConstants(), config.getActivationConfig(), signatureCache);
        return new TransactionExecutorFactory(
                config,
                new BlockStoreDummy(),
                null,
                new BlockFactory(config.getActivationConfig()),
                new ProgramInvokeFactoryImpl(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                signatureCache
        );
    }
}
