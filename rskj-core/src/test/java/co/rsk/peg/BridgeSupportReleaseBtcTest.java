/*
 * This file is part of RskJ
 * Copyright (C) 2017 RSK Labs Ltd.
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
package co.rsk.peg;

import static co.rsk.peg.BridgeEventsTestUtils.*;
import static co.rsk.peg.BridgeSupportTestUtil.*;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.createHash;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.crypto.TransactionSignature;
import co.rsk.bitcoinj.script.Script;
import co.rsk.bitcoinj.script.ScriptBuilder;
import co.rsk.bitcoinj.store.BlockStoreException;
import co.rsk.core.RskAddress;
import co.rsk.core.bc.transactionexecutor.DelegatedEoaTestSupport;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.bitcoin.BitcoinTestUtils;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.btcLockSender.BtcLockSenderProvider;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.constants.BridgeTestNetConstants;
import co.rsk.peg.federation.*;
import co.rsk.peg.federation.constants.FederationConstants;
import co.rsk.peg.feeperkb.FeePerKbSupport;
import co.rsk.peg.feeperkb.FeePerKbStorageProviderImpl;
import co.rsk.peg.feeperkb.FeePerKbSupportImpl;
import co.rsk.peg.pegininstructions.PeginInstructionsProvider;
import co.rsk.peg.storage.BridgeStorageAccessorImpl;
import co.rsk.peg.storage.StorageAccessor;
import co.rsk.peg.utils.*;
import co.rsk.test.builders.BridgeSupportBuilder;
import co.rsk.test.builders.FederationSupportBuilder;
import java.io.IOException;
import java.math.BigInteger;
import java.util.*;

import co.rsk.test.builders.UTXOBuilder;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.*;
import org.ethereum.crypto.ECKey;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.LogInfo;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.InternalTransaction;
import org.ethereum.vm.program.Program;
import org.junit.jupiter.api.*;

class BridgeSupportReleaseBtcTest {
    private static final BigInteger NONCE = new BigInteger("0");
    private static final BigInteger GAS_PRICE = new BigInteger("100");
    private static final BigInteger GAS_LIMIT = new BigInteger("1000");
    private static final String DATA = "80af2871";
    private static final ECKey SENDER = RskTestUtils.getEcKeyFromSeed("sender");
    private static final RskAddress BRIDGE_ADDRESS = PrecompiledContracts.BRIDGE_ADDR;
    private static final BridgeConstants BRIDGE_CONSTANTS = BridgeMainNetConstants.getInstance();
    private static final FederationConstants FEDERATION_CONSTANTS = BRIDGE_CONSTANTS.getFederationConstants();
    private static final NetworkParameters NETWORK_PARAMETERS = BRIDGE_CONSTANTS.getBtcParams();
    private static final ActivationConfig.ForBlock ACTIVATIONS_ALL = ActivationConfigsForTest.all().forBlock(0L);
    private static final RskAddress SENDER_ADDRESS = new RskAddress(SENDER.getAddress());
    // the btc address the pegouts are sent to, derived from the sender public key
    private static final Address SENDER_BTC_ADDRESS = BtcECKey.fromPublicOnly(SENDER.getPubKey(true)).toAddress(NETWORK_PARAMETERS);

    private Federation activeFederation;
    private Repository repository;
    private BridgeEventLogger eventLogger;
    private BridgeStorageProvider bridgeStorageProvider;
    private FederationStorageProvider federationStorageProvider;
    private BridgeSupport bridgeSupport;
    private Transaction releaseTx;
    private BridgeSupportBuilder bridgeSupportBuilder;
    private FederationSupport federationSupport;
    private SignatureCache signatureCache;
    private FeePerKbSupport feePerKbSupport;

    @BeforeEach
    void setUpOnEachTest() {
        signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        activeFederation = P2shErpFederationBuilder.builder().build();
        repository = spy(RskTestUtils.createRepository());
        eventLogger = mock(BridgeEventLogger.class);
        bridgeStorageProvider = new BridgeStorageProvider(
            repository,
            NETWORK_PARAMETERS,
            ACTIVATIONS_ALL
        );
        StorageAccessor bridgeStorageAccessor = new BridgeStorageAccessorImpl(repository);
        federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
        federationStorageProvider.setNewFederation(activeFederation);
        setUpUTXOs();

        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(FEDERATION_CONSTANTS)
            .withFederationStorageProvider(federationStorageProvider)
            .build();

        bridgeSupportBuilder = BridgeSupportBuilder.builder();
        feePerKbSupport = mock(FeePerKbSupportImpl.class);
        when(feePerKbSupport.getFeePerKb()).thenReturn(Coin.valueOf(5_000L));
        bridgeSupport = spy(bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withRepository(repository)
            .withEventLogger(eventLogger)
            .withActivations(ACTIVATIONS_ALL)
            .withSignatureCache(signatureCache)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .build());
        releaseTx = buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(Coin.COIN));
    }

    @Test
    void noLogEvents_before_papyrus() throws IOException {
        ActivationConfig.ForBlock wasabiActivation = ActivationConfigsForTest.wasabi100().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, wasabiActivation);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequested(any(byte[].class), any(BtcTransaction.class), any(Coin.class));
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void eventLogger_logReleaseBtcRequested_after_papyrus_before_iris() throws IOException {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, papyrusActivations);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequested(any(byte[].class), any(BtcTransaction.class), any(Coin.class));
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void eventLogger_logReleaseBtcRequested_after_iris() throws IOException {
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequested(any(byte[].class), any(BtcTransaction.class), any(Coin.class));
        verify(eventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void eventLogger_logReleaseBtcRequested_release_before_papyrus_and_updateCollections_after_papyrus() throws IOException {
        ActivationConfig.ForBlock wasabiActivations = ActivationConfigsForTest.wasabi100().forBlock(0L);
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, wasabiActivations);
        bridgeSupport.releaseBtc(releaseTx);

        bridgeSupport = initBridgeSupport(eventLogger, papyrusActivations);
        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequested(any(byte[].class), any(BtcTransaction.class), any(Coin.class));
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void release_before_papyrus_no_events_emitted() throws IOException {
        ActivationConfig.ForBlock wasabiActivations = ActivationConfigsForTest.wasabi100().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, wasabiActivations);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(new ECKey().getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        verify(eventLogger, never()).logReleaseBtcRequested(any(byte[].class), any(BtcTransaction.class), any(Coin.class));
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void release_after_papyrus_before_iris() throws IOException {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, papyrusActivations);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(new ECKey().getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        verify(eventLogger, times(1)).logReleaseBtcRequested(
            any(byte[].class),
            any(BtcTransaction.class),
            any(Coin.class)
        );
    }

    @Test
    void release_after_iris_before_fingerroot() throws IOException {
        ActivationConfig.ForBlock hopActivations = ActivationConfigsForTest.hop400().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(BRIDGE_CONSTANTS, hopActivations, logInfo));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, hopActivations);

        // Get a value between old and new minimum pegout values
        Coin middle = BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue().subtract(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()).div(2);
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().add(middle);
        assertTrue(value.isLessThan(BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue()));
        assertTrue(value.isGreaterThan(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()));
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(4, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequested(
            any(byte[].class),
            any(BtcTransaction.class),
            any(Coin.class)
        );
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
        verify(bridgeEventLogger, times(1)).logBatchPegoutCreated(any(), any());

        assertLogReleaseRequestReceivedLegacy(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, value);
    }

    @Test
    void logReleaseBtcRequestReceived_after_fingerroot_before_lovell_shouldLogValueInSatoshis() throws IOException {
        ActivationConfig.ForBlock arrowheadActivations = ActivationConfigsForTest.arrowhead600().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            arrowheadActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, arrowheadActivations);

        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(BRIDGE_CONSTANTS.getMinimumPegoutTxValue());
        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(4, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequested(
            any(byte[].class),
            any(BtcTransaction.class),
            any(Coin.class)
        );
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
        verify(bridgeEventLogger, times(1)).logBatchPegoutCreated(any(), any());

        assertLogReleaseRequestReceivedBeforeLovell(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, pegoutRequestValue.toBitcoin());
    }

    @Test
    void release_after_lovell_logPegoutTransactionCreated_use_value_in_weis() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, ACTIVATIONS_ALL);

        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(BRIDGE_CONSTANTS.getMinimumPegoutTxValue());
        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(5, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequested(
            any(byte[].class),
            any(BtcTransaction.class),
            any(Coin.class)
        );
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
        verify(bridgeEventLogger, times(1)).logBatchPegoutCreated(any(), any());
        verify(bridgeEventLogger, times(1)).logPegoutTransactionCreated(any(), any());

        assertLogReleaseRequestReceived(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, pegoutRequestValue);
    }

    @Test
    void release_after_papyrus_before_iris_rejected_lowAmount() throws IOException {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            papyrusActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, papyrusActivations);

        releaseTx = buildReleaseRskTx(co.rsk.core.Coin.ZERO);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());

        assertEquals(1, logInfo.size());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
    }

    @Test
    void release_after_iris_rejected_lowAmount() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, ACTIVATIONS_ALL);

        releaseTx = buildReleaseRskTx(co.rsk.core.Coin.ZERO);
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, times(1)).transfer(
            argThat(a -> a.equals(BRIDGE_ADDRESS)),
            argThat(a -> a.equals(new RskAddress(SENDER.getAddress()))),
            argThat(a -> a.equals(co.rsk.core.Coin.fromBitcoin(Coin.ZERO)))
        );

        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(2, logInfo.size());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestRejected(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
    }

    @Test
    void release_after_papyrus_before_iris_rejected_contractCaller_throws_exception() {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        bridgeSupport = initBridgeSupport(eventLogger, papyrusActivations);
        releaseTx = buildReleaseRskTx_fromContract(co.rsk.core.Coin.fromBitcoin(Coin.COIN));

        assertThrows(Program.OutOfGasException.class, () -> bridgeSupport.releaseBtc(releaseTx));
    }

    @Test
    void release_after_iris_rejected_contractCaller_emits_rejection_event() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, ACTIVATIONS_ALL);

        releaseTx = buildReleaseRskTx_fromContract(co.rsk.core.Coin.fromBitcoin(Coin.COIN));
        bridgeSupport.releaseBtc(releaseTx);

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());
        bridgeSupport.updateCollections(rskTx);

        verify(repository, never()).transfer(
            any(), any(), any()
        );

        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        assertEquals(2, logInfo.size());

        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestRejected(any(), any(), any());
        verify(bridgeEventLogger, times(1)).logUpdateCollections(any());
    }

    @Test
    void release_after_fingerroot() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, ACTIVATIONS_ALL);

        // Get a value between old and new minimum pegout values
        Coin middle = BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue().subtract(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()).div(2);
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().add(middle);
        assertTrue(value.isLessThan(BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue()));
        assertTrue(value.isGreaterThan(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()));
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());

        assertLogReleaseRequestReceived(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, co.rsk.core.Coin.fromBitcoin(value));
    }

    @Test
    void release_before_iris() throws IOException {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            papyrusActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, papyrusActivations);

        // Get a value between old and new minimum pegout values
        Coin middle = BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue().subtract(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()).div(2);
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().add(middle);
        assertTrue(value.isLessThan(BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue()));
        assertTrue(value.isGreaterThan(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()));
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(0, logInfo.size());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void release_before_iris_minimum_exclusive() throws IOException {
        ActivationConfig.ForBlock papyrusActivations = ActivationConfigsForTest.papyrus200().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            papyrusActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, papyrusActivations);

        // Get a value exactly to legacy minimum
        Coin value = BRIDGE_CONSTANTS.getLegacyMinimumPegoutTxValue();
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(0, logInfo.size());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(bridgeEventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    @Test
    void release_after_iris_before_fingerroot_minimum_inclusive() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            irisActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, irisActivations);

        // Get a value exactly to current minimum
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue();
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());

        assertLogReleaseRequestReceivedLegacy(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, value);
    }

    @Test
    void release_after_fingerroot_minimum_inclusive() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        BridgeEventLoggerImpl bridgeEventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(bridgeEventLogger, ACTIVATIONS_ALL);

        // Get a value exactly to current minimum
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue();
        bridgeSupport.releaseBtc(buildReleaseRskTx(co.rsk.core.Coin.fromBitcoin(value)));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(bridgeEventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());

        assertLogReleaseRequestReceived(logInfo, SENDER_ADDRESS, SENDER_BTC_ADDRESS, co.rsk.core.Coin.fromBitcoin(value));
    }

    @Test
    void release_verify_fee_below_fee_is_rejected() throws IOException {
        Coin value = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().add(Coin.SATOSHI);
        testPegoutMinimumWithFeeVerificationRejectedByFeeAboveValue(Coin.COIN, co.rsk.core.Coin.fromBitcoin(value), ACTIVATIONS_ALL);
    }

    @Test
    void release_verify_fee_above_fee_but_below_gap_is_rejected_before_hop() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);
        Coin feePerKB = Coin.COIN;

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            irisActivations,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, irisActivations)
        );
        Coin value = feePerKB.div(1000).times(pegoutSize);
        testPegoutMinimumWithFeeVerificationRejectedByFeeAboveValue(feePerKB, co.rsk.core.Coin.fromBitcoin(value), irisActivations);
    }

    @Test
    void release_verify_fee_above_fee_but_below_gap_is_rejected_after_hop() throws IOException {
        Coin feePerKB = Coin.COIN;

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            ACTIVATIONS_ALL,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, ACTIVATIONS_ALL)
        );
        Coin value = feePerKB.div(1000).times(pegoutSize);
        testPegoutMinimumWithFeeVerificationRejectedByFeeAboveValue(feePerKB, co.rsk.core.Coin.fromBitcoin(value), ACTIVATIONS_ALL);
    }

    @Test
    void release_verify_fee_above_fee_but_below_minimum_is_rejected() throws IOException {
        Coin valueBelowMinimum =  BRIDGE_CONSTANTS.getMinimumPegoutTxValue().minus(Coin.SATOSHI);
        testPegoutMinimumWithFeeVerificationRejectedByLowAmount(
            Coin.MILLICOIN,
            co.rsk.core.Coin.fromBitcoin(valueBelowMinimum)
        );
    }

    @Test
    void release_verify_fee_above_fee_and_minimum_is_accepted() throws IOException {
        testPegoutMinimumWithFeeVerificationPass(Coin.COIN, co.rsk.core.Coin.fromBitcoin(Coin.FIFTY_COINS));
    }

    @Test
    void processPegoutsIndividually_before_hop() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);

        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        Coin value = Coin.COIN.multiply(3);
        UTXO utxo = UTXOBuilder.builder()
            .withValue(value)
            .withScriptPubKey(outputScript)
            .build();
        utxos.add(utxo);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, irisActivations)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN))
        ));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(irisActivations)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        // assert pegouts were not batched
        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());

        verify(bridgeStorageProvider, never()).getNextPegoutHeight();
        verify(bridgeStorageProvider, never()).setNextPegoutHeight(any(Long.class));
    }

    @Test
    void processPegoutsInBatch_after_hop() throws IOException {
        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        Coin value = Coin.COIN.multiply(4);
        UTXO utxo = UTXOBuilder.builder()
            .withValue(value)
            .withScriptPubKey(outputScript)
            .build();
        utxos.add(utxo);

        ReleaseRequestQueue pegoutRequests = new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.MILLICOIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.MILLICOIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.MILLICOIN)
        ));

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(pegoutRequests);
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        Coin totalValue = pegoutRequests.getEntries()
            .stream()
            .map(ReleaseRequestQueue.Entry::getAmount)
            .reduce(Coin.ZERO, Coin::add);

        List<Keccak256> rskHashesList = pegoutRequests.getEntries()
            .stream()
            .map(ReleaseRequestQueue.Entry::getRskTxHash)
            .toList();

        bridgeSupport = bridgeSupportBuilder
            .withActivations(ACTIVATIONS_ALL)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withEventLogger(eventLogger)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());

        BtcTransaction generatedTransaction = bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).iterator().next().getBtcTransaction();

        verify(bridgeStorageProvider, times(1)).getNextPegoutHeight();
        verify(bridgeStorageProvider, times(1)).setNextPegoutHeight(any(Long.class));

        verify(eventLogger, times(1)).logBatchPegoutCreated(generatedTransaction.getHash(), rskHashesList);
        verify(eventLogger, times(1)).logReleaseBtcRequested(rskTx.getHash().getBytes(), generatedTransaction, totalValue);
    }

    @Test
    void processPegoutsInBatch_after_hop_next_pegout_height_not_reached() throws IOException {
        Block executionBlock = mock(Block.class);
        when(executionBlock.getNumber()).thenReturn(100L);

        long executionBlockNumber = executionBlock.getNumber();

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getNextPegoutHeight()).thenReturn(Optional.of(executionBlockNumber + BRIDGE_CONSTANTS.getNumberOfBlocksBetweenPegouts() - 1));
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.MILLICOIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.MILLICOIN)
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withExecutionBlock(executionBlock)
            .withActivations(ACTIVATIONS_ALL)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        verify(bridgeStorageProvider, times(1)).getNextPegoutHeight();
        verify(bridgeStorageProvider, never()).setNextPegoutHeight(any(Long.class));

        assertEquals(2, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void processPegoutsInBatch_hop_activation_no_requests_in_queue_updates_next_pegout_height() throws IOException {
        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getNextPegoutHeight()).thenReturn(Optional.of(100L));
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Collections.emptyList()));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        Block executionBlock = mock(Block.class);
        when(executionBlock.getNumber()).thenReturn(100L);

        bridgeSupport = bridgeSupportBuilder
            .withActivations(ACTIVATIONS_ALL)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withExecutionBlock(executionBlock)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        long nextPegoutHeight = executionBlock.getNumber() + BRIDGE_CONSTANTS.getNumberOfBlocksBetweenPegouts();

        verify(bridgeStorageProvider, times(1)).getNextPegoutHeight();
        verify(bridgeStorageProvider, times(1)).setNextPegoutHeight(nextPegoutHeight);
    }

    @Test
    void processPegoutsInBatch_after_hop_Insufficient_Money() throws IOException {
        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        Coin value = Coin.COIN.multiply(4);
        UTXO utxo = UTXOBuilder.builder()
            .withValue(value)
            .withScriptPubKey(outputScript)
            .build();
        utxos.add(utxo);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.COIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "four"), Coin.COIN),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "five"), Coin.COIN)
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withActivations(ACTIVATIONS_ALL)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        // Insufficient_Money i.e 4 BTC UTXO Available For 5 BTC Transaction.
        // Pegout requests can't be processed and remains in the queue
        assertEquals(5, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void processPegoutsInBatch_whenMaxTxSizeExceeded_lovellActivations_dividesRequestsTwice() throws IOException {
        ActivationConfig.ForBlock lovellActivations = ActivationConfigsForTest.lovell700().forBlock(0L);

        int numberOfUtxos = 310;
        List<UTXO> utxos = UTXOBuilder.builder()
            .withScriptPubKey(activeFederation.getP2SHScript())
            .buildMany(numberOfUtxos, i -> createHash(i + 1));

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, lovellActivations)).thenReturn(utxos);
        when(federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, lovellActivations)).thenReturn(activeFederation);
        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(FEDERATION_CONSTANTS)
            .withFederationStorageProvider(federationStorageProvider)
            .withActivations(lovellActivations)
            .build();

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(PegTestUtils.createReleaseRequestQueueEntries(300)));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withActivations(lovellActivations)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withFederationSupport(federationSupport)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        // First Half of the PegoutRequests 300 / 2 = 150 Is Batched For The First Time
        assertEquals(150, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(lovellActivations).size());

        rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        // The Rest PegoutRequests 300 / 2 = 150 Is Batched The 2nd Time updateCollections Is Called
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(2, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(lovellActivations).size());
    }

    @Test
    void processPegoutsInBatch_after_hop_when_max_size_exceeded_for_one_pegout() throws IOException {
        int numberOfUtxos = 700;
        List<UTXO> utxos = UTXOBuilder.builder()
            .withScriptPubKey(activeFederation.getP2SHScript())
            .buildMany(numberOfUtxos, i -> createHash(i + 1));

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Collections.singletonList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(700))
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withActivations(ACTIVATIONS_ALL)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void processPegoutsInBatch_after_hop_when_max_size_exceeded_for_two_pegout() throws IOException {
        int numberOfUtxos = 1400;
        List<UTXO> utxos = UTXOBuilder.builder()
            .withScriptPubKey(activeFederation.getP2SHScript())
            .buildMany(numberOfUtxos, i -> createHash(i + 1));

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(700)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN.multiply(700))
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withActivations(ACTIVATIONS_ALL)
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(2, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void processPegoutsIndividually_before_hop_no_funds_to_process_any_requests() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);

        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        int numberOfUtxos = 2;
        for (int i = 0; i < numberOfUtxos; i++) {
            Sha256Hash transactionHash = createHash(i + 1);
            UTXO utxo = UTXOBuilder.builder()
                .withScriptPubKey(outputScript)
                .withTransactionHash(transactionHash)
                .build();
            utxos.add(utxo);
        }

        List<ReleaseRequestQueue.Entry> entries = Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(5)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN.multiply(4)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.COIN.multiply(3))
        );

        ReleaseRequestQueue originalPegoutRequests = new ReleaseRequestQueue(entries);
        ReleaseRequestQueue pegoutRequests = new ReleaseRequestQueue(entries);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, irisActivations)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(pegoutRequests);
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(irisActivations)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(originalPegoutRequests, bridgeStorageProvider.getReleaseRequestQueue());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void processPegoutsIndividually_before_hop_no_funds_to_process_any_requests_order_changes_in_queue() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);

        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        int numberOfUtxos = 2;
        for (int i = 0; i < numberOfUtxos; i++) {
            Sha256Hash transactionHash = createHash(i + 1);
            UTXO utxo = UTXOBuilder.builder()
                .withScriptPubKey(outputScript)
                .withTransactionHash(transactionHash)
                .build();
            utxos.add(utxo);
        }

        List<ReleaseRequestQueue.Entry> entries = new ArrayList<>();
        int entriesSizeAboveMaxIterations = BridgeSupport.MAX_RELEASE_ITERATIONS + 10;
        for (int i = 0; i < entriesSizeAboveMaxIterations; i++) {
            entries.add(
                new ReleaseRequestQueue.Entry(
                    BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), String.valueOf(i)),
                    Coin.COIN.multiply(5)
                )
            );
        }

        List<ReleaseRequestQueue.Entry> expectedEntries = new ArrayList<>();
        expectedEntries.addAll(entries.subList(BridgeSupport.MAX_RELEASE_ITERATIONS, entries.size()));
        expectedEntries.addAll(entries.subList(0, BridgeSupport.MAX_RELEASE_ITERATIONS));

        ReleaseRequestQueue expectedPegoutRequests = new ReleaseRequestQueue(expectedEntries);
        ReleaseRequestQueue originalPegoutRequests = new ReleaseRequestQueue(entries);
        ReleaseRequestQueue pegoutRequests = new ReleaseRequestQueue(entries);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, irisActivations)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(pegoutRequests);
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(irisActivations)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertNotEquals(originalPegoutRequests, bridgeStorageProvider.getReleaseRequestQueue());
        assertEquals(expectedPegoutRequests, bridgeStorageProvider.getReleaseRequestQueue());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void check_wallet_balance_before_hop_process_at_least_one_request() throws IOException {
        ActivationConfig.ForBlock irisActivations = ActivationConfigsForTest.iris300().forBlock(0L);

        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        Coin value = Coin.COIN.multiply(2);
        UTXO utxo = UTXOBuilder.builder()
            .withValue(value)
            .withScriptPubKey(outputScript)
            .build();
        utxos.add(utxo);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, irisActivations)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(4)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN.multiply(3)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.COIN.multiply(2))
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(irisActivations)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        // 2 remains in queue, 1 is processed to the transaction set
        assertEquals(2, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());
    }

    @Test
    void check_wallet_balance_after_hop_process_no_requests() throws IOException {
        List<Coin> utxoValues = Arrays.asList(Coin.COIN.multiply(4), Coin.COIN.multiply(4), Coin.COIN.multiply(3));
        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        for (int i = 0; i < utxoValues.size(); i++) {
                Sha256Hash transactionHash = createHash(i + 1);
                UTXO utxo = UTXOBuilder.builder()
                    .withScriptPubKey(outputScript)
                    .withTransactionHash(transactionHash)
                    .withValue(utxoValues.get(i))
                    .build();
                utxos.add(utxo);
        }

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(5)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN.multiply(4)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.COIN.multiply(3))
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(ACTIVATIONS_ALL)
            .withEventLogger(eventLogger)
            .build();

        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(3, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());

        verify(eventLogger, never()).logBatchPegoutCreated(any(), any());
        verify(bridgeStorageProvider, never()).setNextPegoutHeight(any(Long.class));
    }

    @Test
    void check_wallet_balance_after_hop_process_all_requests_when_utxos_available() throws IOException {
        List<Coin> utxoValues = Arrays.asList(Coin.COIN.multiply(4), Coin.COIN.multiply(4), Coin.COIN.multiply(3));
        List<UTXO> utxos = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());

        for (int i = 0; i < utxoValues.size(); i++) {
            Sha256Hash transactionHash = createHash(i + 1);
            UTXO utxo = UTXOBuilder.builder()
                .withScriptPubKey(outputScript)
                .withTransactionHash(transactionHash)
                .withValue(utxoValues.get(i))
                .build();
            utxos.add(utxo);
        }

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);
        when(federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, ACTIVATIONS_ALL)).thenReturn(activeFederation);

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getReleaseRequestQueue()).thenReturn(new ReleaseRequestQueue(Arrays.asList(
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "one"), Coin.COIN.multiply(5)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "two"), Coin.COIN.multiply(4)),
            new ReleaseRequestQueue.Entry(BitcoinTestUtils.createP2PKHAddress(BRIDGE_CONSTANTS.getBtcParams(), "three"), Coin.COIN.multiply(3))
        )));
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(new PegoutsWaitingForConfirmations(Collections.emptySet()));

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(ACTIVATIONS_ALL)
            .withEventLogger(eventLogger)
            .build();

        // First Call To updateCollections
        Transaction rskTx = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx);

        assertEquals(3, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());

        verify(eventLogger, never()).logBatchPegoutCreated(any(), any());
        verify(bridgeStorageProvider, never()).setNextPegoutHeight(any(Long.class));

        UTXO utxo = UTXOBuilder.builder()
            .withScriptPubKey(outputScript)
            .build();

        utxos.add(utxo);
        when(federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL)).thenReturn(utxos);
        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(FEDERATION_CONSTANTS)
            .withFederationStorageProvider(federationStorageProvider)
            .withActivations(ACTIVATIONS_ALL)
            .build();

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withActivations(ACTIVATIONS_ALL)
            .withEventLogger(eventLogger)
            .withFederationSupport(federationSupport)
            .build();

        // Second Call To updateCollections
        Transaction rskTx2 = buildUpdateTx();
        bridgeSupport.updateCollections(rskTx2);

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).size());

        verify(eventLogger, times(1)).logBatchPegoutCreated(any(), any());
        verify(bridgeStorageProvider, times(1)).setNextPegoutHeight(any(Long.class));
    }

    private void testPegoutMinimumWithFeeVerificationPass(Coin feePerKB, co.rsk.core.Coin pegoutRequestedValue) throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);
        when(feePerKbSupport.getFeePerKb()).thenReturn(feePerKB);

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            ACTIVATIONS_ALL,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, ACTIVATIONS_ALL)
        );
        Coin minValueAccordingToFee = feePerKbSupport.getFeePerKb().div(1000).times(pegoutSize);
        Coin minValueWithGapAboveFee = minValueAccordingToFee.add(minValueAccordingToFee.times(
            BRIDGE_CONSTANTS.getMinimumPegoutValuePercentageToReceiveAfterFee()).div(100));

        Coin valueToRelease = pegoutRequestedValue.toBitcoin();
        assertFalse(valueToRelease.isLessThan(minValueWithGapAboveFee) ||
            valueToRelease.isLessThan(BRIDGE_CONSTANTS.getMinimumPegoutTxValue()));

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestedValue));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, times(1)).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, never()).logReleaseBtcRequestRejected(any(), any(), any());
    }

    private void testPegoutMinimumWithFeeVerificationRejectedByLowAmount(
        Coin feePerKB,
        co.rsk.core.Coin pegoutRequestValue
    ) throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);
        when(feePerKbSupport.getFeePerKb()).thenReturn(feePerKB);

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            ACTIVATIONS_ALL,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, ACTIVATIONS_ALL)
        );
        Coin minValueAccordingToFee = feePerKbSupport.getFeePerKb().div(1000).times(pegoutSize);
        Coin minValueWithGapAboveFee = minValueAccordingToFee.add(minValueAccordingToFee.times(
            BRIDGE_CONSTANTS.getMinimumPegoutValuePercentageToReceiveAfterFee()).div(100));

        Coin valueToRelease = pegoutRequestValue.toBitcoin();
        assertTrue(valueToRelease.isGreaterThan(minValueWithGapAboveFee));

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        verify(repository, times(1)).transfer(BRIDGE_ADDRESS, senderAddress, pegoutRequestValue);
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, logInfo.size());

        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.LOW_AMOUNT
        );
    }

    private void testPegoutMinimumWithFeeVerificationRejectedByFeeAboveValue(
        Coin feePerKB,
        co.rsk.core.Coin pegoutRequestValue,
        ActivationConfig.ForBlock activations
    ) throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            activations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, activations);
        when(feePerKbSupport.getFeePerKb()).thenReturn(feePerKB);

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            activations,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, activations)
        );
        Coin minValueAccordingToFee = feePerKbSupport.getFeePerKb().div(1000).times(pegoutSize);
        Coin minValueWithGapAboveFee = minValueAccordingToFee.add(minValueAccordingToFee.times(
            BRIDGE_CONSTANTS.getMinimumPegoutValuePercentageToReceiveAfterFee()).div(100));

        Coin valueToRelease = pegoutRequestValue.toBitcoin();
        assertTrue(valueToRelease.isLessThan(minValueWithGapAboveFee));

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        Transaction rskTx = buildUpdateTx();
        rskTx.sign(SENDER.getPrivKeyBytes());

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        verify(repository, times(1)).transfer(
            BRIDGE_ADDRESS,
            senderAddress,
            pegoutRequestValue
        );
        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        assertEquals(1, logInfo.size());

        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.FEE_ABOVE_VALUE
        );
    }

    @Test
    @DisplayName("A rejected pegout due to low amount. Pre lovell, the value is rounded down to the nearest satoshi. Both in the emitted event and the value refunded.")
    void low_amount_release_request_rejected_before_lovell() throws IOException {
        ActivationConfig.ForBlock arrowheadActivations = ActivationConfigsForTest.arrowhead631().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            arrowheadActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, arrowheadActivations);

        Coin belowPegoutMinimumValue = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().minus(Coin.SATOSHI);
        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(belowPegoutMinimumValue);
        // Add some extra weis to the value, but less than 1 satoshi.
        // To ensure that the pegout value is rounded down to fit in satoshis.
        co.rsk.core.Coin oneSatoshiInWeis = co.rsk.core.Coin.fromBitcoin(Coin.SATOSHI);
        co.rsk.core.Coin oneWei = co.rsk.core.Coin.valueOf(Denomination.WEI.longValue());
        co.rsk.core.Coin extraWeis = oneSatoshiInWeis.subtract(oneWei);
        pegoutRequestValue = pegoutRequestValue.add(extraWeis);

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        // Pre lovell, the refund should be rounded down to the nearest satoshi.
        co.rsk.core.Coin expectedRefundValue = pegoutRequestValue.subtract(extraWeis);
        verify(repository, times(1)).transfer(
            BRIDGE_ADDRESS,
            senderAddress,
            expectedRefundValue
        );

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.LOW_AMOUNT
        );

        // Same case in the log, the value should be rounded down to the nearest satoshi.
        assertLogReleaseRequestRejectedBeforeLovell(logInfo, senderAddress, expectedRefundValue.toBitcoin(), RejectedPegoutReason.LOW_AMOUNT);
    }

    /**
     * RSKIP-545: the refund of a rejected peg-out to a delegated sender adds to its balance without
     * running the delegated code. The sender is delegated to a contract whose code adds 1 to storage
     * slot 0. A call to the sender runs that code once before the refund, so slot 0 must still be 1 after it.
     */
    @Test
    void low_amount_release_request_refund_to_delegated_sender_raises_balance_without_running_delegated_code() throws IOException {
        RskAddress senderAddress = new RskAddress(SENDER.getAddress());
        Rskip545TestSupport.delegateToSlot0Incrementer(repository, senderAddress);
        DelegatedEoaTestSupport.callFromNewSender(repository, senderAddress);
        assertEquals(DataWord.ONE, Rskip545TestSupport.storageSlot0(repository, senderAddress),
            "the call to the sender ran the delegated code once");

        Coin belowPegoutMinimumValue = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().minus(Coin.SATOSHI);
        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(belowPegoutMinimumValue);
        repository.addBalance(BRIDGE_ADDRESS, pegoutRequestValue);
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(senderAddress, pegoutRequestValue, RejectedPegoutReason.LOW_AMOUNT);
        assertEquals(pegoutRequestValue, repository.getBalance(senderAddress), "the refund raised the balance");
        assertArrayEquals(Rskip545TestSupport.INDICATOR_TO_SLOT_0_INCREMENTER, repository.getCode(senderAddress),
            "the sender is still delegated");
        assertEquals(DataWord.ONE, Rskip545TestSupport.storageSlot0(repository, senderAddress),
            "the refund did not run the delegated code");
    }

    @Test
    @DisplayName("A rejected pegout due to low amount. Post lovell, the pegout value is preserved in weis. Both in the emitted event and the value refunded.")
    void low_amount_release_request_rejected_after_lovell() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);

        Coin belowPegoutMinimumValue = BRIDGE_CONSTANTS.getMinimumPegoutTxValue().minus(Coin.SATOSHI);
        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(belowPegoutMinimumValue);

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        verify(repository, times(1)).transfer(
            BRIDGE_ADDRESS,
            senderAddress,
            pegoutRequestValue
        );

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.LOW_AMOUNT
        );

        assertLogReleaseRequestRejected(logInfo, senderAddress, pegoutRequestValue, RejectedPegoutReason.LOW_AMOUNT);
    }

    @Test
    @DisplayName("A pegout from a contract is rejected. Pre lovell, the pegout value is rounded down to the nearest satoshi. Both in the emitted event and the value refunded.")
    void contract_caller_release_request_rejected_before_lovell() throws IOException {
        ActivationConfig.ForBlock arrowheadActivations = ActivationConfigsForTest.arrowhead631().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            arrowheadActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, arrowheadActivations);

        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(BRIDGE_CONSTANTS.getMinimumPegoutTxValue());
        // Add some extra weis to the value, but less than 1 satoshi.
        // To ensure that the pegout value is rounded down to fit in satoshis.
        co.rsk.core.Coin oneSatoshiInWeis = co.rsk.core.Coin.fromBitcoin(Coin.SATOSHI);
        co.rsk.core.Coin oneWei = co.rsk.core.Coin.valueOf(Denomination.WEI.longValue());
        co.rsk.core.Coin extraWeis = oneSatoshiInWeis.subtract(oneWei);
        pegoutRequestValue = pegoutRequestValue.add(extraWeis);

        bridgeSupport.releaseBtc(buildReleaseRskTx_fromContract(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        // No refund is made to a contract
        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.CALLER_CONTRACT
        );

        // Pre lovell, the logged value should be rounded down to the nearest satoshi.
        co.rsk.core.Coin expectedLoggedValue = pegoutRequestValue.subtract(extraWeis);
        assertLogReleaseRequestRejectedBeforeLovell(logInfo, senderAddress, expectedLoggedValue.toBitcoin(), RejectedPegoutReason.CALLER_CONTRACT);
    }

    @Test
    @DisplayName("A pegout from a contract is rejected. Post lovell, the pegout value is preserved in weis. Both in the emitted event and the value refunded.")
    void contract_caller_release_request_rejected_after_lovell() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);

        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(BRIDGE_CONSTANTS.getMinimumPegoutTxValue());
        // Add some extra weis to the value, but less than 1 satoshi.
        // To ensure that the pegout value is rounded down to fit in satoshis.
        co.rsk.core.Coin oneSatoshiInWeis = co.rsk.core.Coin.fromBitcoin(Coin.SATOSHI);
        co.rsk.core.Coin oneWei = co.rsk.core.Coin.valueOf(Denomination.WEI.longValue());
        co.rsk.core.Coin extraWeis = oneSatoshiInWeis.subtract(oneWei);
        pegoutRequestValue = pegoutRequestValue.add(extraWeis);

        bridgeSupport.releaseBtc(buildReleaseRskTx_fromContract(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        // No refund is made to a contract
        verify(repository, never()).transfer(any(), any(), any());

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.CALLER_CONTRACT
        );

        assertLogReleaseRequestRejected(logInfo, senderAddress, pegoutRequestValue, RejectedPegoutReason.CALLER_CONTRACT);
    }

    @Test
    @DisplayName("A pegout rejected due to high fees. Pre lovell, the pegout value is rounded down to the nearest satoshi. Both in the emitted event and the value refunded.")
    void fee_above_value_release_request_rejected_before_lovell() throws IOException {
        ActivationConfig.ForBlock arrowheadActivations = ActivationConfigsForTest.arrowhead631().forBlock(0L);

        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            arrowheadActivations,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, arrowheadActivations);
        // Set a high fee per kb to ensure the resulting pegout is above the min pegout value
        when(feePerKbSupport.getFeePerKb()).thenReturn(Coin.COIN);

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            ACTIVATIONS_ALL,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, arrowheadActivations)
        );
        Coin minValueAccordingToFee = feePerKbSupport.getFeePerKb().div(1000).times(pegoutSize);
        Coin minValueWithGapAboveFee = minValueAccordingToFee.add(minValueAccordingToFee.times(
            BRIDGE_CONSTANTS.getMinimumPegoutValuePercentageToReceiveAfterFee()).div(100)
        );

        Coin pegoutRequestValueWithGapAboveFee = minValueWithGapAboveFee.minus(Coin.SATOSHI);
        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(pegoutRequestValueWithGapAboveFee);
        // Add some extra weis to the value, but less than 1 satoshi.
        // To ensure that the pegout value is rounded down to fit in satoshis.
        co.rsk.core.Coin oneSatoshiInWeis = co.rsk.core.Coin.fromBitcoin(Coin.SATOSHI);
        co.rsk.core.Coin oneWei = co.rsk.core.Coin.valueOf(Denomination.WEI.longValue());
        co.rsk.core.Coin extraWeis = oneSatoshiInWeis.subtract(oneWei);
        pegoutRequestValue = pegoutRequestValue.add(extraWeis);

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        // Pre lovell, the refund should be rounded down to the nearest satoshi.
        co.rsk.core.Coin expectedRefundValue = pegoutRequestValue.subtract(extraWeis);
        verify(repository, times(1)).transfer(
            BRIDGE_ADDRESS,
            senderAddress,
            expectedRefundValue
        );

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.FEE_ABOVE_VALUE
        );

        // Pre lovell, the logged value should be rounded down to the nearest satoshi.
        assertLogReleaseRequestRejectedBeforeLovell(logInfo, senderAddress, expectedRefundValue.toBitcoin(), RejectedPegoutReason.FEE_ABOVE_VALUE);
    }

    @Test
    @DisplayName("A pegout rejected due to high fees. Post lovell, the pegout value is preserved in weis. Both in the emitted event and the value refunded.")
    void fee_above_value_release_request_rejected_after_lovell() throws IOException {
        List<LogInfo> logInfo = new ArrayList<>();
        eventLogger = spy(new BridgeEventLoggerImpl(
            BRIDGE_CONSTANTS,
            ACTIVATIONS_ALL,
            logInfo
        ));
        bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);
        // Set a high fee per kb to ensure the resulting pegout is above the min pegout value
        when(feePerKbSupport.getFeePerKb()).thenReturn(Coin.COIN);

        int pegoutSize = BridgeUtils.getRegularPegoutTxSize(
            ACTIVATIONS_ALL,
            federationStorageProvider.getNewFederation(FEDERATION_CONSTANTS, ACTIVATIONS_ALL)
        );
        Coin minValueAccordingToFee = feePerKbSupport.getFeePerKb().div(1000).times(pegoutSize);
        Coin minValueWithGapAboveFee = minValueAccordingToFee.add(minValueAccordingToFee.times(
            BRIDGE_CONSTANTS.getMinimumPegoutValuePercentageToReceiveAfterFee()).div(100)
        );

        Coin pegoutRequestValueWithGapAboveFee = minValueWithGapAboveFee.minus(Coin.SATOSHI);
        co.rsk.core.Coin pegoutRequestValue = co.rsk.core.Coin.fromBitcoin(pegoutRequestValueWithGapAboveFee);
        // Add some extra weis to the value, but less than 1 satoshi.
        // To ensure that the pegout value is rounded down to fit in satoshis.
        co.rsk.core.Coin oneSatoshiInWeis = co.rsk.core.Coin.fromBitcoin(Coin.SATOSHI);
        co.rsk.core.Coin oneWei = co.rsk.core.Coin.valueOf(Denomination.WEI.longValue());
        co.rsk.core.Coin extraWeis = oneSatoshiInWeis.subtract(oneWei);
        pegoutRequestValue = pegoutRequestValue.add(extraWeis);

        bridgeSupport.releaseBtc(buildReleaseRskTx(pegoutRequestValue));

        RskAddress senderAddress = new RskAddress(SENDER.getAddress());

        verify(repository, times(1)).transfer(
            BRIDGE_ADDRESS,
            senderAddress,
            pegoutRequestValue
        );

        assertEquals(0, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());

        assertEquals(1, logInfo.size());
        verify(eventLogger, never()).logReleaseBtcRequestReceived(any(), any(), any());
        verify(eventLogger, times(1)).logReleaseBtcRequestRejected(
            senderAddress,
            pegoutRequestValue,
            RejectedPegoutReason.FEE_ABOVE_VALUE
        );

        assertLogReleaseRequestRejected(logInfo, senderAddress, pegoutRequestValue, RejectedPegoutReason.FEE_ABOVE_VALUE);
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    class ProcessPegoutsInBatch {
        // too many pegout requests can make the batched pegout exceed the max tx size.
        // if this happens, it is split in half.
        // pre-RSKIP378 the total pegout value is not recalculated after the split,
        // so both the RELEASE_REQUESTED event and the RBTC burn
        // use the value of ALL the original requests instead of only the batched ones.
        //
        // When the change will be dust (below 2700 sats), it is bumped up to reach a non-dust amount,
        // so the federation keeps that 2700-change extra and that difference is burnt.
        // The expected burnt amounts below are hardcoded to make tests deterministic, but derived as follows:
        //   burnt = valuePeggedOut - spentByFederation
        //     - valuePeggedOut    = full original total value (pre-RSKIP378) or actual batched value (post-RSKIP378)
        //     - spentByFederation = sumInputs - change. Since recipients pay the fee, this equals the
        //                           batched total when the change is NOT dust.
        //   Hence:
        //     - no split / no dust          -> burnt = 0
        //     - split, change NOT dust      -> burnt = full - batched = total un-batched value (pre); 0 (post)
        //     - split, change IS dust       -> add (2700 - real change) to the burn (pre and post)

        private final ActivationConfig.ForBlock VETIVER_ACTIVATIONS = ActivationConfigsForTest.vetiver900().forBlock(0L);

        private final Coin DUST_CHANGE = MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT.subtract(Coin.SATOSHI);
        private final Coin NON_DUST_CHANGE = MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT.add(Coin.SATOSHI);
        private final Coin DUST_BUMP = MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT.subtract(DUST_CHANGE);
        private final int PEGOUT_REQUESTS_BASE_COUNT = 2;
        private final int P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE_VETIVER = 2438;
        private final int P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE = 204;
        private final Coin PEGOUT_REQUEST_BASE_VALUE_VETIVER = Coin.COIN
            .multiply(P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE_VETIVER)
            .div(PEGOUT_REQUESTS_BASE_COUNT); // we will subtract dust/non-dust value from it
        private final Coin PEGOUT_REQUEST_BASE_VALUE = Coin.COIN
            .multiply(P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE)
            .div(PEGOUT_REQUESTS_BASE_COUNT); // we will subtract dust/non-dust value from it

        private List<LogInfo> logs;
        private Transaction rskTx;

        void setUp(ActivationConfig.ForBlock activations) {
            activeFederation = P2shP2wshErpFederationBuilder.builder().build();
            repository = RskTestUtils.createRepository();

            logs = new ArrayList<>();
            rskTx = buildUpdateTx();

            StorageAccessor bridgeStorageAccessor = new BridgeStorageAccessorImpl(repository);
            federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
            federationStorageProvider.setNewFederation(activeFederation);
            federationSupport = FederationSupportBuilder.builder()
                .withFederationConstants(FEDERATION_CONSTANTS)
                .withFederationStorageProvider(federationStorageProvider)
                .build();
            feePerKbSupport = mock(FeePerKbSupportImpl.class);
            when(feePerKbSupport.getFeePerKb()).thenReturn(Coin.valueOf(5_000L));

            eventLogger = new BridgeEventLoggerImpl(BRIDGE_CONSTANTS, activations, logs);
            bridgeStorageProvider = new BridgeStorageProvider(
                repository,
                NETWORK_PARAMETERS,
                activations
            );
            bridgeSupport = bridgeSupportBuilder
                .withBridgeConstants(BRIDGE_CONSTANTS)
                .withProvider(bridgeStorageProvider)
                .withRepository(repository)
                .withEventLogger(eventLogger)
                .withActivations(activations)
                .withSignatureCache(signatureCache)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(feePerKbSupport)
                .build();
        }

        private void setupRequestsPreRSKIP378(
            int pegoutRequests,
            Coin pegoutRequestValue
        ) throws IOException {
            ReleaseRequestQueue releaseRequestQueue = bridgeStorageProvider.getReleaseRequestQueue();
            addPegoutRequestsToQueue(
                releaseRequestQueue,
                pegoutRequests,
                pegoutRequestValue,
                NETWORK_PARAMETERS
            );

            List<UTXO> utxos = UTXOBuilder.builder()
                .withScriptPubKey(activeFederation.getP2SHScript())
                .withValue(Coin.COIN)
                .buildMany(P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE_VETIVER, i -> createHash(i + 1));
            federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, VETIVER_ACTIVATIONS).addAll(utxos);
        }

        private void setupRequests(
            int pegoutRequests,
            Coin pegoutRequestValue
        ) throws IOException {
            ReleaseRequestQueue releaseRequestQueue = bridgeStorageProvider.getReleaseRequestQueue();
            addPegoutRequestsToQueue(
                releaseRequestQueue,
                pegoutRequests,
                pegoutRequestValue,
                NETWORK_PARAMETERS
            );

            List<UTXO> utxos = UTXOBuilder.builder()
                .withScriptPubKey(activeFederation.getP2SHScript())
                .withValue(Coin.COIN)
                .buildMany(P2SH_P2WSH_ERP_UTXO_COUNT_OVER_MAX_TX_SIZE, i -> createHash(i + 1));
            federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL).addAll(utxos);
        }

        @Test
        void processPegoutsInBatch_noSplitting_preRSKIP378_withNonDustChange_shouldLogTotalPegoutRequestsValue_shouldNotBurn() throws IOException {
            // arrange
            setUp(VETIVER_ACTIVATIONS);
            int pegoutRequests = 1;
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE_VETIVER.subtract(NON_DUST_CHANGE);
            setupRequestsPreRSKIP378(pegoutRequests, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 0;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(pegoutRequests);
            assertReleaseRequested(totalRequestsValue, VETIVER_ACTIVATIONS);

            assertNoBurn();
        }

        @Test
        void processPegoutsInBatch_noSplitting_withNonDustChange_shouldLogTotalPegoutRequestsValue_shouldNotBurn() throws IOException {
            // arrange
            setUp(ACTIVATIONS_ALL);
            int pegoutRequests = 1;
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE.subtract(NON_DUST_CHANGE);
            setupRequests(pegoutRequests, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 0;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(pegoutRequests);
            assertReleaseRequested(totalRequestsValue, ACTIVATIONS_ALL);

            assertNoBurn();
        }

        @Test
        void processPegoutsInBatch_noSplitting_preRSKIP378_withDustChange_shouldLogTotalPegoutRequestsValue_shouldBurnDustBump() throws IOException {
            // arrange
            setUp(VETIVER_ACTIVATIONS);
            int pegoutRequests = 1;
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE_VETIVER.subtract(DUST_CHANGE);
            setupRequestsPreRSKIP378(pegoutRequests, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 0;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(pegoutRequests);
            assertReleaseRequested(totalRequestsValue, VETIVER_ACTIVATIONS);

            assertAmountBurnt(DUST_BUMP);
        }

        @Test
        void processPegoutsInBatch_noSplitting_withDustChange_shouldLogTotalPegoutRequestsValue_shouldBurnDustBump() throws IOException {
            // arrange
            setUp(ACTIVATIONS_ALL);
            int pegoutRequests = 1;
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE.subtract(DUST_CHANGE);
            setupRequests(pegoutRequests, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 0;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(pegoutRequests);
            assertReleaseRequested(totalRequestsValue, ACTIVATIONS_ALL);

            assertAmountBurnt(DUST_BUMP);
        }

        @Test
        void processPegoutsInBatch_preRSKIP378_whenSplittingTotalRequests_withNonDustChange_shouldLogOriginalTotalPegoutRequestsValue_shouldBurnRemainingValue() throws IOException {
            // arrange
            setUp(VETIVER_ACTIVATIONS);
            int pegoutRequests = 2;
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE_VETIVER.subtract(NON_DUST_CHANGE);
            setupRequestsPreRSKIP378(pegoutRequests, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 1;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(pegoutRequests);
            assertReleaseRequested(totalRequestsValue, VETIVER_ACTIVATIONS);

            // pre-RSKIP378 burns the total value of the un-batched requests
            Coin expectedBurntAmount = pegoutRequestValue.multiply(expectedRemainingRequests);
            assertAmountBurnt(expectedBurntAmount);
        }

        @Test
        void processPegoutsInBatch_preRSKIP378_whenSplittingTotalRequests_withDustChange_shouldLogOriginalTotalPegoutRequestsValue_shouldBurnRemainingValuePlusDustBump() throws IOException {
            // arrange
            setUp(VETIVER_ACTIVATIONS);
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE_VETIVER.subtract(DUST_CHANGE);
            setupRequestsPreRSKIP378(PEGOUT_REQUESTS_BASE_COUNT, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 1;
            assertRemainingRequests(expectedRemainingRequests);

            Coin totalRequestsValue = pegoutRequestValue.multiply(PEGOUT_REQUESTS_BASE_COUNT);
            assertReleaseRequested(totalRequestsValue, VETIVER_ACTIVATIONS);

            // pre-RSKIP378 burns the total value of the un-batched requests plus the dust bump the federation retained
            Coin expectedBurntAmount = pegoutRequestValue.multiply(expectedRemainingRequests).add(DUST_BUMP);
            assertAmountBurnt(expectedBurntAmount);
        }

        @Test
        void processPegoutsInBatch_whenSplittingTotalRequests_withNonDustChange_shouldLogSplitPegoutRequestsValue_shouldNotBurn() throws IOException {
            // arrange
            setUp(ACTIVATIONS_ALL);
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE.subtract(NON_DUST_CHANGE);
            setupRequests(PEGOUT_REQUESTS_BASE_COUNT, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 1;
            assertRemainingRequests(expectedRemainingRequests);

            int pegoutRequestsProcessed = PEGOUT_REQUESTS_BASE_COUNT - expectedRemainingRequests;
            Coin expectedValueBeingPeggedOut = pegoutRequestValue.multiply(pegoutRequestsProcessed);
            assertReleaseRequested(expectedValueBeingPeggedOut, ACTIVATIONS_ALL);

            assertNoBurn();
        }

        @Test
        void processPegoutsInBatch_whenSplittingTotalRequests_withDustChange_shouldLogSplitPegoutRequestsValue_shouldBurnDustBump() throws IOException {
            // arrange
            setUp(ACTIVATIONS_ALL);
            Coin pegoutRequestValue = PEGOUT_REQUEST_BASE_VALUE.subtract(DUST_CHANGE);
            setupRequests(PEGOUT_REQUESTS_BASE_COUNT, pegoutRequestValue);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 1;
            assertRemainingRequests(expectedRemainingRequests);

            int pegoutRequestsProcessed = PEGOUT_REQUESTS_BASE_COUNT - expectedRemainingRequests;
            Coin expectedValueBeingPeggedOut = pegoutRequestValue.multiply(pegoutRequestsProcessed);
            assertReleaseRequested(expectedValueBeingPeggedOut, ACTIVATIONS_ALL);

            assertAmountBurnt(DUST_BUMP);
        }

        @Test
        void processPegoutsInBatch_withoutChange_afterRSKIP643_shouldSettleReleaseWithoutStoringFederationsPendingBtcUTXOs() throws IOException {
            // arrange
            setUp(ACTIVATIONS_ALL);
            // recipients pay the fees, so requesting the whole federation balance leaves no change output
            Coin federationBalance = Coin.COIN;
            int pegoutRequests = 1;
            ReleaseRequestQueue releaseRequestQueue = bridgeStorageProvider.getReleaseRequestQueue();
            addPegoutRequestsToQueue(
                releaseRequestQueue,
                pegoutRequests,
                federationBalance,
                NETWORK_PARAMETERS
            );
            UTXO federationUtxo = UTXOBuilder.builder()
                .withScriptPubKey(activeFederation.getP2SHScript())
                .withValue(federationBalance)
                .build();
            federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL).add(federationUtxo);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            int expectedRemainingRequests = 0;
            assertRemainingRequests(expectedRemainingRequests);
            assertReleaseRequested(federationBalance, ACTIVATIONS_ALL);

            BtcTransaction releaseTransaction = getReleaseFromPegoutsWFC(bridgeStorageProvider);
            // only the output to the pegout receiver, no change output to the federation
            assertEquals(pegoutRequests, releaseTransaction.getOutputs().size());

            assertPegoutTxSigHashWasNotSaved(bridgeStorageProvider, releaseTransaction);
            assertFederationsPendingBtcUTXOsWereNotSaved(federationSupport, releaseTransaction);
        }

        private void assertRemainingRequests(int expectedRemainingRequests) throws IOException {
            ReleaseRequestQueue releaseRequestQueue = bridgeStorageProvider.getReleaseRequestQueue();
            int remainingRequests = releaseRequestQueue.getEntries().size();
            assertEquals(expectedRemainingRequests, remainingRequests);
        }

        private void assertReleaseRequested(Coin expectedValue, ActivationConfig.ForBlock activations) throws IOException {
            PegoutsWaitingForConfirmations pegoutsWaitingForConfirmations = bridgeStorageProvider.getPegoutsWaitingForConfirmations();
            Collection<PegoutsWaitingForConfirmations.Entry> pegoutsWFCEntries = pegoutsWaitingForConfirmations.getEntries(activations);
            assertEquals(1, pegoutsWFCEntries.size());

            BtcTransaction batchPegoutTransaction = pegoutsWFCEntries.iterator().next().getBtcTransaction();
            assertLogReleaseRequested(
                logs,
                rskTx.getHash(),
                batchPegoutTransaction.getHash(),
                expectedValue
            );
        }

        private void assertNoBurn() {
            Coin expectedBurntAmount = Coin.valueOf(0L);
            assertAmountBurnt(expectedBurntAmount);
        }

        private void assertAmountBurnt(Coin expectedBurntAmount) {
            assertEquals(co.rsk.core.Coin.fromBitcoin(expectedBurntAmount), repository.getBalance(BridgeSupport.BURN_ADDRESS));
        }
    }

    /**********************************
     *  -------     UTILS     ------- *
     *********************************/

    private static void assertLogReleaseRequestReceivedLegacy(
        List<LogInfo> logs,
        RskAddress sender,
        Address btcDestinationAddress,
        Coin amountInSatoshis
    ) {
        // Before fingerroot, the btc destination address is logged as its hash160
        CallTransaction.Function event = BridgeEvents.RELEASE_REQUEST_RECEIVED_LEGACY.getEvent();
        List<DataWord> expectedTopics = getEncodedTopics(event, sender.toHexString());
        byte[] expectedData = getEncodedData(event, btcDestinationAddress.getHash160(), amountInSatoshis.getValue());

        assertFirstLog(logs, expectedTopics, expectedData);
    }

    private static void assertLogReleaseRequestReceivedBeforeLovell(
        List<LogInfo> logs,
        RskAddress sender,
        Address btcDestinationAddress,
        Coin amountInSatoshis
    ) {
        // Before lovell, the amount is logged in satoshis
        CallTransaction.Function event = BridgeEvents.RELEASE_REQUEST_RECEIVED.getEvent();
        List<DataWord> expectedTopics = getEncodedTopics(event, sender.toHexString());
        byte[] expectedData = getEncodedData(event, btcDestinationAddress.toString(), amountInSatoshis.getValue());

        assertFirstLog(logs, expectedTopics, expectedData);
    }

    private static void assertLogReleaseRequestRejectedBeforeLovell(
        List<LogInfo> logs,
        RskAddress sender,
        Coin amountInSatoshis,
        RejectedPegoutReason reason
    ) {
        // Before lovell, the amount is logged in satoshis
        CallTransaction.Function event = BridgeEvents.RELEASE_REQUEST_REJECTED.getEvent();
        List<DataWord> expectedTopics = getEncodedTopics(event, sender.toHexString());
        byte[] expectedData = getEncodedData(event, amountInSatoshis.getValue(), reason.getValue());

        assertFirstLog(logs, expectedTopics, expectedData);
    }

    private static void assertFirstLog(List<LogInfo> logs, List<DataWord> expectedTopics, byte[] expectedData) {
        LogInfo firstLog = logs.get(0);
        assertEquals(expectedTopics, firstLog.getTopics());
        assertArrayEquals(expectedData, firstLog.getData());
    }

    @Nested
    class PegoutWithCoinbaseUtxo {
        private static final int COINBASE_MATURITY_IN_BTC_BLOCKS = 100;
        private static final BridgeConstants TESTNET_BRIDGE_CONSTANTS = BridgeTestNetConstants.getInstance();
        private static final ActivationConfig.ForBlock VETIVER_ACTIVATIONS = ActivationConfigsForTest.vetiver900().forBlock(0L);

        private final List<BtcECKey> activeFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "active");
        private final BtcECKey senderKey = BitcoinTestUtils.getBtcEcKeyFromSeed("coinbaseSender");
        private final Coin valueToFed = Coin.COIN.multiply(2);

        private BridgeConstants bridgeConstants;
        private int btcTxHeight;
        private BtcBlockStoreWithCache btcBlockStore;
        private BtcTransaction coinbaseTx;

        private void setUpBridgeSupport(BridgeConstants bridgeConstantsForNetwork, ActivationConfig.ForBlock activations) {
            bridgeConstants = bridgeConstantsForNetwork;
            NetworkParameters networkParameters = bridgeConstants.getBtcParams();
            FederationConstants federationConstants = bridgeConstants.getFederationConstants();
            btcTxHeight = bridgeConstants.getBtcHeightWhenPegoutTxIndexActivates() + bridgeConstants.getPegoutTxIndexGracePeriodInBtcBlocks();

            activeFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(networkParameters)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .build();
            StorageAccessor bridgeStorageAccessor = new BridgeStorageAccessorImpl(repository);
            federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
            federationStorageProvider.setNewFederation(activeFederation);
            bridgeStorageProvider = new BridgeStorageProvider(repository, networkParameters, activations);

            Block executionBlock = RskTestUtils.createRskBlock(
                activeFederation.getCreationBlockNumber() + federationConstants.getFederationActivationAge(activations)
            );
            federationSupport = FederationSupportBuilder.builder()
                .withFederationConstants(federationConstants)
                .withFederationStorageProvider(federationStorageProvider)
                .withRskExecutionBlock(executionBlock)
                .withActivations(activations)
                .build();

            BtcBlockStoreWithCache.Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(networkParameters, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, bridgeConstants, bridgeStorageProvider, activations);

            bridgeSupport = BridgeSupportBuilder.builder()
                .withBridgeConstants(bridgeConstants)
                .withProvider(bridgeStorageProvider)
                .withRepository(repository)
                .withEventLogger(new BridgeEventLoggerImpl(bridgeConstants, activations, new ArrayList<>()))
                .withActivations(activations)
                .withExecutionBlock(executionBlock)
                .withSignatureCache(signatureCache)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(new FeePerKbSupportImpl(
                    bridgeConstants.getFeePerKbConstants(),
                    new FeePerKbStorageProviderImpl(bridgeStorageAccessor)
                ))
                .withBtcBlockStoreFactory(btcBlockStoreFactory)
                .withBtcLockSenderProvider(new BtcLockSenderProvider())
                .withPeginInstructionsProvider(new PeginInstructionsProvider())
                .build();
        }

        @Test
        void updateCollections_onTestnet_withImmatureCoinbaseUtxo_shouldNotCreatePegout() throws Exception {
            // arrange
            // on testnet a coinbase is registered with fewer confirmations than it needs to mature
            setUpBridgeSupport(TESTNET_BRIDGE_CONSTANTS, ACTIVATIONS_ALL);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(coinbaseTx);

            // act
            requestPegoutAndUpdateCollections();

            // assert
            assertPegoutWasNotCreated();
        }

        @Test
        void updateCollections_onTestnet_withImmatureCoinbaseUtxoAndAnotherUtxo_shouldCreatePegoutSpendingTheOtherUtxo() throws Exception {
            // arrange
            setUpBridgeSupport(TESTNET_BRIDGE_CONSTANTS, ACTIVATIONS_ALL);
            BtcTransaction pegin = new BtcTransaction(bridgeConstants.getBtcParams());
            TransactionSignature senderSignature = new TransactionSignature(senderKey.sign(createHash(2)), BtcTransaction.SigHash.ALL, false);
            pegin.addInput(createHash(1), 0, ScriptBuilder.createInputScript(senderSignature, senderKey));
            pegin.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(pegin);

            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(coinbaseTx);

            // act
            requestPegoutAndUpdateCollections();

            // assert
            BtcTransaction pegout = getSinglePegoutWaitingForConfirmations();
            assertEquals(1, pegout.getInputs().size());
            assertEquals(pegin.getHash(), pegout.getInput(0).getOutpoint().getHash());
        }

        @Test
        void updateCollections_onTestnet_withCoinbaseUtxoThatMatured_shouldCreatePegoutSpendingIt() throws Exception {
            // arrange
            setUpBridgeSupport(TESTNET_BRIDGE_CONSTANTS, ACTIVATIONS_ALL);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(coinbaseTx);
            setBtcChainHead(btcBlockStore, btcTxHeight + COINBASE_MATURITY_IN_BTC_BLOCKS - 1, bridgeConstants.getBtcParams());

            // act
            requestPegoutAndUpdateCollections();

            // assert
            assertPegoutSpendsOnlyCoinbaseUtxo();
        }

        @Test
        void updateCollections_preRSKIP643_withCoinbaseUtxo_shouldNotCreatePegout() throws Exception {
            // arrange
            setUpBridgeSupport(BRIDGE_CONSTANTS, VETIVER_ACTIVATIONS);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(coinbaseTx);

            // act
            requestPegoutAndUpdateCollections();

            // assert
            assertPegoutWasNotCreated();
        }

        @Test
        void updateCollections_postRSKIP643_withCoinbaseUtxoRegisteredBeforeActivation_shouldCreatePegoutSpendingIt() throws Exception {
            // arrange
            setUpBridgeSupport(BRIDGE_CONSTANTS, VETIVER_ACTIVATIONS);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerPegin(coinbaseTx);

            setUpBridgeSupport(BRIDGE_CONSTANTS, ACTIVATIONS_ALL);

            // act
            requestPegoutAndUpdateCollections();

            // assert
            assertPegoutSpendsOnlyCoinbaseUtxo();
        }

        @Test
        void updateCollections_whenBtcChainHeadCannotBeRead_shouldThrowIllegalStateException() throws Exception {
            // arrange
            activeFederation = P2shP2wshErpFederationBuilder.builder().build();
            federationStorageProvider.setNewFederation(activeFederation);
            BlockStoreException blockStoreException = new BlockStoreException("block store error");
            BtcBlockStoreWithCache failingBtcBlockStore = mock(BtcBlockStoreWithCache.class);
            when(failingBtcBlockStore.getChainHead()).thenThrow(blockStoreException);
            useBtcBlockStore(failingBtcBlockStore);
            bridgeSupport = initBridgeSupport(eventLogger, ACTIVATIONS_ALL);
            bridgeSupport.releaseBtc(releaseTx);
            Transaction updateCollectionsTx = buildUpdateTx();

            // act
            IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> bridgeSupport.updateCollections(updateCollectionsTx)
            );

            // assert
            assertSame(blockStoreException, exception.getCause());
        }

        @Test
        void updateCollections_preRSKIP643_shouldNotReadBtcChainHead() throws Exception {
            // arrange
            activeFederation = P2shP2wshErpFederationBuilder.builder().build();
            federationStorageProvider.setNewFederation(activeFederation);
            UTXO activeFederationUtxo = UTXOBuilder.builder()
                .withValue(valueToFed)
                .withScriptPubKey(activeFederation.getP2SHScript())
                .build();
            List<UTXO> activeFederationUtxos = federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, VETIVER_ACTIVATIONS);
            activeFederationUtxos.clear();
            activeFederationUtxos.add(activeFederationUtxo);
            BtcBlockStoreWithCache unreadBtcBlockStore = mock(BtcBlockStoreWithCache.class);
            useBtcBlockStore(unreadBtcBlockStore);
            bridgeSupport = initBridgeSupport(eventLogger, VETIVER_ACTIVATIONS);

            // act
            requestPegoutAndUpdateCollections();

            // assert
            verify(unreadBtcBlockStore, never()).getChainHead();
            assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(VETIVER_ACTIVATIONS).size());
        }

        private void registerPegin(BtcTransaction pegin) throws Exception {
            PartialMerkleTree pmtWithTransactions = buildPMTAndRecreateChainForTransactionRegistration(
                bridgeStorageProvider,
                bridgeConstants,
                btcTxHeight,
                pegin,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                buildUpdateTx(),
                pegin.bitcoinSerialize(),
                btcTxHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeSupport.save();
        }

        private void useBtcBlockStore(BtcBlockStoreWithCache btcBlockStoreToUse) {
            BtcBlockStoreWithCache.Factory btcBlockStoreFactory = mock(BtcBlockStoreWithCache.Factory.class);
            when(btcBlockStoreFactory.newInstance(any(), any(), any(), any())).thenReturn(btcBlockStoreToUse);
            bridgeSupportBuilder.withBtcBlockStoreFactory(btcBlockStoreFactory);
        }

        private void requestPegoutAndUpdateCollections() throws IOException {
            bridgeSupport.releaseBtc(releaseTx);
            bridgeSupport.updateCollections(buildUpdateTx());
        }

        private void assertPegoutWasNotCreated() throws IOException {
            assertTrue(bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL).isEmpty());
            assertEquals(1, bridgeStorageProvider.getReleaseRequestQueue().getEntries().size());
        }

        private void assertPegoutSpendsOnlyCoinbaseUtxo() throws IOException {
            BtcTransaction pegout = getSinglePegoutWaitingForConfirmations();
            assertEquals(1, pegout.getInputs().size());
            assertEquals(coinbaseTx.getHash(), pegout.getInput(0).getOutpoint().getHash());
            assertTrue(bridgeStorageProvider.getReleaseRequestQueue().getEntries().isEmpty());
        }

        private BtcTransaction getSinglePegoutWaitingForConfirmations() throws IOException {
            Collection<PegoutsWaitingForConfirmations.Entry> entries =
                bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(ACTIVATIONS_ALL);
            assertEquals(1, entries.size());
            return entries.iterator().next().getBtcTransaction();
        }
    }

    private Transaction buildReleaseRskTx(co.rsk.core.Coin coin) {
        return buildPegoutRequestTransaction(coin, NONCE.longValue(), SENDER);
    }

    private Transaction buildReleaseRskTx_fromContract(co.rsk.core.Coin pegoutRequestValue) {
        Keccak256 parentHash = RskTestUtils.createHash(4);

        return new InternalTransaction(
            parentHash.getBytes(),
            400,
            0,
            NONCE.toByteArray(),
            DataWord.valueOf(GAS_PRICE.longValue()),
            DataWord.valueOf(GAS_LIMIT.longValue()),
            SENDER.getAddress(),
            BRIDGE_ADDRESS.getBytes(),
            pegoutRequestValue.getBytes(),
            Hex.decode(DATA),
            "",
            new BlockTxSignatureCache(new ReceivedTxSignatureCache())
        );
    }

    private Transaction buildUpdateTx() {
        final BigInteger value = new BigInteger("1");

        Transaction updateCollectionsTx = Transaction.builder()
            .nonce(NONCE)
            .gasPrice(GAS_PRICE)
            .gasLimit(GAS_LIMIT)
            .receiveAddress(BRIDGE_ADDRESS)
            .data(Hex.decode(DATA))
            .chainId(Constants.MAINNET_CHAIN_ID)
            .value(value)
            .build();
        updateCollectionsTx.sign(SENDER.getPrivKeyBytes());

        return updateCollectionsTx;
    }

    private BridgeSupport initBridgeSupport(BridgeEventLogger eventLogger, ActivationConfig.ForBlock activations) {
        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(FEDERATION_CONSTANTS)
            .withFederationStorageProvider(federationStorageProvider)
            .build();

        return bridgeSupportBuilder
            .withBridgeConstants(BRIDGE_CONSTANTS)
            .withProvider(bridgeStorageProvider)
            .withRepository(repository)
            .withEventLogger(eventLogger)
            .withActivations(activations)
            .withSignatureCache(signatureCache)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .build();
    }

    private void setUpUTXOs() {
        UTXO utxo = UTXOBuilder.builder()
            .withValue(Coin.COIN.multiply(2))
            .withBlockHeight(1)
            .withScriptPubKey(activeFederation.getP2SHScript())
            .build();
        federationStorageProvider.getNewFederationBtcUTXOs(NETWORK_PARAMETERS, ACTIVATIONS_ALL).add(utxo);
    }
}
