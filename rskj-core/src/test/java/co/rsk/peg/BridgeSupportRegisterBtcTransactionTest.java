package co.rsk.peg;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.RskTestUtils.createRskBlock;
import static co.rsk.peg.BridgeEventsTestUtils.*;
import static co.rsk.peg.BridgeSupportTestUtil.*;
import static co.rsk.peg.PegTestUtils.*;
import static co.rsk.peg.bitcoin.BitcoinTestAssertions.assertUtxosAreEqual;
import static co.rsk.peg.bitcoin.BitcoinUtils.addSpendingFederationBaseScript;
import static co.rsk.peg.bitcoin.BitcoinUtils.createBaseInputScriptThatSpendsFromRedeemScript;
import static co.rsk.peg.bitcoin.BitcoinUtils.getSigHashForPegoutIndex;
import static co.rsk.peg.bitcoin.UtxoUtils.extractOutpointValues;
import static co.rsk.peg.federation.FederationTestUtils.spendFromFed;
import static co.rsk.peg.federation.FederationTestUtils.signInputs;
import static co.rsk.peg.pegin.RejectedPeginReason.*;
import static co.rsk.peg.utils.NonRefundablePeginReason.OUTPUTS_SENT_TO_DIFFERENT_TYPES_OF_FEDS;
import static co.rsk.peg.utils.NonRefundablePeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.script.Script;
import co.rsk.bitcoinj.script.ScriptBuilder;
import co.rsk.bitcoinj.store.BlockStoreException;
import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.PegoutsWaitingForConfirmations.Entry;
import co.rsk.peg.bitcoin.BitcoinTestUtils;
import co.rsk.peg.bitcoin.CoinbaseInformation;
import co.rsk.peg.btcLockSender.BtcLockSenderProvider;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.constants.BridgeTestNetConstants;
import co.rsk.peg.federation.*;
import co.rsk.peg.federation.constants.FederationConstants;
import co.rsk.peg.feeperkb.*;
import co.rsk.peg.lockingcap.LockingCapSupport;
import co.rsk.peg.pegin.RejectedPeginReason;
import co.rsk.peg.pegininstructions.PeginInstructionsProvider;
import co.rsk.peg.storage.BridgeStorageAccessorImpl;
import co.rsk.peg.storage.InMemoryStorage;
import co.rsk.peg.storage.StorageAccessor;
import co.rsk.peg.utils.BridgeEventLogger;
import co.rsk.peg.utils.BridgeEventLoggerImpl;
import co.rsk.peg.utils.NonRefundablePeginReason;
import co.rsk.peg.whitelist.LockWhitelist;
import co.rsk.peg.whitelist.WhitelistStorageProvider;
import co.rsk.peg.whitelist.WhitelistSupportImpl;
import co.rsk.test.builders.BridgeSupportBuilder;
import co.rsk.test.builders.FederationSupportBuilder;
import co.rsk.test.builders.MigrationTransactionBuilder;
import co.rsk.test.builders.PegoutTransactionBuilder;
import co.rsk.test.builders.UTXOBuilder;
import java.io.IOException;
import java.math.BigInteger;
import java.time.Instant;
import java.util.*;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.blockchain.upgrades.*;
import org.ethereum.config.blockchain.upgrades.ActivationConfig.ForBlock;
import org.ethereum.core.*;
import org.ethereum.crypto.ECKey;
import org.ethereum.vm.LogInfo;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class BridgeSupportRegisterBtcTransactionTest {
    private static final ActivationConfig.ForBlock papyrus200Activations = ActivationConfigsForTest.papyrus200().forBlock(0);
    private static final ActivationConfig.ForBlock iris300Activations = ActivationConfigsForTest.iris300().forBlock(0);
    private static final ActivationConfig.ForBlock fingerrootActivations = ActivationConfigsForTest.fingerroot500().forBlock(0);
    private static final ActivationConfig.ForBlock arrowhead600Activations = ActivationConfigsForTest.arrowhead600().forBlock(0);
    private static final ActivationConfig.ForBlock lovell700Activations = ActivationConfigsForTest.lovell700().forBlock(0);
    private static final ActivationConfig.ForBlock reed800Activations = ActivationConfigsForTest.reed800().forBlock(0);
    private static final ActivationConfig.ForBlock vetiver900Activations = ActivationConfigsForTest.vetiver900().forBlock(0);
    private static final ActivationConfig.ForBlock allActivations = ActivationConfigsForTest.all().forBlock(0);

    private static final RskAddress bridgeContractAddress = PrecompiledContracts.BRIDGE_ADDR;
    private static final BridgeConstants bridgeMainnetConstants = BridgeMainNetConstants.getInstance();
    private static final FederationConstants federationMainnetConstants = bridgeMainnetConstants.getFederationConstants();
    private static final NetworkParameters btcMainnetParams = bridgeMainnetConstants.getBtcParams();
    private static final Coin minimumPeginTxValue = bridgeMainnetConstants.getMinimumPeginTxValue(ActivationConfigsForTest.all().forBlock(0));
    private static final Coin belowMinimumPeginTxValue = minimumPeginTxValue.minus(Coin.SATOSHI);
    private static final int BTC_HEIGHT_WHEN_PEGOUT_TX_INDEX_ACTIVATES = bridgeMainnetConstants.getBtcHeightWhenPegoutTxIndexActivates();
    private static final int PEGOUT_TX_INDEX_GRACE_PERIOD_IN_BTC_BLOCKS = bridgeMainnetConstants.getPegoutTxIndexGracePeriodInBtcBlocks();
    private static final int HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX = BTC_HEIGHT_WHEN_PEGOUT_TX_INDEX_ACTIVATES + PEGOUT_TX_INDEX_GRACE_PERIOD_IN_BTC_BLOCKS;
    private static final int BTC_BLOCKS_BETWEEN_PEGOUT_INDEX_AND_FEDERATIONS_PENDING_BTC_UTXOS = 100;
    private static final int HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS = HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX + BTC_BLOCKS_BETWEEN_PEGOUT_INDEX_AND_FEDERATIONS_PENDING_BTC_UTXOS;
    private static final int HEIGHT_BEFORE_USING_PEGOUT_INDEX = 1;
    private static final int UTXO_HEIGHT_BEFORE_CARDAMOM = 0;
    private static final Address userAddress = BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "userAddress");
    private static final Instant federationCreationTime = Instant.ofEpochMilli(1000L);

    private static final int FIRST_OUTPUT_INDEX = 0;
    private static final int FIRST_INPUT_INDEX = 0;
    private static final Sha256Hash BTC_TX_HASH = BitcoinTestUtils.createHash(1);
    private static final Sha256Hash BTC_BLOCK_HASH = BitcoinTestUtils.createHash(999);

    private final RskAddress destinationRskAddress = RskTestUtils.generateAddress("rskAddress");
    private final Script opReturnScript = PegTestUtils.createOpReturnScriptForRsk(
        1,
        destinationRskAddress,
        Optional.empty()
    );

    private final Address userRefundBtcAddress = BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "userRefundBtcAddress");
    private final Address lpBtcAddress = BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "lpBtcAddress");
    private final Keccak256 derivationArgumentsHash = RskTestUtils.createHash(0);
    private final RskAddress lbcAddress = RskTestUtils.generateAddress("seed");

    private BridgeConstants bridgeConstants;
    private NetworkParameters networkParameters;

    private BridgeStorageProvider bridgeStorageProvider;
    private FederationStorageProvider federationStorageProvider;
    private FederationSupport federationSupport;

    private List<BtcECKey> retiredFedSigners;
    private Federation retiredFed;

    private Federation retiringFederation;

    private Federation activeFederation;

    private BtcBlockStoreWithCache.Factory mockFactory;
    private SignatureCache signatureCache;
    private BridgeEventLogger bridgeEventLogger;
    private BtcLockSenderProvider btcLockSenderProvider;
    private PeginInstructionsProvider peginInstructionsProvider;

    private final List<UTXO> retiringFederationUtxos = new ArrayList<>();
    private final List<UTXO> activeFederationUtxos = new ArrayList<>();
    private PegoutsWaitingForConfirmations pegoutsWaitingForConfirmations;

    private long rskExecutionBlockNumber;
    private Block rskExecutionBlock;
    private Transaction rskTx;

    private BtcBlockStoreWithCache btcBlockStore;
    private BridgeSupport bridgeSupport;
    private FeePerKbSupport feePerKbSupport;
    private Repository repository;
    private Block currentBlock;

    private List<LogInfo> logs;

    private void setUpBridgeSupport(ForBlock activations, BridgeConstants bridgeConstants, long federationCreationBlockNumber) {
        repository = createRepository();
        logs = new ArrayList<>();

        StorageAccessor bridgeStorageAccessor = new InMemoryStorage();
        federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);

        bridgeStorageProvider = new BridgeStorageProvider(repository, bridgeConstants.getBtcParams(), activations);
        bridgeEventLogger = new BridgeEventLoggerImpl(
            bridgeConstants,
            activations,
            logs
        );

        // Move the required blocks ahead for the new powpeg to become active
        rskExecutionBlockNumber = federationCreationBlockNumber
            + bridgeConstants.getFederationConstants().getFederationActivationAge(activations);
        currentBlock = createRskBlock(rskExecutionBlockNumber);

        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(bridgeConstants.getFederationConstants())
            .withFederationStorageProvider(federationStorageProvider)
            .withRskExecutionBlock(currentBlock)
            .withActivations(activations)
            .build();

        BtcBlockStoreWithCache.Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(bridgeConstants.getBtcParams(), 100, 100);
        btcBlockStore = btcBlockStoreFactory.newInstance(repository, bridgeConstants, bridgeStorageProvider, activations);
        btcLockSenderProvider = new BtcLockSenderProvider();
        peginInstructionsProvider = new PeginInstructionsProvider();

        bridgeSupport = BridgeSupportBuilder.builder()
            .withActivations(activations)
            .withExecutionBlock(currentBlock)
            .withBridgeConstants(bridgeConstants)
            .withProvider(bridgeStorageProvider)
            .withRepository(repository)
            .withEventLogger(bridgeEventLogger)
            .withBtcBlockStoreFactory(btcBlockStoreFactory)
            .withBtcLockSenderProvider(btcLockSenderProvider)
            .withPeginInstructionsProvider(peginInstructionsProvider)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .build();
    }

    @BeforeEach
    void init() throws IOException {
        bridgeConstants = BridgeMainNetConstants.getInstance();
        retiredFedSigners = BitcoinTestUtils.getBtcEcKeysFromSeeds(
            new String[]{"fa01", "fa02", "fa03"}, true
        );
        retiredFed = createFederation(bridgeMainnetConstants, retiredFedSigners);

        List<BtcECKey> retiringFedSigners = BitcoinTestUtils.getBtcEcKeysFromSeeds(
            new String[]{"fa04", "fa05", "fa06"}, true
        );

        List<FederationMember> retiringFedMembers = FederationTestUtils.getFederationMembersWithBtcKeys(retiringFedSigners);
        long retiringFedCreationBlockNumber = 1;
        List<BtcECKey> erpPubKeys = federationMainnetConstants.getErpFedPubKeysList();
        long activationDelay = federationMainnetConstants.getErpFedActivationDelay();

        FederationArgs retiringFedArgs =
            new FederationArgs(retiringFedMembers, federationCreationTime, retiringFedCreationBlockNumber, btcMainnetParams);
        retiringFederation = FederationFactory.buildP2shErpFederation(retiringFedArgs, erpPubKeys, activationDelay);

        List<BtcECKey> activeFedSigners = BitcoinTestUtils.getBtcEcKeysFromSeeds(
            new String[]{"fa07", "fa08", "fa09", "fa10", "fa11"}, true
        );
        activeFedSigners.sort(BtcECKey.PUBKEY_COMPARATOR);
        List<FederationMember> activeFedMembers = FederationTestUtils.getFederationMembersWithBtcKeys(activeFedSigners);
        long activeFedCreationBlockNumber = 2L;
        FederationArgs activeFedArgs =
            new FederationArgs(activeFedMembers, federationCreationTime, activeFedCreationBlockNumber, btcMainnetParams);
        activeFederation = FederationFactory.buildP2shErpFederation(activeFedArgs, erpPubKeys, activationDelay);

        mockFactory = mock(BtcBlockStoreWithCache.Factory.class);

        signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        bridgeEventLogger = mock(BridgeEventLogger.class);
        btcLockSenderProvider = new BtcLockSenderProvider();

        peginInstructionsProvider = new PeginInstructionsProvider();

        bridgeStorageProvider = mock(BridgeStorageProvider.class);
        when(bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(any(Sha256Hash.class))).thenReturn(Optional.empty());

        feePerKbSupport = mock(FeePerKbSupport.class);
        when(feePerKbSupport.getFeePerKb()).thenReturn(Coin.MILLICOIN);

        federationStorageProvider = mock(FederationStorageProvider.class);
        when(federationStorageProvider.getOldFederationBtcUTXOs())
            .thenReturn(retiringFederationUtxos);
        when(federationStorageProvider.getNewFederationBtcUTXOs(any(NetworkParameters.class), any(ActivationConfig.ForBlock.class)))
            .thenReturn(activeFederationUtxos);

        pegoutsWaitingForConfirmations = new PegoutsWaitingForConfirmations(new HashSet<>());
        when(bridgeStorageProvider.getPegoutsWaitingForConfirmations()).thenReturn(pegoutsWaitingForConfirmations);

        when(federationStorageProvider.getNewFederation(any(FederationConstants.class), any(ActivationConfig.ForBlock.class)))
            .thenReturn(activeFederation);

        // Set executionBlock right after the migration should start
        long blockNumber = activeFederation.getCreationBlockNumber() +
            federationMainnetConstants.getFederationActivationAge(arrowhead600Activations) +
            federationMainnetConstants.getFundsMigrationAgeSinceActivationBegin() +
            1;
        rskExecutionBlock = mock(Block.class);
        when(rskExecutionBlock.getNumber()).thenReturn(blockNumber);

        rskTx = mock(Transaction.class);
        when(rskTx.getHash()).thenReturn(RskTestUtils.createHash(1));
    }

    private BridgeSupport buildBridgeSupport(ActivationConfig.ForBlock activations) {
        repository = mock(Repository.class);
        when(repository.getBalance(bridgeContractAddress)).thenReturn(co.rsk.core.Coin.fromBitcoin(bridgeMainnetConstants.getMaxRbtc()));
        LockingCapSupport lockingCapSupport =  mock(LockingCapSupport.class);
        when(lockingCapSupport.getLockingCap()).thenReturn(Optional.of(bridgeMainnetConstants.getMaxRbtc()));

        StorageAccessor bridgeStorageAccessor = new BridgeStorageAccessorImpl(repository);
        FeePerKbStorageProvider feePerKbStorageProvider = new FeePerKbStorageProviderImpl(bridgeStorageAccessor);
        feePerKbSupport =  new FeePerKbSupportImpl(
            bridgeMainnetConstants.getFeePerKbConstants(),
            feePerKbStorageProvider
        );

        LockWhitelist lockWhitelist = mock(LockWhitelist.class);
        WhitelistStorageProvider whitelistStorageProvider = mock(WhitelistStorageProvider.class);
        when(lockWhitelist.isWhitelistedFor(any(Address.class), any(Coin.class), any(int.class))).thenReturn(true);
        when(whitelistStorageProvider.getLockWhitelist(activations, btcMainnetParams)).thenReturn(lockWhitelist);

        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(federationMainnetConstants)
            .withFederationStorageProvider(federationStorageProvider)
            .withActivations(activations)
            .withRskExecutionBlock(rskExecutionBlock)
            .build();

        return BridgeSupportBuilder.builder()
            .withBtcBlockStoreFactory(mockFactory)
            .withBridgeConstants(bridgeMainnetConstants)
            .withRepository(repository)
            .withProvider(bridgeStorageProvider)
            .withActivations(activations)
            .withSignatureCache(signatureCache)
            .withEventLogger(bridgeEventLogger)
            .withBtcLockSenderProvider(btcLockSenderProvider)
            .withPeginInstructionsProvider(peginInstructionsProvider)
            .withExecutionBlock(rskExecutionBlock)
            .withFeePerKbSupport(feePerKbSupport)
            .withWhitelistSupport(new WhitelistSupportImpl(bridgeMainnetConstants.getWhitelistConstants(), whitelistStorageProvider, activations, mock(SignatureCache.class)))
            .withFederationSupport(federationSupport)
            .build();
    }

    private PartialMerkleTree createPmtAndMockBlockStore(BtcTransaction btcTransaction, int height) throws BlockStoreException {
        PartialMerkleTree pmt = new PartialMerkleTree(btcMainnetParams, new byte[]{0x3f}, Collections.singletonList(btcTransaction.getHash()), 1);
        Sha256Hash blockMerkleRoot = pmt.getTxnHashAndMerkleRoot(new ArrayList<>());

        BtcBlock registerHeader = new BtcBlock(
            btcMainnetParams,
            1,
            BTC_BLOCK_HASH,
            blockMerkleRoot,
            1,
            1,
            1,
            new ArrayList<>()
        );

        StoredBlock block = new StoredBlock(registerHeader, new BigInteger("0"), height);

        co.rsk.bitcoinj.core.BtcBlock headBlock = new co.rsk.bitcoinj.core.BtcBlock(
            btcMainnetParams,
            1,
            BitcoinTestUtils.createHash(2),
            Sha256Hash.of(new byte[]{1}),
            1,
            1,
            1,
            new ArrayList<>()
        );

        btcBlockStore = mock(BtcBlockStoreWithCache.class);
        StoredBlock chainHead = new StoredBlock(headBlock, new BigInteger("0"), height + BridgeSupportRegisterBtcTransactionTest.bridgeMainnetConstants.getBtc2RskMinimumAcceptableConfirmations());
        when(btcBlockStore.getChainHead()).thenReturn(chainHead);

        when(btcBlockStore.getStoredBlockAtMainChainHeight(block.getHeight())).thenReturn(block);
        when(mockFactory.newInstance(any(), any(), any(), any())).thenReturn(btcBlockStore);

        co.rsk.bitcoinj.core.BtcBlock btcBlock = new co.rsk.bitcoinj.core.BtcBlock(
            btcMainnetParams,
            1,
            BTC_BLOCK_HASH,
            blockMerkleRoot,
            1,
            1,
            1,
            new ArrayList<>()
        );

        mockChainOfStoredBlocks(
            btcBlockStore,
            btcBlock,
            height + BridgeSupportRegisterBtcTransactionTest.bridgeMainnetConstants.getBtc2RskMinimumAcceptableConfirmations(),
            height
        );
        return pmt;
    }

    private PartialMerkleTree createPmtWithWitness(BtcTransaction btcTx) {
        List<Sha256Hash> hashesWithWitness = new ArrayList<>();
        hashesWithWitness.add(btcTx.getHash(true));
        byte[] bitsWithWitness = new byte[1];
        bitsWithWitness[0] = 0x3f;
        PartialMerkleTree partialMerkleTreeWithWitness = new PartialMerkleTree(btcMainnetParams, bitsWithWitness, hashesWithWitness, 1);
        Sha256Hash witnessMerkleRoot = partialMerkleTreeWithWitness.getTxnHashAndMerkleRoot(new ArrayList<>());
        CoinbaseInformation coinbaseInformation = new CoinbaseInformation(witnessMerkleRoot);
        when(bridgeStorageProvider.getCoinbaseInformation(any())).thenReturn(coinbaseInformation);
        return partialMerkleTreeWithWitness;
    }

    private void assertUtxosRegisteredWasNotEmitted() {
        assertEventWasNotEmitted(logs, BridgeEvents.UTXOS_REGISTERED.getEvent());
    }

    private void assertNotPendingUtxos(BtcTransaction releaseTx) {
        assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(releaseTx.getHash()));
    }

    @Nested
    class UnknownTransaction {

        private static Stream<Arguments> btc_transaction_sending_funds_to_unknown_address_args() {
            return Stream.of(
                Arguments.of(
                    fingerrootActivations,
                    false,
                    false,
                    false
                ),
                Arguments.of(
                    fingerrootActivations,
                    false,
                    true,
                    false
                ),
                Arguments.of(
                    fingerrootActivations,
                    false,
                    true,
                    true
                ),
                Arguments.of(
                    fingerrootActivations,
                    false,
                    false,
                    true
                ),


                Arguments.of(
                    arrowhead600Activations,
                    false,
                    false,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    false,
                    true,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    false,
                    true,
                    true
                ),
                Arguments.of(
                    arrowhead600Activations,
                    false,
                    false,
                    true
                ),

                Arguments.of(
                    arrowhead600Activations,
                    true,
                    false,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    true,
                    true,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    true,
                    true,
                    true
                ),
                Arguments.of(
                    arrowhead600Activations,
                    true,
                    false,
                    true
                )
            );
        }

        // fingerroot
        private void assertUnknownTxIsProcessedAsPegin(RskAddress expectedRskAddressToBeLogged, BtcTransaction btcTransaction, int protocolVersion) throws IOException {
            verify(bridgeEventLogger, times(1)).logPeginBtc(expectedRskAddressToBeLogged, btcTransaction, Coin.ZERO, protocolVersion);
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        // After arrowhead600Activations but before grace period
        private void assertUnknownTxIsRejectedWithInvalidAmountReason(BtcTransaction btcTransaction) throws IOException {
            verify(bridgeEventLogger, times(1)).logRejectedPegin(btcTransaction, INVALID_AMOUNT);
            verify(bridgeEventLogger, times(1)).logNonRefundablePegin(btcTransaction, NonRefundablePeginReason.INVALID_AMOUNT);
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeStorageProvider, never()).setHeightBtcTxhashAlreadyProcessed(any(), anyLong());
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        // After arrowhead600Activations and grace period
        private void assertUnknownTxIsIgnored() throws IOException {
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeStorageProvider, never()).setHeightBtcTxhashAlreadyProcessed(any(), anyLong());
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        @ParameterizedTest
        @MethodSource("btc_transaction_sending_funds_to_unknown_address_args")
        void registering_btc_transaction_sending_funds_to_unknown_address(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean shouldSendAmountBelowMinimum,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);

            BtcECKey senderBtcKey = new BtcECKey();
            ECKey senderRskKey = ECKey.fromPublicOnly(senderBtcKey.getPubKey());
            RskAddress rskAddress = new RskAddress(senderRskKey.getAddress());

            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, senderBtcKey));

            Coin amountToSend = shouldSendAmountBelowMinimum ? belowMinimumPeginTxValue : minimumPeginTxValue;
            btcTransaction.addOutput(amountToSend, userAddress);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            // fingerroot - unknown tx should be processed and try to register
            if (activations == fingerrootActivations) {
                assertUnknownTxIsProcessedAsPegin(rskAddress, btcTransaction, 0);
            }
            // arrowhead600Activations but before grace period - unknown tx should be rejected
            else if (activations == arrowhead600Activations && !shouldUsePegoutTxIndex) {
                assertUnknownTxIsRejectedWithInvalidAmountReason(btcTransaction);
            }
            // arrowhead600Activations and after grace period - unknown tx are just ignored
            else {
                assertUnknownTxIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("btc_transaction_sending_funds_to_unknown_address_args")
        void registering_btc_v1_transaction_sending_funds_to_unknown_address(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean shouldSendAmountBelowMinimum,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);

            BtcECKey senderBtcKey = new BtcECKey();
            ECKey senderRskKey = ECKey.fromPublicOnly(senderBtcKey.getPubKey());
            RskAddress rskAddress = new RskAddress(senderRskKey.getAddress());

            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, senderBtcKey));

            Coin amountToSend = shouldSendAmountBelowMinimum ? belowMinimumPeginTxValue : minimumPeginTxValue;
            btcTransaction.addOutput(amountToSend, userAddress);
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    1,
                    rskAddress,
                    Optional.empty()
                )
            );

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            // fingerroot - unknown tx should be processed and try to register
            if (activations == fingerrootActivations) {
                assertUnknownTxIsProcessedAsPegin(rskAddress, btcTransaction, 1);
            }
            // arrowhead600Activations but before grace period - unknown tx should be rejected
            else if (activations == arrowhead600Activations && !shouldUsePegoutTxIndex) {
                assertUnknownTxIsRejectedWithInvalidAmountReason(btcTransaction);
            }
            // arrowhead600Activations and after grace period - unknown tx are just ignored
            else {
                assertUnknownTxIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("btc_transaction_sending_funds_to_unknown_address_args")
        void registering_btc_transaction_many_outputs_to_unknown_addresses(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean shouldSendAmountBelowMinimum,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);

            BtcECKey senderBtcKey = new BtcECKey();
            ECKey senderRskKey = ECKey.fromPublicOnly(senderBtcKey.getPubKey());
            RskAddress rskAddress = new RskAddress(senderRskKey.getAddress());

            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, senderBtcKey));

            Coin amountToSend = shouldSendAmountBelowMinimum ? belowMinimumPeginTxValue : minimumPeginTxValue;

            btcTransaction.addOutput(amountToSend, userAddress);
            for (int i = 0; i < 10; i++) {
                btcTransaction.addOutput(amountToSend, new BtcECKey().toAddress(btcMainnetParams));
            }

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert

            // fingerroot - unknown tx should be processed and try to register
            if (activations == fingerrootActivations) {
                assertUnknownTxIsProcessedAsPegin(rskAddress, btcTransaction, 0);
            }
            // arrowhead600Activations but before grace period - unknown tx should be rejected
            else if (activations == arrowhead600Activations && !shouldUsePegoutTxIndex) {
                assertUnknownTxIsRejectedWithInvalidAmountReason(btcTransaction);
            }
            // arrowhead600Activations and after grace period - unknown tx are just ignored
            else {
                assertUnknownTxIsIgnored();
            }
        }

        // flyover pegin

        @ParameterizedTest
        @MethodSource("btc_transaction_sending_funds_to_unknown_address_args")
        void flyover_pegin(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean shouldSendAmountBelowMinimum,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            Keccak256 flyoverDerivationHash = PegUtils.getFlyoverDerivationHash(
                derivationArgumentsHash,
                userRefundBtcAddress,
                lpBtcAddress,
                lbcAddress,
                activations
            );

            Address flyoverFederationAddress = PegTestUtils.getFlyoverAddressFromRedeemScript(
                bridgeMainnetConstants,
                activeFederation.getRedeemScript(),
                Sha256Hash.wrap(flyoverDerivationHash.getBytes())
            );

            BtcTransaction btcTransaction = new BtcTransaction(bridgeMainnetConstants.getBtcParams());

            BtcECKey senderBtcKey = new BtcECKey();
            ECKey senderRskKey = ECKey.fromPublicOnly(senderBtcKey.getPubKey());
            RskAddress rskAddress = new RskAddress(senderRskKey.getAddress());
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, senderBtcKey));

            Coin amountToSend = shouldSendAmountBelowMinimum ? belowMinimumPeginTxValue : minimumPeginTxValue;
            btcTransaction.addOutput(amountToSend, flyoverFederationAddress);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            // fingerroot - unknown tx should be processed and try to register
            if (activations == fingerrootActivations) {
                assertUnknownTxIsProcessedAsPegin(rskAddress, btcTransaction, 0);
            }
            // arrowhead600Activations but before grace period - unknown tx should be rejected
            else if (activations == arrowhead600Activations && !shouldUsePegoutTxIndex) {
                assertUnknownTxIsRejectedWithInvalidAmountReason(btcTransaction);
            }
            // arrowhead600Activations and after grace period - unknown tx are just ignored
            else {
                assertUnknownTxIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("btc_transaction_sending_funds_to_unknown_address_args")
        void flyover_segwit_pegin(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean shouldSendAmountBelowMinimum,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            bridgeSupport = buildBridgeSupport(activations);
            Keccak256 flyoverDerivationHash = PegUtils.getFlyoverDerivationHash(
                derivationArgumentsHash,
                userRefundBtcAddress,
                lpBtcAddress,
                lbcAddress,
                activations
            );

            Address flyoverFederationAddress = PegTestUtils.getFlyoverAddressFromRedeemScript(
                bridgeMainnetConstants,
                activeFederation.getRedeemScript(),
                Sha256Hash.wrap(flyoverDerivationHash.getBytes())
            );

            BtcTransaction btcTransaction = new BtcTransaction(bridgeMainnetConstants.getBtcParams());

            BtcECKey senderBtcKey = new BtcECKey();
            ECKey senderRskKey = ECKey.fromPublicOnly(senderBtcKey.getPubKey());
            RskAddress rskAddress = new RskAddress(senderRskKey.getAddress());
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, senderBtcKey));

            Coin amountToSend = shouldSendAmountBelowMinimum ? belowMinimumPeginTxValue : minimumPeginTxValue;
            btcTransaction.addOutput(amountToSend, flyoverFederationAddress);

            TransactionWitness txWitness = new TransactionWitness(1);
            txWitness.setPush(0, new byte[]{0x1});
            btcTransaction.setWitness(0, txWitness);

            createPmtAndMockBlockStore(btcTransaction, height);

            PartialMerkleTree pmtWithWitness = createPmtWithWitness(btcTransaction);
            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmtWithWitness.bitcoinSerialize()
            );

            // assert
            // fingerroot - unknown tx should be processed and try to register
            if (activations == fingerrootActivations) {
                assertUnknownTxIsProcessedAsPegin(rskAddress, btcTransaction, 0);
            }
            // arrowhead600Activations but before grace period - unknown tx should be rejected
            else if (activations == arrowhead600Activations && !shouldUsePegoutTxIndex) {
                assertUnknownTxIsRejectedWithInvalidAmountReason(btcTransaction);
            }
            // arrowhead600Activations and after grace period - unknown tx are just ignored
            else {
                assertUnknownTxIsIgnored();
            }
        }
    }

    @Nested
    class PeginTransaction {
        private static final int ONE_PEGIN_UTXO = 1;
        private static final int MANY_PEGIN_UTXOS = 10;
        private static final Coin PEGIN_VALUE = Coin.COIN;
        // pegin v1 and legacy output to the federation is the first one
        private static final long OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED = 0;
        // pegin output to the retiring federation comes after the one to the active federation
        private static final long OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_RETIRING_FED = 1;
        // in buildPeginV1, the output to the federation comes after the op return output
        private static final long OUTPUT_INDEX_FOR_PEGIN_V1_OUTPUT_TO_FED = 1;

        private void assertPeginIsRejectedAndRefunded(ActivationConfig.ForBlock activations, BtcTransaction btcTransaction, Coin sentAmount, RejectedPeginReason expectedRejectedPeginReason) throws IOException {
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());

            assertEquals(1, pegoutsWaitingForConfirmations.getEntries(activations).size());
            Entry pegoutWaitingForConfirmationEntry = pegoutsWaitingForConfirmations.getEntries(activations).stream().findFirst().orElseThrow();
            BtcTransaction refundPegout = pegoutWaitingForConfirmationEntry.getBtcTransaction();
            Sha256Hash refundPegoutHash = refundPegout.getHash();
            List<Coin> refundPegoutOutpointValues = extractOutpointValues(refundPegout);

            verify(bridgeEventLogger, times(1)).logRejectedPegin(btcTransaction, expectedRejectedPeginReason);
            verify(bridgeEventLogger, times(1)).logReleaseBtcRequested(rskTx.getHash().getBytes(), refundPegout, sentAmount);

            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            verify(bridgeStorageProvider, never()).setPegoutTxSigHash(any());

            if (activations.isActive(ConsensusRule.RSKIP428)) {
                verify(bridgeEventLogger, times(1)).logPegoutTransactionCreated(refundPegoutHash, refundPegoutOutpointValues);
            } else {
                verify(bridgeEventLogger, never()).logPegoutTransactionCreated(any(), any());
            }
        }

        private void assertUtxosWereRegisteredInActiveFed(
            BtcTransaction btcTransaction,
            int expectedUtxosCount,
            int expectedBtcTxHeight
        ) throws IOException {
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            assertEquals(expectedUtxosCount, activeFederationUtxos.size());
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                btcTransaction,
                activeFederation,
                expectedBtcTxHeight
            );
            assertUtxosAreEqual(expectedUtxosRegistered, activeFederationUtxos);
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        private void assertUtxosWereRegisteredInActiveAndRetiringFed(BtcTransaction btcTransaction, int expectedBtcTxHeight) throws IOException {
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());

            assertEquals(1, activeFederationUtxos.size());
            List<UTXO> expectedActiveFederationUtxosRegistered = buildExpectedUtxosRegistered(
                btcTransaction,
                activeFederation,
                expectedBtcTxHeight
            );
            assertUtxosAreEqual(expectedActiveFederationUtxosRegistered, activeFederationUtxos);

            assertEquals(1, retiringFederationUtxos.size());
            List<UTXO> expectedRetiringFederationUtxosRegistered = buildExpectedUtxosRegistered(
                btcTransaction,
                retiringFederation,
                expectedBtcTxHeight
            );
            assertUtxosAreEqual(expectedRetiringFederationUtxosRegistered, retiringFederationUtxos);
        }

        private void verifyLogUtxosRegistered(
            ActivationConfig.ForBlock activations,
            BtcTransaction btcTransaction,
            List<Coin> expectedOutputValuesInSatoshis,
            List<Long> expectedOutputIndexes,
            Federation expectedFederation
        ) {
            if (activations.isActive(ConsensusRule.RSKIP643)) {
                verify(bridgeEventLogger, times(1)).logUtxosRegistered(
                    btcTransaction.getHash(),
                    expectedOutputValuesInSatoshis,
                    expectedOutputIndexes,
                    expectedFederation.getAddress()
                );
            } else {
                verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            }
        }

        // Before arrowhead600Activations is activated
        private void assertLegacyUndeterminedSenderPeginIsRejectedAsPeginV1InvalidPayloadBeforeRSKIP379(BtcTransaction btcTransaction) throws IOException {
            verify(bridgeEventLogger, times(1)).logRejectedPegin(
                btcTransaction, PEGIN_V1_INVALID_PAYLOAD
            );
            verify(bridgeEventLogger, times(1)).logNonRefundablePegin(
                btcTransaction,
                LEGACY_PEGIN_UNDETERMINED_SENDER
            );

            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());

            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logReleaseBtcRequested(any(), any(), any());
            verify(bridgeEventLogger, never()).logPegoutTransactionCreated(any(), any());

            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
            assertTrue(pegoutsWaitingForConfirmations.getEntries(allActivations).isEmpty());
        }

        // After arrowhead600Activations is activated
        private void assertLegacyUndeterminedSenderPeginIsRejected(BtcTransaction btcTransaction,
                                                                   ForBlock activations) throws IOException {

            assertInvalidPeginMarkedAsProcessed(activations);

            verify(bridgeEventLogger, times(1)).logRejectedPegin(
                btcTransaction, RejectedPeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER
            );
            verify(bridgeEventLogger, times(1)).logNonRefundablePegin(
                btcTransaction,
                LEGACY_PEGIN_UNDETERMINED_SENDER
            );

            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logReleaseBtcRequested(any(), any(), any());

            Assertions.assertTrue(activeFederationUtxos.isEmpty());
            Assertions.assertTrue(retiringFederationUtxos.isEmpty());
            Assertions.assertTrue(pegoutsWaitingForConfirmations.getEntries(activations).isEmpty());
        }

        private void assertInvalidPeginV1UndeterminedSenderIsRejected(BtcTransaction btcTransaction,
                                                                      ForBlock activations) throws IOException {

            assertInvalidPeginMarkedAsProcessed(activations);

            verify(bridgeEventLogger, times(1)).logRejectedPegin(
                btcTransaction, PEGIN_V1_INVALID_PAYLOAD
            );
            verify(bridgeEventLogger, times(1)).logNonRefundablePegin(
                btcTransaction,
                LEGACY_PEGIN_UNDETERMINED_SENDER
            );

            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logReleaseBtcRequested(any(), any(), any());
            verify(bridgeEventLogger, never()).logPegoutTransactionCreated(any(), any());

            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
            assertTrue(pegoutsWaitingForConfirmations.getEntries(activations).isEmpty());
        }

        private void assertInvalidPeginMarkedAsProcessed(ActivationConfig.ForBlock activations) throws IOException {
            // tx should be marked as processed if RSKIP459 is active and RSKIP551 is not active
            var shouldMarkTxAsProcessed = shouldMarkRejectedPeginAsProcessed(activations);
            if (shouldMarkTxAsProcessed) {
                verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(any(), anyLong());
            } else {
                verify(bridgeStorageProvider, never()).setHeightBtcTxhashAlreadyProcessed(any(), anyLong());
            }
        }

        // Before peg-out tx index gets in use
        private void assertInvalidPeginIsIgnored() throws IOException {
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeStorageProvider, never()).setHeightBtcTxhashAlreadyProcessed(any(), anyLong());
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        // After peg-out tx index gets in use
        private void assertInvalidPeginIsRejectedWithInvalidAmountReason(BtcTransaction btcTransaction, ActivationConfig.ForBlock activations) throws IOException {
            verify(bridgeEventLogger, times(1)).logRejectedPegin(btcTransaction, INVALID_AMOUNT);
            verify(bridgeEventLogger, times(1)).logNonRefundablePegin(btcTransaction, NonRefundablePeginReason.INVALID_AMOUNT);
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());

            assertInvalidPeginMarkedAsProcessed(activations);
            assertTrue(activeFederationUtxos.isEmpty());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        private int getExpectedUtxosHeight(ForBlock activations, int height) {
            return activations.isActive(ConsensusRule.RSKIP643) ? height : UTXO_HEIGHT_BEFORE_CARDAMOM;
        }

        private static Stream<Arguments> common_args() {
            // before RSKIP379 activation
            return Stream.of(
                Arguments.of(
                    fingerrootActivations,
                    false,
                    false
                ),
                Arguments.of(
                    fingerrootActivations,
                    false,
                    true
                ),

                // after RSKIP379 activation but before blockNumber to start using Pegout Index
                Arguments.of(
                    arrowhead600Activations,
                    false,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    false,
                    true
                ),

                // after RSKIP379 activation and after blockNumber to start using Pegout Index
                Arguments.of(
                    arrowhead600Activations,
                    true,
                    false
                ),
                Arguments.of(
                    arrowhead600Activations,
                    true,
                    true
                ),

                // after RSKIP551 activation should not mark invalid peg-ins as processed
                Arguments.of(
                    allActivations,
                    true,
                    false
                ),
                Arguments.of(
                    allActivations,
                    true,
                    true
                )
            );
        }

        private static Stream<Arguments> activationsAndShouldUsePegoutIndexArgs() {
            return Stream.of(
                // before RSKIP379 activation
                Arguments.of(
                    fingerrootActivations,
                    false
                ),
                // after RSKIP379 activation but before using Pegout Index
                Arguments.of(
                    arrowhead600Activations,
                    false
                ),
                // after RSKIP379 activation and after start using Pegout Index
                Arguments.of(
                    arrowhead600Activations,
                    true
                ),
                // after RSKIP551 activation should not mark invalid peg-ins as processed
                Arguments.of(
                    allActivations,
                    true
                )
            );
        }

        // Pegin tests
        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_legacy_to_active_fed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(amountToSend), eq(0));

            assertUtxosWereRegisteredInActiveFed(
                btcTransaction,
                ONE_PEGIN_UTXO,
                expectedUtxoHeight
            );
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(amountToSend),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_multiple_outputs_to_active_fed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));

            int numberOfOutputsToActiveFed = 10;
            List<Long> outputIndexesToActiveFed = new ArrayList<>();
            for (int i = 0; i < numberOfOutputsToActiveFed; i++) {
                btcTransaction.addOutput(minimumPeginTxValue, activeFederation.getAddress());
                outputIndexesToActiveFed.add((long) i);
            }

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(minimumPeginTxValue.multiply(numberOfOutputsToActiveFed)), eq(0));
            assertUtxosWereRegisteredInActiveFed(
                btcTransaction,
                numberOfOutputsToActiveFed,
                expectedUtxoHeight
            );

            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                Collections.nCopies(MANY_PEGIN_UTXOS, minimumPeginTxValue),
                outputIndexesToActiveFed,
                activeFederation
            );
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_to_active_fed_with_bech32_output(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());
            btcTransaction.addOutput(PegTestUtils.createBech32Output(btcMainnetParams, Coin.COIN));

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(amountToSend), eq(0));
            assertUtxosWereRegisteredInActiveFed(
                btcTransaction,
                ONE_PEGIN_UTXO,
                expectedUtxoHeight
            );
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(amountToSend),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_to_active_fed_equal_to_minimum_with_other_random_outputs_below_minimum(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(minimumPeginTxValue, activeFederation.getAddress());
            btcTransaction.addOutput(PegTestUtils.createBech32Output(btcMainnetParams, belowMinimumPeginTxValue));
            btcTransaction.addOutput(belowMinimumPeginTxValue, userAddress);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(minimumPeginTxValue), eq(0));
            assertUtxosWereRegisteredInActiveFed(
                btcTransaction,
                ONE_PEGIN_UTXO,
                expectedUtxoHeight
            );
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(minimumPeginTxValue),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_to_active_fed_below_minimum(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(belowMinimumPeginTxValue, activeFederation.getAddress());

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (shouldUsePegoutTxIndex) {
                assertInvalidPeginIsRejectedWithInvalidAmountReason(btcTransaction, activations);
            } else {
                assertInvalidPeginIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_to_active_fed_below_and_above_minimum(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(minimumPeginTxValue, activeFederation.getAddress());
            btcTransaction.addOutput(belowMinimumPeginTxValue, activeFederation.getAddress());

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (shouldUsePegoutTxIndex) {
                assertInvalidPeginIsRejectedWithInvalidAmountReason(btcTransaction, activations);
            } else {
                assertInvalidPeginIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("common_args")
        void pegin_multiple_outputs_to_active_fed_sum_amount_equal_to_minimum_pegin(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex,
            boolean existsRetiringFederation
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));

            Coin amountPerOutput = minimumPeginTxValue.div(10);

            for (int i = 0; i < 10; i++) {
                btcTransaction.addOutput(amountPerOutput, activeFederation.getAddress());
            }

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            if (existsRetiringFederation) {
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);
            }

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (shouldUsePegoutTxIndex) {
                assertInvalidPeginIsRejectedWithInvalidAmountReason(btcTransaction, activations);
            } else {
                assertInvalidPeginIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_to_active_and_retiring_fed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(minimumPeginTxValue, activeFederation.getAddress());
            btcTransaction.addOutput(minimumPeginTxValue, retiringFederation.getAddress());

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(minimumPeginTxValue.multiply(2)), eq(0));
            assertUtxosWereRegisteredInActiveAndRetiringFed(btcTransaction, expectedUtxoHeight);
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(minimumPeginTxValue),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(minimumPeginTxValue),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_RETIRING_FED),
                retiringFederation
            );
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_to_active_fed_below_minimum_and_retiring_above_minimum(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));

            btcTransaction.addOutput(belowMinimumPeginTxValue, activeFederation.getAddress());
            btcTransaction.addOutput(minimumPeginTxValue, retiringFederation.getAddress());

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (shouldUsePegoutTxIndex) {
                assertInvalidPeginIsRejectedWithInvalidAmountReason(btcTransaction, activations);
            } else {
                assertInvalidPeginIsIgnored();
            }
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_to_active_and_retiring_fed_and_unknown_address(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(minimumPeginTxValue, activeFederation.getAddress());
            btcTransaction.addOutput(minimumPeginTxValue, retiringFederation.getAddress());
            btcTransaction.addOutput(Coin.COIN, userAddress);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(minimumPeginTxValue.multiply(2)), eq(0));
            assertUtxosWereRegisteredInActiveAndRetiringFed(btcTransaction, expectedUtxoHeight);
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(minimumPeginTxValue),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(minimumPeginTxValue),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_RETIRING_FED),
                retiringFederation
            );
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_to_retiring_fed_can_be_registered(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, retiringFederation.getAddress());
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    1,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(amountToSend), eq(1));
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            Assertions.assertFalse(retiringFederationUtxos.isEmpty());

            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(amountToSend),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                retiringFederation
            );
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_two_rsk_op_return_cannot_be_registered(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, retiringFederation.getAddress());
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    1,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    1,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logRejectedPegin(btcTransaction, PEGIN_V1_INVALID_PAYLOAD);
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            assertTrue(retiringFederationUtxos.isEmpty());
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_invalid_protocol_legacy_sender_to_active_fed_(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    2,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logPeginBtc(any(), any(), any(), anyInt());
            verify(bridgeEventLogger, never()).logUtxosRegistered(any(), any(), any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logRejectedPegin(btcTransaction, PEGIN_V1_INVALID_PAYLOAD);

            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            assertTrue(activeFederationUtxos.isEmpty());
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_invalid_prefix_to_active_fed_can_be_registered(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;
            int expectedUtxoHeight = getExpectedUtxosHeight(activations, height);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptWithInvalidPrefix(
                    1,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(amountToSend), eq(0));
            assertUtxosWereRegisteredInActiveFed(
                btcTransaction,
                ONE_PEGIN_UTXO,
                expectedUtxoHeight
            );

            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(amountToSend),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation
            );
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_segwit_to_retiring_fed_can_be_registered(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
            btcTransaction.addOutput(amountToSend, retiringFederation.getAddress());
            btcTransaction.addOutput(
                Coin.ZERO,
                PegTestUtils.createOpReturnScriptForRsk(
                    1,
                    bridgeContractAddress,
                    Optional.empty()
                )
            );

            TransactionWitness txWitness = new TransactionWitness(1);
            txWitness.setPush(0, new byte[]{0x1});
            btcTransaction.setWitness(0, txWitness);

            createPmtAndMockBlockStore(btcTransaction, height);

            PartialMerkleTree pmtWithWitness = createPmtWithWitness(btcTransaction);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmtWithWitness.bitcoinSerialize()
            );

            // assert
            verify(bridgeEventLogger, never()).logRejectedPegin(any(), any());
            verify(bridgeEventLogger, never()).logNonRefundablePegin(any(), any());

            verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(btcTransaction), eq(amountToSend), eq(1));
            verify(bridgeStorageProvider, times(1)).setHeightBtcTxhashAlreadyProcessed(btcTransaction.getHash(false), rskExecutionBlock.getNumber());
            Assertions.assertFalse(retiringFederationUtxos.isEmpty());

            verifyLogUtxosRegistered(
                activations,
                btcTransaction,
                List.of(amountToSend),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                retiringFederation
            );
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_v1_to_active_fed_with_invalid_payload_and_unknown_sender_cannot_be_processed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            btcLockSenderProvider = mock(BtcLockSenderProvider.class);
            when(btcLockSenderProvider.tryGetBtcLockSender(any())).thenReturn(Optional.empty());

            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            List<BtcECKey> signers = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"key1", "key2", "key3"}, true);

            Federation unknownFed = createFederation(bridgeMainnetConstants, signers);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(
                BTC_TX_HASH,
                FIRST_OUTPUT_INDEX,
                new Script(new byte[]{})
            );

            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());
            btcTransaction.addOutput(Coin.ZERO, PegTestUtils.createOpReturnScriptForRskWithCustomPayload(1, new byte[]{}));

            spendFromFed(unknownFed, signers, btcTransaction);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (activations == fingerrootActivations){
                assertLegacyUndeterminedSenderPeginIsRejectedAsPeginV1InvalidPayloadBeforeRSKIP379(btcTransaction);
            } else {
                assertInvalidPeginV1UndeterminedSenderIsRejected(btcTransaction, activations);
            }
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_from_multisig_to_retiring_fed_can_be_refunded(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            List<BtcECKey> signers = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"key1", "key2", "key3"}, true);

            Federation unknownFed = createFederation(bridgeMainnetConstants, signers);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(
                BTC_TX_HASH,
                FIRST_OUTPUT_INDEX,
                ScriptBuilder.createP2SHMultiSigInputScript(null, unknownFed.getRedeemScript())
            );
            btcTransaction.addOutput(amountToSend, retiringFederation.getAddress());

            spendFromFed(unknownFed, signers, btcTransaction);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            assertPeginIsRejectedAndRefunded(activations, btcTransaction, amountToSend, RejectedPeginReason.LEGACY_PEGIN_MULTISIG_SENDER);
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_to_retiring_fed_cannot_be_processed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            btcLockSenderProvider = mock(BtcLockSenderProvider.class);
            when(btcLockSenderProvider.tryGetBtcLockSender(any())).thenReturn(Optional.empty());

            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            List<BtcECKey> signers = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"key1", "key2", "key3"}, true);

            Federation unknownFed = createFederation(bridgeMainnetConstants, signers);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(
                BTC_TX_HASH,
                FIRST_OUTPUT_INDEX,
                ScriptBuilder.createP2SHMultiSigInputScript(null, unknownFed.getRedeemScript())
            );
            btcTransaction.addOutput(amountToSend, retiringFederation.getAddress());

            spendFromFed(unknownFed, signers, btcTransaction);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (activations == fingerrootActivations){
                assertLegacyUndeterminedSenderPeginIsRejectedAsPeginV1InvalidPayloadBeforeRSKIP379(btcTransaction);
            } else {
                assertLegacyUndeterminedSenderPeginIsRejected(btcTransaction, activations);
            }
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void pegin_legacy_from_segwit_to_active_fed_cannot_be_processed(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            btcLockSenderProvider = mock(BtcLockSenderProvider.class);
            when(btcLockSenderProvider.tryGetBtcLockSender(any())).thenReturn(Optional.empty());

            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            List<BtcECKey> unknownFedSigners = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"key1", "key2", "key3"}, true);

            Federation unknownFed = createFederation(bridgeMainnetConstants, unknownFedSigners);

            BtcTransaction fundingTx = new BtcTransaction(btcMainnetParams);

            fundingTx.addInput(
                BTC_TX_HASH,
                FIRST_OUTPUT_INDEX,
                ScriptBuilder.createP2SHMultiSigInputScript(null, unknownFed.getRedeemScript())
            );
            fundingTx.addOutput(PegTestUtils.createBech32Output(btcMainnetParams, Coin.COIN));
            spendFromFed(unknownFed, unknownFedSigners, fundingTx);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(fundingTx.getOutput(FIRST_OUTPUT_INDEX));
            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());

            spendFromFed(unknownFed, unknownFedSigners, btcTransaction);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            if (activations == fingerrootActivations) {
                // BEFORE RSKIP379 REJECTED PEGIN WERE MARKED AS PROCESSED.
                assertLegacyUndeterminedSenderPeginIsRejectedAsPeginV1InvalidPayloadBeforeRSKIP379(btcTransaction);
            } else {
                assertLegacyUndeterminedSenderPeginIsRejected(btcTransaction, activations);
            }
        }

        @ParameterizedTest
        @MethodSource("activationsAndShouldUsePegoutIndexArgs")
        void invalid_pegin_v1_from_multisig_to_active_fed_can_be_refunded(
            ActivationConfig.ForBlock activations,
            boolean shouldUsePegoutTxIndex
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            int height = shouldUsePegoutTxIndex ? HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX : 1;

            List<BtcECKey> signers = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"key1", "key2", "key3"}, true);

            Federation unknownFed = createFederation(bridgeMainnetConstants, signers);

            Coin amountToSend = Coin.COIN;
            BtcTransaction btcTransaction = new BtcTransaction(btcMainnetParams);
            btcTransaction.addInput(
                BTC_TX_HASH,
                FIRST_OUTPUT_INDEX,
                ScriptBuilder.createP2SHMultiSigInputScript(null, unknownFed.getRedeemScript())
            );

            btcTransaction.addOutput(amountToSend, activeFederation.getAddress());

            btcTransaction.addOutput(Coin.ZERO, PegTestUtils.createOpReturnScriptForRskWithCustomPayload(1, new byte[]{}));

            spendFromFed(unknownFed, signers, btcTransaction);

            PartialMerkleTree pmt = createPmtAndMockBlockStore(btcTransaction, height);

            // act
            BridgeSupport bridgeSupport = buildBridgeSupport(activations);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                btcTransaction.bitcoinSerialize(),
                height,
                pmt.bitcoinSerialize()
            );

            // assert
            assertPeginIsRejectedAndRefunded(activations, btcTransaction, Coin.COIN, PEGIN_V1_INVALID_PAYLOAD);
        }

        @Nested
        class CoinbasePegin {
            private static final long FIRST_OUTPUT = 0;
            private static final long SECOND_OUTPUT = 1;

            private static final int BTC_TX_HEIGHT = HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX;
            private final List<BtcECKey> retiringFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "retiring");
            private final List<BtcECKey> activeFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "active");
            private final Coin valueToFed = Coin.COIN;
            private final BtcECKey senderKey = BitcoinTestUtils.getBtcEcKeyFromSeed("coinbaseSender");
            private final RskAddress senderRskAddress = BitcoinTestUtils.getRskAddressFromBtcPublicKey(senderKey);
            private final Address senderP2pkhAddress = senderKey.toAddress(btcMainnetParams);
            private final Script senderRedeemScript = ScriptBuilder.createRedeemScript(1, List.of(senderKey));
            private final Address senderP2shMultisigAddress = Address.fromP2SHScript(btcMainnetParams, ScriptBuilder.createP2SHOutputScript(senderRedeemScript));
            private final Script malformedPayload = PegTestUtils.createOpReturnScriptForRskWithMalformedPayload();

            private BtcTransaction coinbaseTx;

            @BeforeEach
            void setUpActiveFed() {
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withMembersBtcPublicKeys(activeFederationKeys)
                    .build();
            }

            @Nested
            class PreCardamom {
                @BeforeEach
                void setup() {
                    setUpBridgeSupport(vetiver900Activations, bridgeConstants, activeFederation.getCreationBlockNumber());
                    federationStorageProvider.setNewFederation(activeFederation);
                }

                @Test
                void registerBtcTransaction_legacyPeginFromP2pkhSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(senderRskAddress, valueToFed, 0, FIRST_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1FromP2pkhSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadFromP2pkhSender_shouldRejectItWithoutBuildingRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsNotBuilt(PEGIN_V1_INVALID_PAYLOAD);
                }

                @Test
                void registerBtcTransaction_legacyPeginFromP2shMultisigSender_shouldRejectItWithoutBuildingRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsNotBuilt(LEGACY_PEGIN_MULTISIG_SENDER);
                }

                @Test
                void registerBtcTransaction_peginV1FromP2shMultisigSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadFromP2shMultisigSender_shouldRejectItWithoutBuildingRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsNotBuilt(PEGIN_V1_INVALID_PAYLOAD);
                }

                @Test
                void registerBtcTransaction_legacyPeginWithoutSender_shouldRejectItWithoutRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(RejectedPeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER, NonRefundablePeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER);
                }

                @Test
                void registerBtcTransaction_peginV1WithoutSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadWithoutSender_shouldRejectItWithoutRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(PEGIN_V1_INVALID_PAYLOAD, NonRefundablePeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER);
                }

                @Test
                void registerBtcTransaction_legacyPeginBelowMinimum_shouldRejectItWithInvalidAmount() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(belowMinimumPeginTxValue, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(RejectedPeginReason.INVALID_AMOUNT, NonRefundablePeginReason.INVALID_AMOUNT);
                }

                @Test
                void registerBtcTransaction_legacyPeginToActiveAndRetiringFeds_shouldRegisterItInBoth() throws Exception {
                    // arrange
                    retiringFederation = P2shP2wshErpFederationBuilder.builder()
                        .withMembersBtcPublicKeys(retiringFederationKeys)
                        .withCreationBlockNumber(0L)
                        .build();
                    federationStorageProvider.setOldFederation(retiringFederation);

                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(valueToFed, retiringFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(senderRskAddress, valueToFed.multiply(2), 0, FIRST_OUTPUT);
                    UTXO expectedRetiringFedUtxo = buildExpectedCoinbaseUtxo(SECOND_OUTPUT, UTXO_HEIGHT_BEFORE_CARDAMOM);
                    assertUtxosAreEqual(List.of(expectedRetiringFedUtxo), federationSupport.getRetiringFederationBtcUTXOs());
                }

                private void assertCoinbasePeginWasRegistered(RskAddress expectedReceiver, Coin expectedAmount, int expectedProtocolVersion, long outputIndex) throws IOException {
                    assertLogPeginBtc(logs, coinbaseTx, expectedReceiver, expectedAmount, expectedProtocolVersion);
                    assertUtxosRegisteredWasNotEmitted();
                    assertCoinbaseUtxoWasRegisteredInActiveFed(outputIndex, UTXO_HEIGHT_BEFORE_CARDAMOM);
                }

                // Before RSKIP643 the coinbase UTXO of a refund has height 0, and the wallet takes it as never
                // mature, so the refund cannot be built.
                private void assertRefundIsNotBuilt(RejectedPeginReason reason) throws IOException {
                    assertLogRejectedPegin(logs, coinbaseTx, reason);
                    assertTransactionWasProcessed(coinbaseTx.getHash());
                    assertRefundWasNotCreated();
                    assertEventWasNotEmitted(logs, BridgeEvents.RELEASE_REQUESTED.getEvent());
                    assertUtxosRegisteredWasNotEmitted();
                    assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
                }
            }

            @Nested
            class PostCardamom {
                @BeforeEach
                void setup() {
                    setUpBridgeSupport(allActivations, bridgeConstants, activeFederation.getCreationBlockNumber());
                    federationStorageProvider.setNewFederation(activeFederation);
                }

                @Test
                void registerBtcTransaction_legacyPeginFromP2pkhSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(senderRskAddress, valueToFed, 0, FIRST_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1FromP2pkhSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadFromP2pkhSender_shouldRejectItAndRefundSender() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsBuilt(senderP2pkhAddress, PEGIN_V1_INVALID_PAYLOAD);
                }

                @Test
                void registerBtcTransaction_legacyPeginFromP2shMultisigSender_shouldRejectItAndRefundSender() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsBuilt(senderP2shMultisigAddress, LEGACY_PEGIN_MULTISIG_SENDER);
                }

                @Test
                void registerBtcTransaction_peginV1FromP2shMultisigSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadFromP2shMultisigSender_shouldRejectItAndRefundSender() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(btcMainnetParams, BTC_TX_HEIGHT, senderRedeemScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertRefundIsBuilt(senderP2shMultisigAddress, PEGIN_V1_INVALID_PAYLOAD);
                }

                @Test
                void registerBtcTransaction_legacyPeginWithoutSender_shouldRejectItWithoutRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(RejectedPeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER, NonRefundablePeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER);
                }

                @Test
                void registerBtcTransaction_peginV1WithoutSender_shouldRegisterIt() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(Coin.ZERO, opReturnScript);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(destinationRskAddress, valueToFed, 1, SECOND_OUTPUT);
                }

                @Test
                void registerBtcTransaction_peginV1WithMalformedPayloadWithoutSender_shouldRejectItWithoutRefund() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithoutSender(btcMainnetParams, BTC_TX_HEIGHT);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(Coin.ZERO, malformedPayload);

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(PEGIN_V1_INVALID_PAYLOAD, NonRefundablePeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER);
                }

                @Test
                void registerBtcTransaction_legacyPeginBelowMinimum_shouldRejectItWithInvalidAmount() throws Exception {
                    // arrange
                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(belowMinimumPeginTxValue, activeFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRejectedWithoutRefund(RejectedPeginReason.INVALID_AMOUNT, NonRefundablePeginReason.INVALID_AMOUNT);
                }

                @Test
                void registerBtcTransaction_legacyPeginToActiveAndRetiringFeds_shouldRegisterItInBoth() throws Exception {
                    // arrange
                    retiringFederation = P2shP2wshErpFederationBuilder.builder()
                        .withMembersBtcPublicKeys(retiringFederationKeys)
                        .withCreationBlockNumber(0L)
                        .build();
                    federationStorageProvider.setOldFederation(retiringFederation);

                    coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, BTC_TX_HEIGHT, senderKey);
                    coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
                    coinbaseTx.addOutput(valueToFed, retiringFederation.getAddress());

                    // act
                    registerCoinbasePegin();

                    // assert
                    assertCoinbasePeginWasRegistered(senderRskAddress, valueToFed.multiply(2), 0, FIRST_OUTPUT);
                    assertLogUtxosRegistered(logs, coinbaseTx.getHash(), List.of(valueToFed), List.of(SECOND_OUTPUT), retiringFederation.getAddress());
                    UTXO expectedRetiringFedUtxo = buildExpectedCoinbaseUtxo(SECOND_OUTPUT, BTC_TX_HEIGHT);
                    assertUtxosAreEqual(List.of(expectedRetiringFedUtxo), federationSupport.getRetiringFederationBtcUTXOs());
                }

                private void assertCoinbasePeginWasRegistered(RskAddress expectedReceiver, Coin expectedAmount, int expectedProtocolVersion, long outputIndex) throws IOException {
                    assertLogPeginBtc(logs, coinbaseTx, expectedReceiver, expectedAmount, expectedProtocolVersion);
                    assertLogUtxosRegistered(logs, coinbaseTx.getHash(), List.of(valueToFed), List.of(outputIndex), activeFederation.getAddress());
                    assertCoinbaseUtxoWasRegisteredInActiveFed(outputIndex, BTC_TX_HEIGHT);
                }

                // The refund spends only the coinbase outputs, so no other federation UTXO waits for the coinbase to mature
                private void assertRefundIsBuilt(Address expectedRefundAddress, RejectedPeginReason reason) throws IOException {
                    assertLogRejectedPegin(logs, coinbaseTx, reason);
                    assertTransactionWasProcessed(coinbaseTx.getHash());
                    assertUtxosRegisteredWasNotEmitted();
                    assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());

                    assertJustOneRefundWasCreated();
                    BtcTransaction refundTx = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                    assertEquals(1, refundTx.getInputs().size());
                    assertEquals(coinbaseTx.getHash(), refundTx.getInput(0).getOutpoint().getHash());
                    assertEquals(1, refundTx.getOutputs().size());
                    assertEquals(expectedRefundAddress, refundTx.getOutput(0).getScriptPubKey().getToAddress(btcMainnetParams));
                    assertLogReleaseRequested(logs, rskTx.getHash(), refundTx.getHash(), valueToFed);
                }
            }

            private UTXO buildExpectedCoinbaseUtxo(long outputIndex, int expectedUtxoHeight) {
                TransactionOutput output = coinbaseTx.getOutput(outputIndex);
                return UTXOBuilder.builder()
                    .withTransactionHash(coinbaseTx.getHash())
                    .withOutpointIndex(outputIndex)
                    .withValue(output.getValue())
                    .withBlockHeight(expectedUtxoHeight)
                    .isCoinbase(true)
                    .withScriptPubKey(output.getScriptPubKey())
                    .build();
            }

            private void registerCoinbasePegin() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                PartialMerkleTree pmtWithTransactions = buildPMTAndRecreateChainForTransactionRegistration(
                    bridgeStorageProvider,
                    bridgeConstants,
                    BTC_TX_HEIGHT,
                    coinbaseTx,
                    btcBlockStore
                );

                bridgeSupport.registerBtcTransaction(
                    rskTx,
                    coinbaseTx.bitcoinSerialize(),
                    BTC_TX_HEIGHT,
                    pmtWithTransactions.bitcoinSerialize()
                );
                bridgeSupport.save();
            }

            private void assertCoinbaseUtxoWasRegisteredInActiveFed(long outputIndex, int expectedUtxoHeight) throws IOException {
                assertTransactionWasProcessed(coinbaseTx.getHash());
                assertRefundWasNotCreated();
                UTXO expectedUtxo = buildExpectedCoinbaseUtxo(outputIndex, expectedUtxoHeight);
                assertUtxosAreEqual(List.of(expectedUtxo), federationSupport.getActiveFederationBtcUTXOs());
            }

            private void assertCoinbasePeginWasRejectedWithoutRefund(RejectedPeginReason rejectedReason, NonRefundablePeginReason nonRefundableReason) throws IOException {
                assertLogRejectedPegin(logs, coinbaseTx, rejectedReason);
                assertLogUnrefundablePegin(logs, coinbaseTx, nonRefundableReason);
                assertPeginWasNotProcessed(coinbaseTx.getHash());
            }
        }

        void setUp(ForBlock activations) {
            networkParameters = bridgeConstants.getBtcParams();
            setUpBridgeSupport(activations, bridgeConstants, activeFederation.getCreationBlockNumber());
            federationStorageProvider.setOldFederation(retiringFederation);
            federationStorageProvider.setNewFederation(activeFederation);
        }

        private void registerPegin(BtcTransaction pegin) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            PartialMerkleTree pmtWithTransactions = buildPMTAndRecreateChainForTransactionRegistration(
                bridgeStorageProvider,
                bridgeConstants,
                (int) rskExecutionBlockNumber,
                pegin,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                (int) rskExecutionBlockNumber,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeSupport.save();
        }

        private void assertPeginWasRegisteredSuccessfully(Sha256Hash peginTxHash) throws IOException {
            assertTransactionWasProcessed(peginTxHash);
            assertRefundWasNotCreated();
            assertUtxosSize(1);
        }

        private void assertTransactionWasProcessed(Sha256Hash transactionHash) throws IOException {
            Optional<Long> rskBlockHeightAtWhichBtcTxWasProcessed = bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(transactionHash);
            assertTrue(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());

            assertEquals(rskExecutionBlockNumber, rskBlockHeightAtWhichBtcTxWasProcessed.get());
        }

        private void assertJustOneRefundWasCreated() throws IOException {
            assertEquals(1, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(allActivations).size());
        }

        private void assertPeginWasNotProcessed(Sha256Hash peginTxHash) throws IOException {
            assertTransactionWasNotProcessed(peginTxHash);
            assertRefundWasNotCreated();
            assertUtxosSize(0);
            assertUtxosRegisteredWasNotEmitted();
        }

        private void assertRefundWasNotCreated() throws IOException {
            assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(allActivations).size());
        }

        private void assertTransactionWasNotProcessed(Sha256Hash transactionHash) throws IOException {
            Optional<Long> rskBlockHeightAtWhichBtcTxWasProcessed = bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(transactionHash);
            assertFalse(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());
        }

        private void assertUtxosSize(int expectedSize) {
            assertEquals(expectedSize, federationSupport.getActiveFederationBtcUTXOs().size());
        }

        @Nested
        @TestInstance(TestInstance.Lifecycle.PER_CLASS)
        @Tag("Pegin refund tests")
        class PeginRefundTestsWhenRetiringAndActiveFeds {
            private final int activeFedCreationBlockNumber = bridgeMainnetConstants.getBtcHeightWhenPegoutTxIndexActivates()
                + bridgeMainnetConstants.getPegoutTxIndexGracePeriodInBtcBlocks(); // we want pegout tx index to be activated

            private final List<BtcECKey> multiSigKeys = Arrays.asList(
                BitcoinTestUtils.getBtcEcKeyFromSeed("key1"),
                BitcoinTestUtils.getBtcEcKeyFromSeed("key2"),
                BitcoinTestUtils.getBtcEcKeyFromSeed("key3")
            );
            private final Script multiSigRedeemScript = ScriptBuilder.createRedeemScript(2, multiSigKeys);
            private final Coin prevTxValue = Coin.COIN;
            private final Coin valueToSend = prevTxValue.div(4);
            private final Address anotherOutputAddress = BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "address");

            private BtcTransaction prevTx;

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_sentToP2shErpRetiringFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have one input, related to the retiring fed
                assertPeginWasRejectedAndRefunded(1, pegin);
                // since retiring fed is legacy, redeem data should be in the script sig
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_twoOutputsSentToP2shErpRetiringFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, retiringFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have two inputs, both related to the retiring fed
                int expectedAmoutOfRefundTxInputs = 2;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // retiring fed is legacy
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
                assertRefundInputIsFromLegacyFederation(retiringFederation, 1);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_sentToP2shErpRetiringFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have one input, related to the retiring fed
                assertPeginWasRejectedAndRefunded(1, pegin);
                // since retiring fed is legacy, redeem data should be in the script sig
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_twoOutputsSentToP2shErpRetiringFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, retiringFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have two inputs, both related to the retiring fed
                int expectedAmoutOfRefundTxInputs = 2;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // retiring fed is legacy
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
                assertRefundInputIsFromLegacyFederation(retiringFederation, 1);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_sentToP2shP2wshErpActiveFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have one input, related to the active fed
                assertPeginWasRejectedAndRefunded(1, pegin);
                // since active fed is segwit, redeem data should be in the witness
                assertRefundInputIsFromSegwitFederation(activeFederation, 0);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_twoOutputsSentToP2shP2wshErpActiveFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, activeFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have two inputs, both related to the active fed
                int expectedAmoutOfRefundTxInputs = 2;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // active fed is segwit
                assertRefundInputIsFromSegwitFederation(activeFederation, 0);
                assertRefundInputIsFromSegwitFederation(activeFederation, 1);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_sentToP2shP2wshErpActiveFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have one input, related to the active fed
                assertPeginWasRejectedAndRefunded(1, pegin);
                // since active fed is segwit, redeem data should be in the witness
                assertRefundInputIsFromSegwitFederation(activeFederation, 0);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_twoOutputsSentToP2shP2wshErpActiveFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, activeFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have two inputs, both related to the active fed
                int expectedAmoutOfRefundTxInputs = 2;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // active fed is segwit
                assertRefundInputIsFromSegwitFederation(activeFederation, 0);
                assertRefundInputIsFromSegwitFederation(activeFederation, 1);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_sentToBothP2shErpRetiringFedAndP2shErpActiveFed_shouldRefund() throws Exception {
                // arrange
                List<BtcECKey> retiringFedKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{
                    "member01",
                    "member02",
                    "member03",
                    "member04",
                    "member05",
                    "member06",
                    "member07",
                    "member08"
                }, true);
                retiringFederation = P2shErpFederationBuilder.builder()
                    .withMembersBtcPublicKeys(retiringFedKeys)
                    .build();
                activeFederation = P2shErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(lovell700Activations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have three inputs, two related to the retiring fed and one to the active fed
                int expectedAmoutOfRefundTxInputs = 3;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // both feds are legacy
                // first and second inputs should belong to retiring fed
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
                assertRefundInputIsFromLegacyFederation(retiringFederation, 1);
                // third input should belong to active fed
                assertRefundInputIsFromLegacyFederation(activeFederation, 2);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_sentToBothP2shErpRetiringFedAndP2shErpActiveFed_shouldRefund() throws Exception {
                // arrange
                List<BtcECKey> retiringFedKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{
                    "member01",
                    "member02",
                    "member03",
                    "member04",
                    "member05",
                    "member06",
                    "member07",
                    "member08"
                }, true);
                retiringFederation = P2shErpFederationBuilder.builder()
                    .withMembersBtcPublicKeys(retiringFedKeys)
                    .build();
                activeFederation = P2shErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(lovell700Activations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                registerPegin(pegin);

                // assert
                // refund tx should have three inputs, one related to the retiring fed and two to the active fed
                int expectedAmoutOfRefundTxInputs = 3;
                assertPeginWasRejectedAndRefunded(expectedAmoutOfRefundTxInputs, pegin);
                // both feds are legacy
                // first input should belong to retiring fed
                assertRefundInputIsFromLegacyFederation(retiringFederation, 0);
                // second and third inputs should belong to active fed
                assertRefundInputIsFromLegacyFederation(activeFederation, 1);
                assertRefundInputIsFromLegacyFederation(activeFederation, 2);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHMultisigSender_sentToBothP2shErpRetiringFedAndP2shP2wshErpActiveFed_shouldNotRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                // act
                registerPegin(pegin);

                // assert
                assertRejectedPeginWasNotRefunded(pegin);
            }

            @Test
            void registerBtcTransaction_coinbaseWithP2SHMultisigSender_sentToBothP2shErpRetiringFedAndP2shP2wshErpActiveFed_shouldNotRefund() throws Exception {
                // arrange
                // From Reed on, new federations are segwit, so legacy retiring and segwit active feds
                // happens just after reed and before vetiver activations.
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder().build();
                setUp(reed800Activations);

                BtcTransaction coinbaseTx = buildCoinbaseFromP2shMultiSig();
                coinbaseTx.addOutput(valueToSend, retiringFederation.getAddress());
                coinbaseTx.addOutput(valueToSend, activeFederation.getAddress());

                // act
                registerCoinbase(coinbaseTx);

                // assert
                assertRejectedPeginWasNotRefunded(coinbaseTx);
            }

            @Test
            void registerBtcTransaction_coinbaseWithP2SHMultisigSender_sentToP2shP2wshErpRetiringFed_shouldRefund() throws Exception {
                // arrange
                retiringFederation = P2shP2wshErpFederationBuilder.builder()
                    .withMembersBtcPublicKeys(BitcoinTestUtils.getBtcEcKeys(20, "retiring"))
                    .withCreationBlockNumber(0L)
                    .build();
                activeFederation = P2shP2wshErpFederationBuilder.builder().build();
                setUp(allActivations);

                BtcTransaction coinbaseTx = buildCoinbaseFromP2shMultiSig();
                coinbaseTx.addOutput(valueToSend, retiringFederation.getAddress());

                // act
                registerCoinbase(coinbaseTx);

                // assert
                assertPeginWasRejectedAndRefunded(1, coinbaseTx);
                assertRefundInputIsFromSegwitFederation(retiringFederation, 0);
            }

            @Test
            void registerBtcTransaction_legacyPeginP2SHP2WSHMultisigSender_sentToBothP2shErpRetiringFedAndP2shP2wshErpActiveFed_shouldNotRefund() throws Exception {
                // arrange
                retiringFederation = P2shErpFederationBuilder.builder().build();
                activeFederation = P2shP2wshErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .build();
                setUp(allActivations);

                BtcTransaction pegin = buildPeginFromP2shP2wshMultiSig();
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, retiringFederation.getAddress());
                pegin.addOutput(valueToSend, activeFederation.getAddress());

                // act
                registerPegin(pegin);

                // assert
                assertRejectedPeginWasNotRefunded(pegin);
            }

            private void assertPeginWasRejectedAndRefunded(int expectedAmountOfRefundInputs, BtcTransaction rejectedPegin) throws IOException {
                BtcTransaction pegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertEquals(expectedAmountOfRefundInputs, pegout.getInputs().size());

                assertLogRejectedPegin(logs, rejectedPegin, LEGACY_PEGIN_MULTISIG_SENDER);
                assertUtxosRegisteredWasNotEmitted();
            }

            private void assertRefundInputIsFromLegacyFederation(Federation federation, int inputToFederationIndex) throws IOException {
                BtcTransaction pegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                var inputToFederation = pegout.getInput(inputToFederationIndex);
                assertScriptSigHasExpectedInputRedeemData(inputToFederation, federation.getRedeemScript());
            }

            private void assertRefundInputIsFromSegwitFederation(Federation federation, int inputToFederationIndex) throws IOException {
                BtcTransaction pegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                var inputToFederation = pegout.getInput(inputToFederationIndex);
                var inputWitness = pegout.getWitness(inputToFederationIndex);

                assertWitnessAndScriptSigHaveExpectedInputRedeemData(
                    inputWitness,
                    inputToFederation,
                    federation.getRedeemScript()
                );
            }

            private void assertRejectedPeginWasNotRefunded(BtcTransaction rejectedPegin) throws IOException {
                assertEquals(0, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(allActivations).size());

                assertLogRejectedPegin(logs, rejectedPegin, LEGACY_PEGIN_MULTISIG_SENDER);
                assertLogUnrefundablePegin(logs, rejectedPegin, OUTPUTS_SENT_TO_DIFFERENT_TYPES_OF_FEDS);
                assertUtxosRegisteredWasNotEmitted();
            }

            // A coinbase scriptSig holds at most 100 bytes, so the sender redeem script is a 1-of-1 multisig
            private BtcTransaction buildCoinbaseFromP2shMultiSig() {
                Script oneOfOneRedeemScript = ScriptBuilder.createRedeemScript(1, multiSigKeys.subList(0, 1));
                return BitcoinTestUtils.createCoinbaseTransactionWithP2shMultisigSender(
                    btcMainnetParams,
                    HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX,
                    oneOfOneRedeemScript
                );
            }

            private void registerCoinbase(BtcTransaction coinbaseTx) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                PartialMerkleTree pmtWithTransactions = buildPMTAndRecreateChainForTransactionRegistration(
                    bridgeStorageProvider,
                    bridgeConstants,
                    HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX,
                    coinbaseTx,
                    btcBlockStore
                );

                bridgeSupport.registerBtcTransaction(
                    rskTx,
                    coinbaseTx.bitcoinSerialize(),
                    HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX,
                    pmtWithTransactions.bitcoinSerialize()
                );
                bridgeSupport.save();
            }

            private BtcTransaction buildPeginFromP2shMultiSig() {
                Script multiSigOutputScript = ScriptBuilder.createP2SHOutputScript(multiSigRedeemScript);
                prevTx = new BtcTransaction(btcMainnetParams);
                prevTx.addOutput(prevTxValue, multiSigOutputScript);

                BtcTransaction peginFromP2shMultiSig = new BtcTransaction(btcMainnetParams);
                peginFromP2shMultiSig.addInput(prevTx.getOutput(0));

                Script inputScript = createBaseInputScriptThatSpendsFromRedeemScript(multiSigRedeemScript);
                peginFromP2shMultiSig.getInput(0).setScriptSig(inputScript);

                peginFromP2shMultiSig.addOutput(prevTxValue.div(6), anotherOutputAddress); // to have one output sent to a different address

                return peginFromP2shMultiSig;
            }

            private BtcTransaction buildPeginFromP2shP2wshMultiSig() {
                Script multiSigOutputScript = ScriptBuilder.createP2SHP2WSHOutputScript(multiSigRedeemScript);
                prevTx = new BtcTransaction(btcMainnetParams);
                prevTx.addOutput(prevTxValue, multiSigOutputScript);

                BtcTransaction peginFromP2shP2wshMultiSig = new BtcTransaction(btcMainnetParams);
                peginFromP2shP2wshMultiSig.addInput(prevTx.getOutput(0));

                Script inputScript = createBaseInputScriptThatSpendsFromRedeemScript(multiSigRedeemScript);
                peginFromP2shP2wshMultiSig.getInput(0).setScriptSig(inputScript);

                peginFromP2shP2wshMultiSig.addOutput(prevTxValue.div(6), anotherOutputAddress); // to have one output sent to a different address

                return peginFromP2shP2wshMultiSig;
            }
        }

        private BtcTransaction buildLegacyPegin(Federation federation, Script userScriptPubKey) {
            BtcTransaction pegin = new BtcTransaction(networkParameters);
            pegin.addInput(BTC_TX_HASH, 0, userScriptPubKey);

            pegin.addOutput(PEGIN_VALUE, federation.getAddress());

            return pegin;
        }

        private BtcTransaction buildPeginV1(Federation federation, Script userScriptPubKey) {
            BtcTransaction pegin = new BtcTransaction(networkParameters);
            pegin.addInput(BTC_TX_HASH, 0, userScriptPubKey);

            pegin.addOutput(Coin.ZERO, opReturnScript);
            pegin.addOutput(PEGIN_VALUE, federation.getAddress());

            return pegin;
        }

        @Nested
        @TestInstance(TestInstance.Lifecycle.PER_CLASS)
        @Tag("Pegin from users with non/parseable script pub keys")
        class PeginFromUserWithDifferentScriptPubKey {
            private final Script nonParseableScriptPubKey = ScriptBuilder.createInputScript(null, BitcoinTestUtils.getBtcEcKeyFromSeed("abc"));
            private final Script parseableScriptPubKey = ScriptBuilder.createInputScript(null, BtcECKey.fromPublicOnly(
                Hex.decode("0377a6c71c43d9fac4343f87538cd2880cf5ebefd3dd1d9aabdbbf454bca162de9")
            ));
            private final List<BtcECKey> realActiveFedKeys = List.of(
                BtcECKey.fromPublicOnly(Hex.decode("02099fd69cf6a350679a05593c3ff814bfaa281eb6dde505c953cf2875979b1209")),
                BtcECKey.fromPublicOnly(Hex.decode("0222caa9b1436ebf8cdf0c97233a8ca6713ed37b5105bcbbc674fd91353f43d9f7")),
                BtcECKey.fromPublicOnly(Hex.decode("022a159227df514c7b7808ee182ae07d71770b67eda1e5ee668272761eefb2c24c")),
                BtcECKey.fromPublicOnly(Hex.decode("02afc230c2d355b1a577682b07bc2646041b5d0177af0f98395a46018da699b6da")),
                BtcECKey.fromPublicOnly(Hex.decode("02b1645d3f0cff938e3b3382b93d2d5c082880b86cbb70b6600f5276f235c28392")),
                BtcECKey.fromPublicOnly(Hex.decode("030297f45c6041e322ecaee62eb633e84825da984009c731cba980286f532b8d96")),
                BtcECKey.fromPublicOnly(Hex.decode("039ee63f1e22ed0eb772fe0a03f6c34820ce8542f10e148bc3315078996cb81b25")),
                BtcECKey.fromPublicOnly(Hex.decode("03e2fbfd55959660c94169320ed0a778507f8e4c7a248a71c6599a4ce8a3d956ac")),
                BtcECKey.fromPublicOnly(Hex.decode("03eae17ad1d0094a5bf33c037e722eaf3056d96851450fb7f514a9ed3af1dbb570"))
            );

            private final byte[] testnetRealPeginSerialized = Hex.decode("0200000002d5dfff21c0e1f0b02dcbcda77a56ffd6412b79d2081bc4bc0466cf3f0913b297010000006a47304402201dc13fabe4b29d0a596a84f6f15b3d2d636625a8aa02acb8a4635038322040e10220421d22271ca64b7c02b496dc916f092ea84a74e811f81a328f2f9d888aaee59b01210342e7b7961475e1fcb0e604ed34fc554f14ce7f931373646e98e463ae52a4b564fdffffffd5dfff21c0e1f0b02dcbcda77a56ffd6412b79d2081bc4bc0466cf3f0913b297020000006a47304402207e0add6292ac318db6657aeeb717818136f0f4d6e4efef35302ce72a79731fba0220297c3259eed72cd15fae7e0b9a63d2321e415eb6bd36c023bd179455f236147301210342e7b7961475e1fcb0e604ed34fc554f14ce7f931373646e98e463ae52a4b564fdffffff030000000000000000446a4252534b540147bc43b214c418c101b976f8bbb5101ed262a069011ae302de6607907116810e598b83897b00f764d5c0eff2d4911d78c411bf873de759e10d3b2eeaba04bc0300000000001976a914dfc505d84d81d346563fe9726a76c28e9ea8454588ac20a107000000000017a91405804450706addc3c6df3a400a22397ecaafe2d687cfba3d00");
            private final BtcTransaction testnetRealPegin = new BtcTransaction(BridgeTestNetConstants.getInstance().getBtcParams(), testnetRealPeginSerialized);

            @BeforeEach
            void beforeEach() {
                bridgeConstants = BridgeMainNetConstants.getInstance();
                networkParameters = bridgeConstants.getBtcParams();

                retiringFederation = P2shErpFederationBuilder.builder()
                    .build();

                int activeFedCreationBlockNumber = bridgeConstants.getBtcHeightWhenPegoutTxIndexActivates()
                    + bridgeConstants.getPegoutTxIndexGracePeriodInBtcBlocks();
                activeFederation = P2shErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .withMembersBtcPublicKeys(realActiveFedKeys)
                    .build();
            }

            @Test
            void registerBtcTx_legacyPeginWithParseableScriptPubKey_withoutSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildLegacyPegin(activeFederation, parseableScriptPubKey);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForLegacyPegin(pegin);
            }

            @Test
            void registerBtcTx_legacyPeginWithParseableScriptPubKey_withSVPOnGoing_shouldRegisterPegIn() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildLegacyPegin(activeFederation, parseableScriptPubKey);

                // save svp spend tx hash, so it enters the flow that throws exception
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForLegacyPegin(pegin);
            }

            @Test
            void registerBtcTx_legacyPeginWithParseableScriptPubKey_beforeRSKIP305_withSVPOnGoing_shouldThrowISE() throws IOException {
                // arrange
                setUp(lovell700Activations);
                BtcTransaction pegin = buildLegacyPegin(activeFederation, parseableScriptPubKey);

                // save svp spend tx hash, so it enters the flow that throws exception
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act & assert
                assertThrows(IllegalStateException.class, () -> registerPegin(pegin));
                assertPeginWasNotProcessed(pegin.getHash());
            }

            @Test
            void registerBtcTx_legacyPeginWithNonParseableScriptPubKey_withoutSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildLegacyPegin(activeFederation, nonParseableScriptPubKey);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForLegacyPegin(pegin);
            }

            @Test
            void registerBtcTx_legacyPeginWithNonParseableScriptPubKey_withSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildLegacyPegin(activeFederation, nonParseableScriptPubKey);
                // save svp spend tx hash
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForLegacyPegin(pegin);
            }

            @Test
            void registerBtcTx_peginV1WithNonParseableScriptPubKey_withoutSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildPeginV1(activeFederation, nonParseableScriptPubKey);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForPeginV1(pegin);
            }

            @Test
            void registerBtcTx_peginV1WithNonParseableScriptPubKey_withSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildPeginV1(activeFederation, nonParseableScriptPubKey);
                // save svp spend tx hash
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForPeginV1(pegin);
            }

            @Test
            void registerBtcTx_peginV1WithParseableScriptPubKey_withSVPOnGoing_shouldRegisterPegin() throws IOException, BlockStoreException, BridgeIllegalArgumentException {
                // arrange
                setUp(allActivations);
                BtcTransaction pegin = buildPeginV1(activeFederation, parseableScriptPubKey);
                // save svp spend tx hash
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act
                registerPegin(pegin);

                //assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForPeginV1(pegin);
            }

            @Test
            void registerBtcTx_peginV1WithParseableScriptPubKey_beforeRSKIP305_withSVPOnGoing_shouldThrowISE() throws IOException {
                // arrange
                setUp(lovell700Activations);
                BtcTransaction pegin = buildPeginV1(activeFederation, parseableScriptPubKey);
                // save svp spend tx hash
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act & assert
                assertThrows(IllegalStateException.class, () -> registerPegin(pegin));
                assertPeginWasNotProcessed(pegin.getHash());
            }

            @Test
            void registerBtcTx_peginV1WithParseableScriptPubKey_withoutSVPOnGoing_shouldRegisterPegin() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeMainNetConstants.getInstance();
                setUp(allActivations);
                BtcTransaction pegin = buildPeginV1(activeFederation, parseableScriptPubKey);

                // act
                registerPegin(pegin);

                // assert
                assertPeginWasRegisteredSuccessfully(pegin.getHash());
                assertLogUtxosRegisteredForPeginV1(pegin);
            }

            // data from testnet real pegin v1 that had a parseable script pub key
            // and was malformed (with an incorrect op return)
            // https://mempool.space/testnet/tx/77a135b5f233671686e655e462efa5d87013d94b105b8fcacc219e78503866a6
            @Test
            void registerBtcTx_testnetRealPeginV1_withSVPOnGoing_beforeRSKIP305_shouldThrowISE() throws IOException {
                // arrange
                bridgeConstants = BridgeTestNetConstants.getInstance();
                networkParameters = bridgeConstants.getBtcParams();
                FederationConstants federationConstants = bridgeConstants.getFederationConstants();

                List<BtcECKey> erpFedPubKeys = federationConstants.getErpFedPubKeysList();
                retiringFederation = P2shErpFederationBuilder.builder()
                    .withNetworkParameters(networkParameters)
                    .withErpPublicKeys(erpFedPubKeys)
                    .build();

                int activeFedCreationBlockNumber = bridgeConstants.getBtcHeightWhenPegoutTxIndexActivates()
                    + bridgeConstants.getPegoutTxIndexGracePeriodInBtcBlocks();
                activeFederation = P2shErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .withMembersBtcPublicKeys(realActiveFedKeys)
                    .withNetworkParameters(networkParameters)
                    .withErpPublicKeys(erpFedPubKeys)
                    .build();

                setUp(lovell700Activations);
                // save svp spend tx hash, so it enters the flow that throws exception as it happens in reality
                bridgeStorageProvider.setSvpSpendTxHashUnsigned(Sha256Hash.ZERO_HASH);

                // act & assert
                assertThrows(IllegalStateException.class, () -> registerPegin(testnetRealPegin));
                assertPeginWasNotProcessed(testnetRealPegin.getHash());
            }

            @Test
            void registerBtcTx_testnetRealPeginV1_withoutSVPOnGoing_shouldRegisterAndRefundPegin() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeTestNetConstants.getInstance();
                networkParameters = bridgeConstants.getBtcParams();
                FederationConstants federationConstants = bridgeConstants.getFederationConstants();

                List<BtcECKey> erpFedPubKeys = federationConstants.getErpFedPubKeysList();
                retiringFederation = P2shErpFederationBuilder.builder()
                    .withNetworkParameters(networkParameters)
                    .withErpPublicKeys(erpFedPubKeys)
                    .build();

                int activeFedCreationBlockNumber = bridgeConstants.getBtcHeightWhenPegoutTxIndexActivates()
                    + bridgeConstants.getPegoutTxIndexGracePeriodInBtcBlocks();
                activeFederation = P2shErpFederationBuilder.builder()
                    .withCreationBlockNumber(activeFedCreationBlockNumber)
                    .withMembersBtcPublicKeys(realActiveFedKeys)
                    .withNetworkParameters(networkParameters)
                    .withErpPublicKeys(erpFedPubKeys)
                    .build();

                setUp(allActivations);

                // act
                registerPegin(testnetRealPegin);

                // assert
                assertTransactionWasProcessed(testnetRealPegin.getHash());
                assertJustOneRefundWasCreated();
                assertUtxosSize(0);
                assertUtxosRegisteredWasNotEmitted();
            }

            private void assertLogUtxosRegisteredForLegacyPegin(BtcTransaction pegin) {
                assertLogUtxosRegistered(
                    logs,
                    pegin.getHash(),
                    List.of(PEGIN_VALUE),
                    List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                    activeFederation.getAddress()
                );
            }

            private void assertLogUtxosRegisteredForPeginV1(BtcTransaction pegin) {
                assertLogUtxosRegistered(
                    logs,
                    pegin.getHash(),
                    List.of(PEGIN_VALUE),
                    List.of(OUTPUT_INDEX_FOR_PEGIN_V1_OUTPUT_TO_FED),
                    activeFederation.getAddress()
                );
            }
        }

        @Nested
        class NewUtxoHeight {
            @Test
            void registerBtcTransaction_forLegacyPeginToActiveAndRetiringFeds_forVetiver_shouldRegisterUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                BtcTransaction pegin = buildLegacyPeginToActiveAndRetiringFeds();

                // act
                registerPeginToActiveAndRetiringFeds(vetiver900Activations, pegin);

                // assert
                verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(pegin), eq(minimumPeginTxValue.multiply(2)), eq(0));
                assertUtxosWereRegisteredInActiveAndRetiringFed(pegin, UTXO_HEIGHT_BEFORE_CARDAMOM);
            }

            @Test
            void registerBtcTransaction_forLegacyPeginToActiveAndRetiringFeds_shouldRegisterUtxosWithBtcTxHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                BtcTransaction pegin = buildLegacyPeginToActiveAndRetiringFeds();

                // act
                registerPeginToActiveAndRetiringFeds(allActivations, pegin);

                // assert
                verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(pegin), eq(minimumPeginTxValue.multiply(2)), eq(0));
                assertUtxosWereRegisteredInActiveAndRetiringFed(pegin, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            }

            @Test
            void registerBtcTransaction_forPeginV1ToActiveAndRetiringFeds_forVetiver_shouldRegisterUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                BtcTransaction pegin = buildPeginV1ToActiveAndRetiringFeds();

                // act
                registerPeginToActiveAndRetiringFeds(vetiver900Activations, pegin);

                // assert
                verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(pegin), eq(minimumPeginTxValue.multiply(2)), eq(1));
                assertUtxosWereRegisteredInActiveAndRetiringFed(pegin, UTXO_HEIGHT_BEFORE_CARDAMOM);
            }

            @Test
            void registerBtcTransaction_forPeginV1ToActiveAndRetiringFeds_shouldRegisterUtxosWithBtcTxHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                BtcTransaction pegin = buildPeginV1ToActiveAndRetiringFeds();

                // act
                registerPeginToActiveAndRetiringFeds(allActivations, pegin);

                // assert
                verify(bridgeEventLogger, times(1)).logPeginBtc(any(), eq(pegin), eq(minimumPeginTxValue.multiply(2)), eq(1));
                assertUtxosWereRegisteredInActiveAndRetiringFed(pegin, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            }

            private BtcTransaction buildLegacyPeginToActiveAndRetiringFeds() {
                BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
                pegin.addInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, ScriptBuilder.createInputScript(null, new BtcECKey()));
                pegin.addOutput(minimumPeginTxValue, activeFederation.getAddress());
                pegin.addOutput(minimumPeginTxValue, retiringFederation.getAddress());
                return pegin;
            }

            private BtcTransaction buildPeginV1ToActiveAndRetiringFeds() {
                BtcTransaction pegin = buildLegacyPeginToActiveAndRetiringFeds();
                pegin.addOutput(Coin.ZERO, opReturnScript);
                return pegin;
            }

            private void registerPeginToActiveAndRetiringFeds(ActivationConfig.ForBlock activations, BtcTransaction pegin) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                PartialMerkleTree pmt = createPmtAndMockBlockStore(pegin, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                when(federationStorageProvider.getOldFederation(federationMainnetConstants, activations)).thenReturn(retiringFederation);

                BridgeSupport bridgeSupport = buildBridgeSupport(activations);
                bridgeSupport.registerBtcTransaction(
                    rskTx,
                    pegin.bitcoinSerialize(),
                    HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX,
                    pmt.bitcoinSerialize()
                );
            }
        }
    }

    @Nested
    class ReleaseTransactions {
        // the bridge saves the federations pending utxos with no height, it is set once the release is registered
        private static final int FEDERATIONS_PENDING_UTXO_HEIGHT = 0;

        private final Coin changeValue = minimumPeginTxValue.add(Coin.SATOSHI);
        private final List<BtcECKey> erpPubKeys = federationMainnetConstants.getErpFedPubKeysList();
        private final long activationDelay = federationMainnetConstants.getErpFedActivationDelay();
        private final List<BtcECKey> retiringFederationKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"newMember01", "newMember02", "newMember03", "newMember04", "newMember05", "member06", "member07", "member08", "member09"}, true);
        private List<BtcECKey> activeFederationKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"member01", "member02", "member03", "member04", "member05", "member06", "member07", "member08", "member09"}, true);
        Federation activeFederation;
        Federation retiringFederation;

        private void setupLegacyActiveAndLegacyRetiringFeds(ForBlock activations, int creationBlockNumber) {
            NetworkParameters btcParams = bridgeConstants.getBtcParams();
            activeFederation = P2shErpFederationBuilder.builder()
                .withNetworkParameters(btcParams)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(creationBlockNumber)
                .build();
            retiringFederation = P2shErpFederationBuilder.builder()
                .withNetworkParameters(btcParams)
                .withMembersBtcPublicKeys(retiringFederationKeys)
                .withErpActivationDelay(bridgeConstants.getFederationConstants().getErpFedActivationDelay())
                .withErpPublicKeys(bridgeConstants.getFederationConstants().getErpFedPubKeysList())
                .withCreationBlockNumber(creationBlockNumber)
                .build();

            setUpBridgeSupport(activations, bridgeConstants, activeFederation.getCreationBlockNumber());

            federationStorageProvider.setOldFederation(retiringFederation);
            federationStorageProvider.setNewFederation(activeFederation);
        }

        private void setupSegwitActiveAndLegacyRetiringFeds() {
            activeFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX)
                .build();
            retiringFederation = P2shErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(retiringFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX)
                .build();

            // From Reed on, new federations are segwit, so legacy retiring and segwit active feds
            // happens just after reed and before vetiver activations.
            setUpBridgeSupport(reed800Activations, bridgeMainnetConstants, activeFederation.getCreationBlockNumber());

            federationStorageProvider.setOldFederation(retiringFederation);
            federationStorageProvider.setNewFederation(activeFederation);
        }

        private void setupSegwitActiveAndSegwitRetiringFeds(ForBlock activations) {
            activeFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX)
                .build();
            retiringFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(retiringFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX)
                .build();

            setUpBridgeSupport(activations, bridgeMainnetConstants, activeFederation.getCreationBlockNumber());

            federationStorageProvider.setOldFederation(retiringFederation);
            federationStorageProvider.setNewFederation(activeFederation);
        }

        private void setupLegacyActiveFed(ForBlock activations, int creationBlockNumber) {
            activeFederation = P2shErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(creationBlockNumber)
                .build();

            setUpBridgeSupport(activations, bridgeMainnetConstants, activeFederation.getCreationBlockNumber());

            federationStorageProvider.setNewFederation(activeFederation);
        }

        private void setupSegwitActiveFed(ForBlock activations) {
            activeFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withMembersBtcPublicKeys(activeFederationKeys)
                .withErpActivationDelay(activationDelay)
                .withErpPublicKeys(erpPubKeys)
                .withCreationBlockNumber(HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX)
                .build();

            setUpBridgeSupport(activations, bridgeMainnetConstants, activeFederation.getCreationBlockNumber());

            federationStorageProvider.setNewFederation(activeFederation);
        }

        @Nested
        class PegoutTransaction {

            @Test
            void registerBtcTransaction_withNoChangeOutput_forFingerroot_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_forFingerroot_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withoutPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withoutPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_forReed_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withoutRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(vetiver900Activations);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutput_withoutRetiringFed_withSegwitActiveFed_shouldNotRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(allActivations);
                BtcTransaction btcTransaction = getReleaseTxWithOneInputAndOutputWithoutChange(activeFederation, activeFederationKeys, userAddress);
                // with no output sent to the live federations, no federations pending utxos are saved

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                assertReleaseTxWasNotProcessed(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_notInPegoutTxIndexWithChangeOutputFromFederation_withLegacyActiveAndRetiringFeds_forVetiver_shouldBeDetectedAsLegacyPeginRejectedAndRefunded() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(vetiver900Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneInputAndOutputWithChange();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertLogRejectedPegin(logs, btcTransaction, LEGACY_PEGIN_MULTISIG_SENDER);

                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertReleaseRejectionWasSettled(
                    repository,
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    List.of(changeValue),
                    changeValue
                );

                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_notInPegoutTxIndexWithChangeOutputFromFederation_withSegwitActiveAndRetiringFeds_forVetiver_shouldBeDetectedAsLegacyPeginRejectedAndRefunded() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithOneInputAndOutputWithChange();

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertLogRejectedPegin(logs, btcTransaction, LEGACY_PEGIN_MULTISIG_SENDER);

                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertReleaseRejectionWasSettled(
                    repository,
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    List.of(changeValue),
                    changeValue
                );

                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_notInPegoutTxIndexWithChangeOutputFromFederation_withSegwitActiveAndRetiringFeds_shouldBeDetectedAsLegacyPeginRejectedAndRefunded() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithOneInputAndOutputWithChange();

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                assertLogRejectedPegin(logs, btcTransaction, LEGACY_PEGIN_MULTISIG_SENDER);

                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertReleaseRejectionWasSettled(
                    repository,
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    List.of(changeValue),
                    changeValue
                );

                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_forFingerroot_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_forFingerroot_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withoutPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withoutPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_forReed_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxInFederationsPendingBtcUtxos(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
                assertLogUtxosRegisteredForPegoutChange(btcTransaction);
                assertNotPendingUtxos(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withoutRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputsAndChangeOutput_withoutRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndInputsWithChangeOutput();
                registerPegoutTxInFederationsPendingBtcUtxos(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
                assertLogUtxosRegisteredForPegoutChange(btcTransaction);
                assertNotPendingUtxos(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_forFingerroot_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_forFingerroot_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withoutPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withoutPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_forReed_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxInFederationsPendingBtcUtxos(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
                assertLogUtxosRegisteredForPegoutChange(btcTransaction);
                assertNotPendingUtxos(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withoutRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInputAndChangeOutput_withoutRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithManyOutputsAndOneInputWithChangeOutput();
                registerPegoutTxInFederationsPendingBtcUtxos(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    btcTransaction,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertPegoutWithChangeWasProcessed(btcTransaction, expectedUtxosRegistered);
                assertLogUtxosRegisteredForPegoutChange(btcTransaction);
                assertNotPendingUtxos(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_forFingerroot_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_forFingerroot_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withoutPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withoutPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withPegoutIndex_forArrowhead_withRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withPegoutIndex_forArrowhead_withoutRetiringFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerLegacyReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_forReed_withRetiringFed_withSegwitActiveFed_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                registerPegoutTxSigHash(btcTransaction);
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withRetiringFed_withSegwitActiveFed_shouldNotRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                // with no output sent to the live federations, no federations pending utxos are saved
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                assertReleaseTxWasNotProcessed(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withoutRetiringFed_withSegwitActiveFed_forVetiver_shouldRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(vetiver900Activations);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();
                registerPegoutTxSigHash(btcTransaction);

                // act
                registerReleaseTransaction(btcTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                assertReleaseTxWasProcessedWithNoNewUtxo(btcTransaction);
            }

            @Test
            void registerBtcTransaction_withNoChangeOutputAndManyInputs_withoutRetiringFed_withSegwitActiveFed_shouldNotRegisterPegoutTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(allActivations);
                BtcTransaction btcTransaction = getPegoutTxWithOneOutputAndManyInputsWithoutChange();

                // act
                // with no output sent to the live federations, no federations pending utxos are saved
                registerReleaseTransaction(btcTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                assertReleaseTxWasNotProcessed(btcTransaction);
                assertUtxosRegisteredWasNotEmitted();
            }

            private void assertPegoutWithChangeWasProcessed(BtcTransaction pegout, List<UTXO> expectedUtxosRegistered) throws IOException {
                assertReleaseTxWasProcessed(pegout);
                assertOneUtxoAddedInActiveFed();
                assertUtxosAreEqual(expectedUtxosRegistered, federationSupport.getActiveFederationBtcUTXOs());
                assertNoUtxoWasAddedInRetiringFed();
            }

            private void assertLogUtxosRegisteredForPegoutChange(BtcTransaction pegout) {
                // the pegout change output is added last, after all the user outputs
                long outputIndexForPegoutChange = pegout.getOutputs().size() - 1L;
                assertLogUtxosRegistered(
                    logs,
                    pegout.getHash(),
                    List.of(changeValue),
                    List.of(outputIndexForPegoutChange),
                    activeFederation.getAddress()
                );
            }

            private BtcTransaction getPegoutTxWithOneInputAndOutputWithChange() {
                return PegoutTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withActiveFederation(activeFederation)
                    .withInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, Coin.COIN)
                    .withOutput(Coin.COIN, userAddress)
                    .withChangeAmount(changeValue)
                    .withSignatures(activeFederationKeys)
                    .build();
            }

            private BtcTransaction getPegoutTxWithManyOutputsAndInputsWithChangeOutput() {
                PegoutTransactionBuilder pegoutTxBuilder = PegoutTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withActiveFederation(activeFederation)
                    .withSignatures(activeFederationKeys);
                addManyInputs(pegoutTxBuilder);
                addManyOutputsWithChangeOutput(pegoutTxBuilder);
                return pegoutTxBuilder.build();
            }

            private BtcTransaction getPegoutTxWithManyOutputsAndOneInputWithChangeOutput() {
                PegoutTransactionBuilder pegoutTxBuilder = PegoutTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withActiveFederation(activeFederation)
                    .withInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, Coin.COIN)
                    .withSignatures(activeFederationKeys);
                addManyOutputsWithChangeOutput(pegoutTxBuilder);
                return pegoutTxBuilder.build();
            }

            private void addManyOutputsWithChangeOutput(PegoutTransactionBuilder pegoutTxBuilder) {
                Coin minimumPegoutTxValue = bridgeMainnetConstants.getMinimumPegoutTxValue();
                Coin quarterMinimumPegoutTxValue = minimumPegoutTxValue.div(4);
                for (int i = 0; i < 10; i++) {
                    pegoutTxBuilder.withOutput(quarterMinimumPegoutTxValue.add(Coin.CENT), BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "user" + i));
                }

                for (int i = 0; i < 10; i++) {
                    pegoutTxBuilder.withOutput(quarterMinimumPegoutTxValue.multiply(2).add(Coin.CENT), BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "user" + i + 10));
                }

                for (int i = 0; i < 10; i++) {
                    pegoutTxBuilder.withOutput(minimumPegoutTxValue.add(Coin.CENT), BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "user" + i + 20));
                }

                for (int i = 0; i < 10; i++) {
                    pegoutTxBuilder.withOutput(minimumPegoutTxValue.add(Coin.COIN), BitcoinTestUtils.createP2PKHAddress(btcMainnetParams, "user" + i + 30));
                }

                pegoutTxBuilder.withChangeAmount(changeValue);
            }

            private BtcTransaction getPegoutTxWithOneOutputAndManyInputsWithoutChange() {
                Coin minimumPegoutTxValue = bridgeMainnetConstants.getMinimumPegoutTxValue();
                PegoutTransactionBuilder pegoutTxBuilder = PegoutTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withActiveFederation(activeFederation)
                    .withOutput(minimumPegoutTxValue, userAddress)
                    .withoutChange()
                    .withSignatures(activeFederationKeys);
                addManyInputs(pegoutTxBuilder);
                return pegoutTxBuilder.build();
            }
        }

        @Nested
        class MigrationTransaction {
            // BitcoinTestUtils.createHash(0) is the zero hash, which would make the prev tx look like a
            // coinbase, so prev tx indexes start at 1
            private static final int FIRST_PREV_TX_INDEX = 1;
            private static final int MANY_MIGRATION_INPUTS = 50;
            private static final int ONE_MIGRATION_UTXO = 1;
            private static final int MANY_MIGRATION_UTXOS = 40;
            private static final int OLD_FEDERATION_MIGRATION_HEIGHT = 5;

            // registerReleaseTransaction needs a witness-bearing tx, so the retired fed must be segwit
            private Federation buildSegwitRetiredFed() {
                return P2shP2wshErpFederationBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withMembersBtcPublicKeys(retiredFedSigners)
                    .withErpActivationDelay(activationDelay)
                    .withErpPublicKeys(erpPubKeys)
                    .build();
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, UTXO_HEIGHT_BEFORE_CARDAMOM, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_withSegwitActiveAndRetiringFeds_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerPegoutTxSigHash(migrationTx);
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneInputAndOutput_withSegwitActiveAndRetiringFeds_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_notInPegoutTxIndex_forArrowhead_shouldBeDetectedAsLegacyPeginRejectedAndRefunded() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertLogRejectedPegin(logs, migrationTx, LEGACY_PEGIN_MULTISIG_SENDER);
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertLegacyReleaseRejectionWasSettled(
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    Coin.COIN,
                    arrowhead600Activations
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(migrationTx);
            }

            @Test
            void registerBtcTransaction_notInPegoutTxIndex_forReed_withSegwitActiveFed_shouldBeDetectedAsLegacyPeginRejectedAndRefunded() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiringFederation, retiringFederationKeys, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertLogRejectedPegin(logs, migrationTx, LEGACY_PEGIN_MULTISIG_SENDER);
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertReleaseRejectionWasSettled(
                    repository,
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    List.of(Coin.COIN),
                    Coin.COIN
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(migrationTx);
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_withSegwitActiveAndRetiringFeds_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();

                // act
                registerPegoutTxSigHash(migrationTx);
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndInputs_withSegwitActiveAndRetiringFeds_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndInputs();
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_withSegwitActiveAndRetiringFeds_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();
                registerPegoutTxSigHash(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withManyOutputsAndOneInput_withSegwitActiveAndRetiringFeds_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction migrationTx = getMigrationTxWithManyOutputsAndOneInput();
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_withSegwitActiveAndRetiringFeds_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();
                registerPegoutTxSigHash(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withOneOutputAndManyInputs_withSegwitActiveAndRetiringFeds_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction migrationTx = getMigrationTxWithOneOutputAndManyInputs();
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(fingerrootActivations);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(arrowhead600Activations);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(arrowhead600Activations);
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(reed800Activations);

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_withSegwitActiveAndRetiringFeds_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(vetiver900Activations);
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(vetiver900Activations);

                // act
                registerPegoutTxSigHash(migrationTx);
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithOneInputAndOutput_withSegwitActiveAndRetiringFeds_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndSegwitRetiringFeds(allActivations);
                BtcTransaction migrationTx = getMigrationTxWithFlyoverUtxo(allActivations);
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithManyOutputsAndInputs_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyInputsAndOutputsWithFlyoverUtxo(fingerrootActivations);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithManyOutputsAndInputs_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyInputsAndOutputsWithFlyoverUtxo(arrowhead600Activations);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithManyOutputsAndInputs_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveAndLegacyRetiringFeds(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getMigrationTxWithManyInputsAndOutputsWithFlyoverUtxo(arrowhead600Activations);
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_withFlyoverUtxoWithManyOutputsAndInputs_forReed_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveAndLegacyRetiringFeds();
                BtcTransaction migrationTx = getMigrationTxWithManyInputsAndOutputsWithFlyoverUtxo(reed800Activations);

                // act
                registerPegoutTxSigHash(migrationTx);
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    MANY_MIGRATION_UTXOS,
                    expectedUtxosRegistered
                );
                assertUtxosRegisteredWasNotEmitted();
            }

            @Test
            void registerBtcTransaction_fromLastRetiredFederation_forFingerroot_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                federationStorageProvider.setLastRetiredFederationP2SHScript(retiredFed.getP2SHScript());
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiredFed, retiredFedSigners, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_fromLastRetiredFederation_withoutPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                federationStorageProvider.setLastRetiredFederationP2SHScript(retiredFed.getP2SHScript());
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiredFed, retiredFedSigners, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_fromRetiredFederationNotInStorage_forFingerroot_shouldRejectAndRefund() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(fingerrootActivations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiredFed, retiredFedSigners, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertLogRejectedPegin(logs, migrationTx, LEGACY_PEGIN_MULTISIG_SENDER);
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertLegacyReleaseRejectionWasSettled(
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    Coin.COIN,
                    fingerrootActivations
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(migrationTx);
            }

            @Test
            void registerBtcTransaction_fromRetiredFederationNotInStorage_withoutPegoutIndex_forArrowhead_shouldRejectAndRefund() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_BEFORE_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiredFed, retiredFedSigners, activeFederation.getAddress());

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_BEFORE_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                assertLogRejectedPegin(logs, migrationTx, LEGACY_PEGIN_MULTISIG_SENDER);
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                assertLegacyReleaseRejectionWasSettled(
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    Coin.COIN,
                    arrowhead600Activations
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(migrationTx);
            }

            @Test
            void registerBtcTransaction_fromRetiredFederationNotInStorage_withPegoutIndex_forArrowhead_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupLegacyActiveFed(arrowhead600Activations, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(retiredFed, retiredFedSigners, activeFederation.getAddress());
                registerPegoutTxSigHash(migrationTx);

                // act
                registerLegacyReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX, bridgeMainnetConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_fromRetiredFederationNotInStorage_withSegwitActiveFed_forVetiver_shouldRegisterMigrationTxUtxosWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(vetiver900Activations);
                Federation segwitRetiredFed = buildSegwitRetiredFed();
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(segwitRetiredFed, retiredFedSigners, activeFederation.getAddress());
                registerPegoutTxSigHash(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_fromRetiredFederationNotInStorage_withSegwitActiveFed_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                setupSegwitActiveFed(allActivations);
                Federation segwitRetiredFed = buildSegwitRetiredFed();
                BtcTransaction migrationTx = getReleaseTxWithOneInputAndOutputWithoutChange(segwitRetiredFed, retiredFedSigners, activeFederation.getAddress());
                registerPegoutTxInFederationsPendingBtcUtxos(migrationTx);

                // act
                registerReleaseTransaction(migrationTx, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    migrationTx,
                    activeFederation,
                    HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
                );
                assertMigrationTxWasProcessed(
                    migrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
                assertLogUtxosRegisteredForMigration(migrationTx);
                assertNotPendingUtxos(migrationTx);
            }

            @Test
            void registerBtcTransaction_signedByOldFederation_realTx_beforeRSKIP199_testnet_shouldBeDetectedAsPeginAndRejected() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeTestNetConstants.getInstance();
                NetworkParameters btcParams = bridgeConstants.getBtcParams();

                // data from https://mempool.space/testnet/tx/0c0c4f64512ed1b82b0cc714a519d6155e89367d2def26246506b785fc09a322
                byte[] realRawTx = Hex.decode("0100000001b73f8f5b95b57840cc2f236915ff0c61bbcf71e51dfc9dbb0229bd3efb71f51200000000fc0047304402207b7752b0fe0e3c6c6bf273e6c4e6f0aa021f5b04204565d1020b75aaf2e9bd6c02205dae67b2dd19dede55de05889791fb0e2d67fbafd2835fb52cde949be7ee2e30014730440220298d954f84d7f00fc0f3bbc61c5d7e8de04feec28202fab8f9df3892bfe630af0220678f2934f59708c08748ca3b7214880eb3a785e55e60fddb54c08abe92f62f84014c69522102368f3524c4af7ac42d346adf6e81b9214b517db3d6251f0a45bde62e6c8d4f222102801d1086b8b480a0f3519ab06f6056d9cdacdbaa20cd2b005cd0ff845e3a4e69210333374514e573c1ae770ba9e1fd0817e6bec4c0557f4ca5beb2b69662a9a0fcb353aeffffffff0163ee10000000000017a91457f76bf3ab818811c740929ac7a5e3ef8c7a34b98700000000");
                BtcTransaction realMigrationTx = new BtcTransaction(btcParams, realRawTx);

                activeFederationKeys = List.of(
                    BtcECKey.fromPublicOnly(Hex.decode("023f0283519167f1603ba92b060146baa054712b938a61f35605ba08773142f4da")),
                    BtcECKey.fromPublicOnly(Hex.decode("02afc230c2d355b1a577682b07bc2646041b5d0177af0f98395a46018da699b6da")),
                    BtcECKey.fromPublicOnly(Hex.decode("031174d64db12dc2dcdc8064a53a4981fa60f4ee649a954e01bcae221fc60777a2")),
                    BtcECKey.fromPublicOnly(Hex.decode("0344a3c38cd59afcba3edcebe143e025574594b001700dec41e59409bdbd0f2a09")),
                    BtcECKey.fromPublicOnly(Hex.decode("039a060badbeb24bee49eb2063f616c0f0f0765d4ca646b20a88ce828f259fcdb9"))
                );
                activeFederation = StandardMultiSigFederationBuilder.builder()
                    .withNetworkParameters(btcParams)
                    .withMembersBtcPublicKeys(activeFederationKeys)
                    .build();
                setUpBridgeSupport(papyrus200Activations, bridgeConstants, activeFederation.getCreationBlockNumber());
                federationStorageProvider.setNewFederation(activeFederation);

                // act
                registerOldFederationMigrationTxBeforeRSKIP199(realMigrationTx, bridgeConstants);

                // assert
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                Coin realValueSent = realMigrationTx.getOutputSum();
                assertLegacyReleaseRejectionWasSettled(
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    realValueSent,
                    papyrus200Activations
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(realMigrationTx);
            }

            @Test
            void registerBtcTransaction_signedByOldFederation_realTx_afterRSKIP199_testnet_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeTestNetConstants.getInstance();
                NetworkParameters btcParams = bridgeConstants.getBtcParams();

                // data from https://mempool.space/testnet/tx/0c0c4f64512ed1b82b0cc714a519d6155e89367d2def26246506b785fc09a322
                byte[] realRawTx = Hex.decode("0100000001b73f8f5b95b57840cc2f236915ff0c61bbcf71e51dfc9dbb0229bd3efb71f51200000000fc0047304402207b7752b0fe0e3c6c6bf273e6c4e6f0aa021f5b04204565d1020b75aaf2e9bd6c02205dae67b2dd19dede55de05889791fb0e2d67fbafd2835fb52cde949be7ee2e30014730440220298d954f84d7f00fc0f3bbc61c5d7e8de04feec28202fab8f9df3892bfe630af0220678f2934f59708c08748ca3b7214880eb3a785e55e60fddb54c08abe92f62f84014c69522102368f3524c4af7ac42d346adf6e81b9214b517db3d6251f0a45bde62e6c8d4f222102801d1086b8b480a0f3519ab06f6056d9cdacdbaa20cd2b005cd0ff845e3a4e69210333374514e573c1ae770ba9e1fd0817e6bec4c0557f4ca5beb2b69662a9a0fcb353aeffffffff0163ee10000000000017a91457f76bf3ab818811c740929ac7a5e3ef8c7a34b98700000000");
                BtcTransaction realMigrationTx = new BtcTransaction(btcParams, realRawTx);

                activeFederationKeys = List.of(
                    BtcECKey.fromPublicOnly(Hex.decode("023f0283519167f1603ba92b060146baa054712b938a61f35605ba08773142f4da")),
                    BtcECKey.fromPublicOnly(Hex.decode("02afc230c2d355b1a577682b07bc2646041b5d0177af0f98395a46018da699b6da")),
                    BtcECKey.fromPublicOnly(Hex.decode("031174d64db12dc2dcdc8064a53a4981fa60f4ee649a954e01bcae221fc60777a2")),
                    BtcECKey.fromPublicOnly(Hex.decode("0344a3c38cd59afcba3edcebe143e025574594b001700dec41e59409bdbd0f2a09")),
                    BtcECKey.fromPublicOnly(Hex.decode("039a060badbeb24bee49eb2063f616c0f0f0765d4ca646b20a88ce828f259fcdb9"))
                );
                activeFederation = StandardMultiSigFederationBuilder.builder()
                    .withNetworkParameters(btcParams)
                    .withMembersBtcPublicKeys(activeFederationKeys)
                    .build();
                setUpBridgeSupport(iris300Activations, bridgeConstants, activeFederation.getCreationBlockNumber());
                federationStorageProvider.setNewFederation(activeFederation);

                // act
                registerLegacyReleaseTransaction(realMigrationTx, OLD_FEDERATION_MIGRATION_HEIGHT, bridgeConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    realMigrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    realMigrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            @Test
            void registerBtcTransaction_signedByOldFederation_realTx_beforeRSKIP199_mainnet_shouldBeDetectedAsPeginAndRejected() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeMainNetConstants.getInstance();
                NetworkParameters btcParams = bridgeConstants.getBtcParams();

                // data from https://mempool.space/tx/617d41024ccf8589da084c40f62bb7713c95ee057f164fec7547a96e19cdf91f
                byte[] realRawTx = Hex.decode("0100000001401a31829f47ec2bc7f60554b3a7289d222f3bdfbda6061740bf3a1087dfa4f501000000fda50200483045022100e9d9093d16c03ccb651d848652a8db3d07d78fb1fd7a41e157a11f1d13f654fb02207579c581c304810ef418fe8e3da104ee8f7ffb8a86fb3b82b7b319e84cae44fe01483045022100e2b1f72a79fbf1f6e9a00d0c95a5eb8c8f1efcacad81813931b7273924c2020d022022a253ff2e274550edd0ea53faf018d2060310f3bf9d6d304859890093fc151301483045022100f1f3f45c7bebcc5d0e4c39ccf0ad4d29f6a7549eb190aae56cec41f9f6e6307502206dc3f0a0a26e118780a493870118d0409a13c7859530a6fb0d7ea54cc92a660001483045022100ac81d803121d7e345c188e0674d567106561ce1e033583fce2a7c80f936a42c10220524538864d4b31a2ce0d0d396a99698ad3e4590620bfd44852965f7d887c07570147304402203fba5111368598166117dcb10588fe87be02b712a39d33a45acacc41f55fc66d022064fcb975f9c6086ae018a051b5a22b72f6dc4b32378822f26d685c6548b19056014d35015521027319afb15481dbeb3c426bcc37f9a30e7f51ceff586936d85548d9395bcc2344210294c817150f78607566e961b3c71df53a22022a80acbb982f83c0c8baac040adc2102a9c6848e302193179ce6479516c2d97f6967e1365c707e3b9d3e0cb683ccb8222103250c11be0561b1d7ae168b1f59e39cbc1fd1ba3cf4d2140c1a365b2723a2bf93210372cd46831f3b6afd4c044d160b7667e8ebf659d6cb51a825a3104df6ee0638c62103ae72827d25030818c4947a800187b1fbcc33ae751e248ae60094cc989fb880f62103b53899c390573471ba30e5054f78376c5f797fda26dde7a760789f02908cbad22103b65cd7c22e70c0823882c6e71ac2c279ed31cbe29cb4a1c00572ce539c0c45732103ecd8af1e93c57a1b8c7f917bd9980af798adeb0205e9687865673353eb041e8d59aeffffffff01ee1671750000000017a914056d0d9c5b14dd720d9f61fdb3f557c074f95cef8700000000");
                BtcTransaction realMigrationTx = new BtcTransaction(btcParams, realRawTx);

                activeFederationKeys = List.of(
                    BtcECKey.fromPublicOnly(Hex.decode("020ace50bab1230f8002a0bfe619482af74b338cc9e4c956add228df47e6adae1c")),
                    BtcECKey.fromPublicOnly(Hex.decode("025093f439fb8006fd29ab56605ffec9cdc840d16d2361004e1337a2f86d8bd2db")),
                    BtcECKey.fromPublicOnly(Hex.decode("026b472f7d59d201ff1f540f111b6eb329e071c30a9d23e3d2bcd128fe73dc254c")),
                    BtcECKey.fromPublicOnly(Hex.decode("0275d473555de2733c47125f9702b0f870df1d817379f5587f09b6c40ed2c6c949")),
                    BtcECKey.fromPublicOnly(Hex.decode("02a95f095d0ce8cb3b9bf70cc837e3ebe1d107959b1fa3f9b2d8f33446f9c8cbdb")),
                    BtcECKey.fromPublicOnly(Hex.decode("03250c11be0561b1d7ae168b1f59e39cbc1fd1ba3cf4d2140c1a365b2723a2bf93")),
                    BtcECKey.fromPublicOnly(Hex.decode("034851379ec6b8a701bd3eef8a0e2b119abb4bdde7532a3d6bcbff291b0daf3f25")),
                    BtcECKey.fromPublicOnly(Hex.decode("03b58a5da144f5abab2e03e414ad044b732300de52fa25c672a7f7b35888771906")),
                    BtcECKey.fromPublicOnly(Hex.decode("03e05bf6002b62651378b1954820539c36ca405cbb778c225395dd9ebff6780299"))
                );
                activeFederation = P2shErpFederationBuilder.builder()
                    .withNetworkParameters(btcParams)
                    .withErpPublicKeys(bridgeConstants.getFederationConstants().getErpFedPubKeysList())
                    .withErpActivationDelay(bridgeConstants.getFederationConstants().getErpFedActivationDelay())
                    .withMembersBtcPublicKeys(activeFederationKeys)
                    .build();
                setUpBridgeSupport(papyrus200Activations, bridgeConstants, activeFederation.getCreationBlockNumber());
                federationStorageProvider.setNewFederation(activeFederation);

                // act
                registerOldFederationMigrationTxBeforeRSKIP199(realMigrationTx, bridgeConstants);

                // assert
                BtcTransaction refundPegout = getReleaseFromPegoutsWFC(bridgeStorageProvider);
                Coin realValueSent = realMigrationTx.getOutputSum();
                assertLegacyReleaseRejectionWasSettled(
                    bridgeStorageProvider,
                    logs,
                    currentBlock.getNumber(),
                    rskTx.getHash(),
                    refundPegout,
                    realValueSent,
                    papyrus200Activations
                );
                assertReleaseTxWasProcessedWithNoNewUtxo(realMigrationTx);
            }

            @Test
            void registerBtcTransaction_signedByOldFederation_realTx_afterRSKIP199_mainnet_shouldRegisterMigrationTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                // arrange
                bridgeConstants = BridgeMainNetConstants.getInstance();
                NetworkParameters btcParams = bridgeConstants.getBtcParams();

                // data from https://mempool.space/tx/617d41024ccf8589da084c40f62bb7713c95ee057f164fec7547a96e19cdf91f
                byte[] realRawTx = Hex.decode("0100000001401a31829f47ec2bc7f60554b3a7289d222f3bdfbda6061740bf3a1087dfa4f501000000fda50200483045022100e9d9093d16c03ccb651d848652a8db3d07d78fb1fd7a41e157a11f1d13f654fb02207579c581c304810ef418fe8e3da104ee8f7ffb8a86fb3b82b7b319e84cae44fe01483045022100e2b1f72a79fbf1f6e9a00d0c95a5eb8c8f1efcacad81813931b7273924c2020d022022a253ff2e274550edd0ea53faf018d2060310f3bf9d6d304859890093fc151301483045022100f1f3f45c7bebcc5d0e4c39ccf0ad4d29f6a7549eb190aae56cec41f9f6e6307502206dc3f0a0a26e118780a493870118d0409a13c7859530a6fb0d7ea54cc92a660001483045022100ac81d803121d7e345c188e0674d567106561ce1e033583fce2a7c80f936a42c10220524538864d4b31a2ce0d0d396a99698ad3e4590620bfd44852965f7d887c07570147304402203fba5111368598166117dcb10588fe87be02b712a39d33a45acacc41f55fc66d022064fcb975f9c6086ae018a051b5a22b72f6dc4b32378822f26d685c6548b19056014d35015521027319afb15481dbeb3c426bcc37f9a30e7f51ceff586936d85548d9395bcc2344210294c817150f78607566e961b3c71df53a22022a80acbb982f83c0c8baac040adc2102a9c6848e302193179ce6479516c2d97f6967e1365c707e3b9d3e0cb683ccb8222103250c11be0561b1d7ae168b1f59e39cbc1fd1ba3cf4d2140c1a365b2723a2bf93210372cd46831f3b6afd4c044d160b7667e8ebf659d6cb51a825a3104df6ee0638c62103ae72827d25030818c4947a800187b1fbcc33ae751e248ae60094cc989fb880f62103b53899c390573471ba30e5054f78376c5f797fda26dde7a760789f02908cbad22103b65cd7c22e70c0823882c6e71ac2c279ed31cbe29cb4a1c00572ce539c0c45732103ecd8af1e93c57a1b8c7f917bd9980af798adeb0205e9687865673353eb041e8d59aeffffffff01ee1671750000000017a914056d0d9c5b14dd720d9f61fdb3f557c074f95cef8700000000");
                BtcTransaction realMigrationTx = new BtcTransaction(btcParams, realRawTx);

                activeFederationKeys = List.of(
                    BtcECKey.fromPublicOnly(Hex.decode("020ace50bab1230f8002a0bfe619482af74b338cc9e4c956add228df47e6adae1c")),
                    BtcECKey.fromPublicOnly(Hex.decode("025093f439fb8006fd29ab56605ffec9cdc840d16d2361004e1337a2f86d8bd2db")),
                    BtcECKey.fromPublicOnly(Hex.decode("026b472f7d59d201ff1f540f111b6eb329e071c30a9d23e3d2bcd128fe73dc254c")),
                    BtcECKey.fromPublicOnly(Hex.decode("0275d473555de2733c47125f9702b0f870df1d817379f5587f09b6c40ed2c6c949")),
                    BtcECKey.fromPublicOnly(Hex.decode("02a95f095d0ce8cb3b9bf70cc837e3ebe1d107959b1fa3f9b2d8f33446f9c8cbdb")),
                    BtcECKey.fromPublicOnly(Hex.decode("03250c11be0561b1d7ae168b1f59e39cbc1fd1ba3cf4d2140c1a365b2723a2bf93")),
                    BtcECKey.fromPublicOnly(Hex.decode("034851379ec6b8a701bd3eef8a0e2b119abb4bdde7532a3d6bcbff291b0daf3f25")),
                    BtcECKey.fromPublicOnly(Hex.decode("03b58a5da144f5abab2e03e414ad044b732300de52fa25c672a7f7b35888771906")),
                    BtcECKey.fromPublicOnly(Hex.decode("03e05bf6002b62651378b1954820539c36ca405cbb778c225395dd9ebff6780299"))
                );
                activeFederation = P2shErpFederationBuilder.builder()
                    .withNetworkParameters(btcParams)
                    .withErpPublicKeys(bridgeConstants.getFederationConstants().getErpFedPubKeysList())
                    .withErpActivationDelay(bridgeConstants.getFederationConstants().getErpFedActivationDelay())
                    .withMembersBtcPublicKeys(activeFederationKeys)
                    .build();
                setUpBridgeSupport(iris300Activations, bridgeConstants, activeFederation.getCreationBlockNumber());
                federationStorageProvider.setNewFederation(activeFederation);

                // act
                registerLegacyReleaseTransaction(realMigrationTx, OLD_FEDERATION_MIGRATION_HEIGHT, bridgeConstants);

                // assert
                List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                    realMigrationTx,
                    activeFederation,
                    UTXO_HEIGHT_BEFORE_CARDAMOM
                );
                assertMigrationTxWasProcessed(
                    realMigrationTx,
                    ONE_MIGRATION_UTXO,
                    expectedUtxosRegistered
                );
            }

            // Before RSKIP199, BridgeStorageProvider.getBtcBestBlockHashByHeight always returns empty,
            // so the height-index shortcut buildPMTAndRecreateChainForTransactionRegistration relies on
            // doesn't work; block lookup falls back to walking real prevBlockHash links from the chain
            // head, so a genuinely linked mini-chain has to be built instead.
            private void registerOldFederationMigrationTxBeforeRSKIP199(BtcTransaction migrationTx, BridgeConstants bridgeConstants) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
                networkParameters = bridgeConstants.getBtcParams();
                PartialMerkleTree pmt = createValidPmtForTransactions(List.of(migrationTx), networkParameters);
                Sha256Hash merkleRoot = pmt.getTxnHashAndMerkleRoot(new ArrayList<>());

                co.rsk.bitcoinj.core.BtcBlock targetBlockHeader = new co.rsk.bitcoinj.core.BtcBlock(
                    networkParameters, 1, BTC_BLOCK_HASH, merkleRoot, 1, 1, 1, new ArrayList<>()
                );
                StoredBlock targetBlock = new StoredBlock(targetBlockHeader, BigInteger.ONE, OLD_FEDERATION_MIGRATION_HEIGHT);
                btcBlockStore.put(targetBlock);

                StoredBlock previousBlock = targetBlock;
                int confirmations = bridgeConstants.getBtc2RskMinimumAcceptableConfirmations();
                for (int i = 1; i <= confirmations; i++) {
                    co.rsk.bitcoinj.core.BtcBlock header = new co.rsk.bitcoinj.core.BtcBlock(
                        networkParameters, 1, previousBlock.getHeader().getHash(), Sha256Hash.of(new byte[]{(byte) i}), 1, 1, 1, new ArrayList<>()
                    );
                    StoredBlock block = new StoredBlock(header, BigInteger.ONE, OLD_FEDERATION_MIGRATION_HEIGHT + i);
                    btcBlockStore.put(block);
                    previousBlock = block;
                }
                btcBlockStore.setChainHead(previousBlock);

                bridgeSupport.registerBtcTransaction(
                    rskTx,
                    migrationTx.bitcoinSerialize(),
                    OLD_FEDERATION_MIGRATION_HEIGHT,
                    pmt.bitcoinSerialize()
                );
                bridgeSupport.save();
            }

            private void assertMigrationTxWasProcessed(
                BtcTransaction migrationTx,
                int expectedUtxosCount,
                List<UTXO> expectedUtxosRegistered
            ) throws IOException {
                assertReleaseTxWasProcessed(migrationTx);
                List<UTXO> activeFederationUtxos = federationSupport.getActiveFederationBtcUTXOs();
                assertEquals(expectedUtxosCount, activeFederationUtxos.size());
                assertUtxosAreEqual(expectedUtxosRegistered, activeFederationUtxos);
                assertNoUtxoWasAddedInRetiringFed();
            }

            private void assertLogUtxosRegisteredForMigration(BtcTransaction migrationTx) {
                // every migration output is sent to the active federation
                List<TransactionOutput> migrationOutputs = migrationTx.getOutputs();
                List<Coin> outputValuesInSatoshis = migrationOutputs.stream().map(TransactionOutput::getValue).toList();
                List<Long> outputsIndexes = migrationOutputs.stream().map(output -> (long) output.getIndex()).toList();
                assertLogUtxosRegistered(
                    logs,
                    migrationTx.getHash(),
                    outputValuesInSatoshis,
                    outputsIndexes,
                    activeFederation.getAddress()
                );
            }

            private BtcTransaction getMigrationTxWithFlyoverUtxo(ActivationConfig.ForBlock activations) {
                Keccak256 flyoverDerivationHash = PegUtils.getFlyoverDerivationHash(
                    derivationArgumentsHash,
                    userRefundBtcAddress,
                    lpBtcAddress,
                    lbcAddress,
                    activations
                );
                Script retiringFederationFlyoverRedeemScript = PegUtils.getFlyoverFederationRedeemScript(
                    flyoverDerivationHash,
                    retiringFederation.getRedeemScript()
                );

                // the flyover base script has to replace the standard one before signing, so this tx
                // cannot be signed by the builder
                BtcTransaction migrationTx = MigrationTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withRetiringFederation(retiringFederation)
                    .withActiveFederation(activeFederation)
                    .withPrevTx(createPrevTxToRetiringFed(FIRST_PREV_TX_INDEX))
                    .withOutput(Coin.COIN)
                    .build();

                addSpendingFederationBaseScript(
                    migrationTx,
                    FIRST_INPUT_INDEX,
                    retiringFederationFlyoverRedeemScript,
                    retiringFederation.getFormatVersion()
                );
                signInputs(retiringFederation, retiringFederationKeys, migrationTx);

                return migrationTx;
            }

            private BtcTransaction getMigrationTxWithManyOutputsAndInputs() {
                MigrationTransactionBuilder migrationTxBuilder = MigrationTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withRetiringFederation(retiringFederation)
                    .withActiveFederation(activeFederation)
                    .withSignatures(retiringFederationKeys);
                addManyMigrationInputs(migrationTxBuilder);
                addManyMigrationOutputs(migrationTxBuilder);
                return migrationTxBuilder.build();
            }

            private BtcTransaction getMigrationTxWithManyInputsAndOutputsWithFlyoverUtxo(ActivationConfig.ForBlock activations) {
                Keccak256 flyoverDerivationHash = PegUtils.getFlyoverDerivationHash(
                    derivationArgumentsHash,
                    userRefundBtcAddress,
                    lpBtcAddress,
                    lbcAddress,
                    activations
                );
                Script retiringFederationFlyoverRedeemScript = PegUtils.getFlyoverFederationRedeemScript(
                    flyoverDerivationHash,
                    retiringFederation.getRedeemScript()
                );

                // the flyover utxo is spent by the first input, and its base script has to replace the
                // standard one before signing, so this tx cannot be signed by the builder
                MigrationTransactionBuilder migrationTxBuilder = MigrationTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withRetiringFederation(retiringFederation)
                    .withActiveFederation(activeFederation)
                    .withPrevTx(createPrevTxToRetiringFed(FIRST_PREV_TX_INDEX));
                addManyMigrationInputs(migrationTxBuilder);
                addManyMigrationOutputs(migrationTxBuilder);
                BtcTransaction migrationTx = migrationTxBuilder.build();

                addSpendingFederationBaseScript(
                    migrationTx,
                    FIRST_INPUT_INDEX,
                    retiringFederationFlyoverRedeemScript,
                    retiringFederation.getFormatVersion()
                );
                signInputs(retiringFederation, retiringFederationKeys, migrationTx);

                return migrationTx;
            }

            private BtcTransaction getMigrationTxWithManyOutputsAndOneInput() {
                MigrationTransactionBuilder migrationTxBuilder = MigrationTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withRetiringFederation(retiringFederation)
                    .withActiveFederation(activeFederation)
                    .withPrevTx(createPrevTxToRetiringFed(FIRST_PREV_TX_INDEX))
                    .withSignatures(retiringFederationKeys);
                addManyMigrationOutputs(migrationTxBuilder);
                return migrationTxBuilder.build();
            }

            private void addManyMigrationOutputs(MigrationTransactionBuilder migrationTxBuilder) {
                Coin minimumPegoutTxValue = bridgeMainnetConstants.getMinimumPegoutTxValue();
                Coin quarterMinimumPegoutTxValue = minimumPegoutTxValue.div(4);
                for (int i = 0; i < 10; i++) {
                    migrationTxBuilder.withOutput(quarterMinimumPegoutTxValue.add(Coin.CENT));
                }

                for (int i = 0; i < 10; i++) {
                    migrationTxBuilder.withOutput(quarterMinimumPegoutTxValue.multiply(2).add(Coin.CENT));
                }

                for (int i = 0; i < 10; i++) {
                    migrationTxBuilder.withOutput(minimumPegoutTxValue.add(Coin.CENT));
                }

                for (int i = 0; i < 10; i++) {
                    migrationTxBuilder.withOutput(minimumPegoutTxValue.add(Coin.COIN));
                }
            }

            private void addManyMigrationInputs(MigrationTransactionBuilder migrationTxBuilder) {
                for (int i = 0; i < MANY_MIGRATION_INPUTS; i++) {
                    migrationTxBuilder.withPrevTx(createPrevTxToRetiringFed(FIRST_PREV_TX_INDEX + 1 + i));
                }
            }

            private BtcTransaction createPrevTxToRetiringFed(int prevTxIndex) {
                BtcTransaction prevTx = new BtcTransaction(btcMainnetParams);
                prevTx.addInput(
                    BitcoinTestUtils.createHash(prevTxIndex),
                    FIRST_OUTPUT_INDEX,
                    new Script(new byte[]{})
                );
                prevTx.addOutput(Coin.COIN, retiringFederation.getAddress());

                return prevTx;
            }

            private BtcTransaction getMigrationTxWithOneOutputAndManyInputs() {
                Coin minimumPegoutTxValue = bridgeMainnetConstants.getMinimumPegoutTxValue();
                MigrationTransactionBuilder migrationTxBuilder = MigrationTransactionBuilder.builder()
                    .withNetworkParameters(btcMainnetParams)
                    .withRetiringFederation(retiringFederation)
                    .withActiveFederation(activeFederation)
                    .withOutput(minimumPegoutTxValue)
                    .withSignatures(retiringFederationKeys);
                addManyMigrationInputs(migrationTxBuilder);
                return migrationTxBuilder.build();
            }
        }

        // For releases spent by legacy federations, which have no witness, so the block header commits to their hash.
        // Releases spent by segwit federations go through registerReleaseTransaction, proven through the coinbase witness root.
        private void registerLegacyReleaseTransaction(BtcTransaction releaseTx, int height, BridgeConstants bridgeConstants) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            PartialMerkleTree pmtWithTransactions = buildPMTAndRecreateChainForTransactionRegistration(
                bridgeStorageProvider,
                bridgeConstants,
                height,
                releaseTx,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                rskTx,
                releaseTx.bitcoinSerialize(),
                height,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeSupport.save();
        }

        private void registerReleaseTransaction(BtcTransaction releaseTx, int height) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            PartialMerkleTree pmtWithWitness = buildPMTAndRecreateChainForSegwitTransactionRegistration(
                bridgeStorageProvider,
                bridgeMainnetConstants,
                height,
                releaseTx,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                rskTx,
                releaseTx.bitcoinSerialize(),
                height,
                pmtWithWitness.bitcoinSerialize()
            );
            bridgeSupport.save();
        }

        private void registerPegoutTxInFederationsPendingBtcUtxos(BtcTransaction releaseTx) {
            // after RSKIP643 the bridge saves the release outputs sent to the live federations instead of the pegout tx sighash.
            // these releases only send outputs to the active federation
            List<UTXO> utxosSentToActiveFederation = buildExpectedUtxosRegistered(
                releaseTx,
                activeFederation,
                FEDERATIONS_PENDING_UTXO_HEIGHT
            );
            federationSupport.storeFederationsPendingBtcUTXOs(releaseTx.getHash(), utxosSentToActiveFederation);
        }

        private void registerPegoutTxSigHash(BtcTransaction pegout) {
            Sha256Hash sigHash = getSigHashForPegoutIndex(pegout)
                .orElseThrow(() -> new IllegalStateException("Could not compute sig hash for pegout"));
            bridgeStorageProvider.setPegoutTxSigHash(sigHash);
            bridgeStorageProvider.save();
        }

        private void assertReleaseTxWasProcessedWithNoNewUtxo(BtcTransaction releaseTx) throws IOException {
            assertReleaseTxWasProcessed(releaseTx);
            assertNoUtxoWasAddedInActiveFed();
            assertNoUtxoWasAddedInRetiringFed();
        }

        private void assertReleaseTxWasNotProcessed(BtcTransaction releaseTx) throws IOException {
            assertTrue(bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(releaseTx.getHash(false)).isEmpty());
            assertNoUtxoWasAddedInActiveFed();
            assertNoUtxoWasAddedInRetiringFed();
        }

        private void assertReleaseTxWasProcessed(BtcTransaction releaseTransaction) throws IOException {
            assertTransactionWasProcessed(bridgeStorageProvider, releaseTransaction.getHash(false), (int) currentBlock.getNumber());
        }

        private void assertOneUtxoAddedInActiveFed() {
            assertEquals(1, federationSupport.getActiveFederationBtcUTXOs().size());
        }

        private void assertNoUtxoWasAddedInActiveFed() {
            assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
        }

        private void assertNoUtxoWasAddedInRetiringFed() {
            assertTrue(federationStorageProvider.getOldFederationBtcUTXOs().isEmpty());
        }

        private void addManyInputs(PegoutTransactionBuilder pegoutTxBuilder) {
            for (int i = 0; i < 50; i++) {
                pegoutTxBuilder.withInput(BitcoinTestUtils.createHash(i + 1), FIRST_OUTPUT_INDEX, Coin.COIN);
            }
        }

        private BtcTransaction getReleaseTxWithOneInputAndOutputWithoutChange(Federation spendingFederation, List<BtcECKey> spendingFederationKeys, Address receiverAddress) {
            return PegoutTransactionBuilder.builder()
                .withNetworkParameters(btcMainnetParams)
                .withActiveFederation(spendingFederation)
                .withInput(BTC_TX_HASH, FIRST_OUTPUT_INDEX, Coin.COIN)
                .withOutput(Coin.COIN, receiverAddress)
                .withoutChange()
                .withSignatures(spendingFederationKeys)
                .build();
        }
    }

    @Nested
    class ReleaseWithFederationsPendingBtcUTXOs {
        private static final long ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER = 1L;
        // the active federation must be active for the pegout to be created
        private static final long PEGOUT_CREATION_BLOCK_NUMBER = ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER
            + federationMainnetConstants.getFederationActivationAge(allActivations);
        private static final long PEGOUT_REGISTRATION_BLOCK_NUMBER = PEGOUT_CREATION_BLOCK_NUMBER + 1;
        // the new federation is elected after the pegout was created
        private static final long NEW_ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER = PEGOUT_CREATION_BLOCK_NUMBER + 1;
        // once the new federation is active, the federation that created the pegout is the retiring one
        private static final long PEGOUT_REGISTRATION_WHILE_RETIRING_BLOCK_NUMBER = NEW_ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER
            + federationMainnetConstants.getFederationActivationAge(allActivations);
        // once the migration period ends, the federation that created the pegout is retired
        private static final long PEGOUT_REGISTRATION_AFTER_RETIRED_BLOCK_NUMBER = PEGOUT_REGISTRATION_WHILE_RETIRING_BLOCK_NUMBER
            + federationMainnetConstants.getFundsMigrationAgeSinceActivationEnd(allActivations);
        // the migration starts once the active federation has been active for the funds migration age
        private static final long MIGRATION_CREATION_BLOCK_NUMBER = PEGOUT_CREATION_BLOCK_NUMBER
            + federationMainnetConstants.getFundsMigrationAgeSinceActivationBegin() + 1;
        private static final long MIGRATION_REGISTRATION_BLOCK_NUMBER = MIGRATION_CREATION_BLOCK_NUMBER + 1;
        private static final int FIXED_VALUE_MIGRATION_OUTPUTS = 3;
        private static final Coin FIXED_VALUE_MIGRATION_RETIRING_FEDERATION_BALANCE = bridgeMainnetConstants.getMigrationValueForMultipleOutputs()
            .multiply(FIXED_VALUE_MIGRATION_OUTPUTS);
        private static final int MAX_OUTPUTS_PER_MIGRATION_TRANSACTION = bridgeMainnetConstants.getMaxOutputsPerMigrationTransaction();
        private static final Coin EVENLY_DISTRIBUTED_MIGRATION_RETIRING_FEDERATION_BALANCE = bridgeMainnetConstants.getMigrationValueForMultipleOutputs()
            .multiply(MAX_OUTPUTS_PER_MIGRATION_TRANSACTION);
        private static final int MAXIMUM_MIGRATION_INPUTS = bridgeMainnetConstants.getMaxInputsPerMigrationTransaction(allActivations);
        private static final Coin EVENLY_DISTRIBUTED_MIGRATION_RETIRING_FEDERATION_UTXO_VALUE = EVENLY_DISTRIBUTED_MIGRATION_RETIRING_FEDERATION_BALANCE
            .divide(MAXIMUM_MIGRATION_INPUTS)
            .add(Coin.SATOSHI);

        private static final Coin INPUT_VALUE = Coin.COIN;
        private static final Coin CHANGE_VALUE = Coin.COIN.div(4);
        // the pegout recipients pay the fees, so the change is the input value minus the requested value
        private static final Coin PEGOUT_REQUEST_VALUE = INPUT_VALUE.subtract(CHANGE_VALUE);
        private static final Keccak256 PEGOUT_REQUEST_RSK_TX_HASH = RskTestUtils.createHash(2);
        // the pegout change output is added last, after the user output
        private static final long OUTPUT_INDEX_FOR_PEGOUT_CHANGE = 1L;

        private static final List<BtcECKey> segwitActiveFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "active");
        private static final Federation segwitActiveFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(segwitActiveFederationKeys)
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER)
            .build();
        private static final List<BtcECKey> retiringFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "retiring");
        private static final Federation retiringFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(retiringFederationKeys)
            .withCreationBlockNumber(0L)
            .build();
        private static final Federation newActiveFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(BitcoinTestUtils.getBtcEcKeys(20, "newActive"))
            .withCreationBlockNumber(NEW_ACTIVE_FEDERATION_CREATION_BLOCK_NUMBER)
            .build();
        private static final Transaction updateCollectionsTransaction = buildUpdateCollectionsTransaction();

        private BtcBlockStoreWithCache.Factory btcBlockStoreFactory;
        private Block rskExecutionBlock;

        @BeforeEach
        void setUp() {
            repository = createRepository();
            logs = new ArrayList<>();

            StorageAccessor bridgeStorageAccessor = new InMemoryStorage();
            federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
            federationStorageProvider.setNewFederation(segwitActiveFederation);
            feePerKbSupport = new FeePerKbSupportImpl(
                bridgeMainnetConstants.getFeePerKbConstants(),
                new FeePerKbStorageProviderImpl(bridgeStorageAccessor)
            );

            bridgeStorageProvider = new BridgeStorageProvider(repository, btcMainnetParams, allActivations);

            btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(btcMainnetParams, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, bridgeMainnetConstants, bridgeStorageProvider, allActivations);
        }

        @Test
        void registerBtcTransaction_withPegoutWithChangeCreatedForVetiver_shouldRegisterChangeInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            // before RSKIP643 the pegout sighash is saved in the pegout index instead of its change as federations pending utxos
            BtcTransaction pegout = createPegoutForVetiverFromActiveFedPayingToUser(PEGOUT_REQUEST_VALUE);
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(pegout.getHash()));
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX
            );

            // assert
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX
            );
            assertUtxosAreEqual(expectedUtxosRegistered, federationSupport.getActiveFederationBtcUTXOs());
            assertReleaseWasRegistered(
                bridgeStorageProvider,
                federationSupport,
                logs,
                (int) rskExecutionBlock.getNumber(),
                pegout,
                List.of(CHANGE_VALUE),
                List.of(OUTPUT_INDEX_FOR_PEGOUT_CHANGE),
                segwitActiveFederation.getAddress()
            );
        }

        @Test
        void registerBtcTransaction_withPegoutWithChangeCreatedForCardamom_shouldRegisterChangeInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction pegout = createPegoutFromActiveFedPayingToUser(PEGOUT_REQUEST_VALUE);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );
            assertUtxosAreEqual(expectedUtxosRegistered, federationSupport.getActiveFederationBtcUTXOs());
            assertReleaseWasRegistered(
                bridgeStorageProvider,
                federationSupport,
                logs,
                (int) rskExecutionBlock.getNumber(),
                pegout,
                List.of(CHANGE_VALUE),
                List.of(OUTPUT_INDEX_FOR_PEGOUT_CHANGE),
                segwitActiveFederation.getAddress()
            );
        }

        @Test
        void registerBtcTransaction_withPegoutWithoutChangeCreatedForCardamom_shouldNotRegister() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            // with no output sent to the live federations, no federations pending utxos are saved
            // requesting the whole input value leaves no change
            BtcTransaction pegout = createPegoutFromActiveFedPayingToUser(INPUT_VALUE);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
            assertTrue(bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(pegout.getHash()).isEmpty());
            assertEventWasNotEmitted(logs, BridgeEvents.UTXOS_REGISTERED.getEvent());
            assertNotPendingUtxos(pegout);
        }

        @Test
        void registerBtcTransaction_withPegoutWithoutChangeCreatedForVetiver_shouldMarkAsProcessedWithoutRegisteringUtxos() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            // before RSKIP643 the pegout sighash is saved in the pegout index, even when the pegout has no change
            // requesting the whole input value leaves no change
            BtcTransaction pegout = createPegoutForVetiverFromActiveFedPayingToUser(INPUT_VALUE);
            assertNotPendingUtxos(pegout);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX
            );

            // assert
            assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
            assertTransactionWasProcessed(
                bridgeStorageProvider,
                pegout.getHash(),
                (int) rskExecutionBlock.getNumber()
            );
            assertEventWasNotEmitted(logs, BridgeEvents.UTXOS_REGISTERED.getEvent());
        }

        @Test
        void registerBtcTransaction_withPegoutToActiveFed_afterChangingToRetiringFed_shouldRegisterChangeInRetiringFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction pegout = createPegoutFromActiveFedPayingToUser(PEGOUT_REQUEST_VALUE);
            federationStorageProvider.setOldFederation(segwitActiveFederation);
            federationStorageProvider.setNewFederation(newActiveFederation);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_WHILE_RETIRING_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );
            assertUtxosAreEqual(expectedUtxosRegistered, federationSupport.getRetiringFederationBtcUTXOs());
            assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
            assertReleaseWasRegistered(
                bridgeStorageProvider,
                federationSupport,
                logs,
                (int) rskExecutionBlock.getNumber(),
                pegout,
                List.of(CHANGE_VALUE),
                List.of(OUTPUT_INDEX_FOR_PEGOUT_CHANGE),
                segwitActiveFederation.getAddress()
            );
        }

        @Test
        void registerBtcTransaction_withPegoutToActiveFed_afterChangingToRetiredFed_shouldMarkAsProcessedWithoutRegisteringChange() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction pegout = createPegoutFromActiveFedPayingToUser(PEGOUT_REQUEST_VALUE);
            // the federation that created the pegout is no longer a live federation, so its change matches no live federation script
            federationStorageProvider.setNewFederation(newActiveFederation);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_AFTER_RETIRED_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                pegout,
                segwitActiveFederation,
                segwitActiveFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            assertTrue(federationSupport.getActiveFederationBtcUTXOs().isEmpty());
            assertTrue(federationSupport.getRetiringFederation().isEmpty());
            assertTransactionWasProcessed(
                bridgeStorageProvider,
                pegout.getHash(),
                (int) rskExecutionBlock.getNumber()
            );
            assertNotPendingUtxos(pegout);
            assertEventWasNotEmitted(logs, BridgeEvents.UTXOS_REGISTERED.getEvent());
        }

        @Test
        void registerBtcTransaction_withPegoutAlreadyRegisteredThroughRegisterPegoutTransaction_shouldNotRegisterAgain() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction pegout = createPegoutFromActiveFedPayingToUser(PEGOUT_REQUEST_VALUE);
            setUpBridgeAndFederationSupport(PEGOUT_REGISTRATION_BLOCK_NUMBER);
            signInputs(
                segwitActiveFederation,
                segwitActiveFederationKeys,
                pegout
            );
            PartialMerkleTree pmtWithWitness = buildPMTAndRecreateChainForSegwitTransactionRegistration(
                bridgeStorageProvider,
                bridgeMainnetConstants,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS,
                pegout,
                btcBlockStore
            );
            // the chain was recreated from the txid pmt, so the same pmt proves the txid for registerPegoutTransaction
            PartialMerkleTree pmtWithTxId = createValidPmtForTransactionsHashes(List.of(pegout.getHash()), btcMainnetParams);
            bridgeSupport.registerPegoutTransaction(
                pegout.getHash(),
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS,
                pmtWithTxId.bitcoinSerialize()
            );
            bridgeSupport.save();

            List<UTXO> activeFederationUtxosAfterFirstRegistration = List.copyOf(federationSupport.getActiveFederationBtcUTXOs());
            List<LogInfo> logsAfterFirstRegistration = List.copyOf(logs);
            byte[] repositoryRootAfterFirstRegistration = repository.getRoot();

            // act
            long nextExecutionBlockNumber = PEGOUT_REGISTRATION_BLOCK_NUMBER + 1;
            setUpBridgeAndFederationSupport(nextExecutionBlockNumber);
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegout.bitcoinSerialize(),
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS,
                pmtWithWitness.bitcoinSerialize()
            );
            bridgeSupport.save();

            // assert
            assertUtxosAreEqual(activeFederationUtxosAfterFirstRegistration, federationSupport.getActiveFederationBtcUTXOs());
            assertNotPendingUtxos(pegout);
            assertEquals(logsAfterFirstRegistration, logs);
            assertArrayEquals(repositoryRootAfterFirstRegistration, repository.getRoot());
        }

        @Test
        void registerBtcTransaction_withMigrationWithOneOutputCreatedForVetiver_shouldRegisterMigratedUtxosInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            // before RSKIP643 the migration sighash is saved in the pegout index instead of its outputs as federations pending utxos
            BtcTransaction migrationTransaction = createMigrationForVetiverFromRetiringFedToActiveFed();
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(migrationTransaction.getHash()));
            setUpBridgeAndFederationSupport(MIGRATION_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                migrationTransaction,
                retiringFederation,
                retiringFederationKeys,
                HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX
            );

            // assert
            assertEquals(1, migrationTransaction.getOutputs().size());
            assertMigrationWasRegisteredInActiveFed(
                migrationTransaction,
                List.of(0L),
                HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX
            );
        }

        @Test
        void registerBtcTransaction_withMigrationWithOneOutputCreatedForCardamom_shouldRegisterMigratedUtxosInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction migrationTransaction = createMigrationFromRetiringFedToActiveFed(INPUT_VALUE);
            setUpBridgeAndFederationSupport(MIGRATION_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                migrationTransaction,
                retiringFederation,
                retiringFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            assertEquals(1, migrationTransaction.getOutputs().size());
            assertMigrationWasRegisteredInActiveFed(
                migrationTransaction,
                List.of(0L),
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );
        }

        @Test
        void registerBtcTransaction_withMigrationWithFixedValueOutputs_shouldRegisterMigratedUtxosInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction migrationTransaction = createMigrationFromRetiringFedToActiveFed(FIXED_VALUE_MIGRATION_RETIRING_FEDERATION_BALANCE);
            setUpBridgeAndFederationSupport(MIGRATION_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                migrationTransaction,
                retiringFederation,
                retiringFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            assertEquals(FIXED_VALUE_MIGRATION_OUTPUTS, migrationTransaction.getOutputs().size());
            assertMigrationWasRegisteredInActiveFed(
                migrationTransaction,
                List.of(0L, 1L, 2L),
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );
        }

        @Test
        void registerBtcTransaction_withMigrationWithEvenlyDistributedOutputs_withMaximumInputAndOutputs_shouldRegisterMigratedUtxosInActiveFed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            BtcTransaction migrationTransaction = createMigrationWithMaximumInputsFromRetiringFedToActiveFed(
            );
            setUpBridgeAndFederationSupport(MIGRATION_REGISTRATION_BLOCK_NUMBER);

            // act
            signAndRegisterReleaseTransaction(
                migrationTransaction,
                retiringFederation,
                retiringFederationKeys,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );

            // assert
            assertEquals(MAXIMUM_MIGRATION_INPUTS, migrationTransaction.getInputs().size());
            assertEquals(MAX_OUTPUTS_PER_MIGRATION_TRANSACTION, migrationTransaction.getOutputs().size());
            List<Long> expectedOutputIndexes = LongStream.range(0, MAX_OUTPUTS_PER_MIGRATION_TRANSACTION)
                .boxed()
                .toList();
            assertMigrationWasRegisteredInActiveFed(
                migrationTransaction,
                expectedOutputIndexes,
                HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS
            );
        }

        private void setUpBridgeAndFederationSupport(long executionBlockNumber) {
            setUpBridgeAndFederationSupportWithActivations(executionBlockNumber, allActivations);
        }

        private void setUpBridgeAndFederationSupportWithActivations(long executionBlockNumber, ForBlock activations) {
            rskExecutionBlock = createRskBlock(executionBlockNumber);

            federationSupport = FederationSupportBuilder.builder()
                .withFederationConstants(federationMainnetConstants)
                .withFederationStorageProvider(federationStorageProvider)
                .withRskExecutionBlock(rskExecutionBlock)
                .withActivations(activations)
                .build();

            bridgeSupport = BridgeSupportBuilder.builder()
                .withActivations(activations)
                .withExecutionBlock(rskExecutionBlock)
                .withBridgeConstants(bridgeMainnetConstants)
                .withProvider(bridgeStorageProvider)
                .withRepository(repository)
                .withEventLogger(new BridgeEventLoggerImpl(bridgeMainnetConstants, activations, logs))
                .withBtcBlockStoreFactory(btcBlockStoreFactory)
                .withBtcLockSenderProvider(btcLockSenderProvider)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(feePerKbSupport)
                .build();
        }

        private BtcTransaction createPegoutFromActiveFedPayingToUser(Coin pegoutRequestValue) throws IOException {
            return createPegoutWithActivationsFromActiveFedPayingToUser(allActivations, pegoutRequestValue);
        }

        private BtcTransaction createPegoutForVetiverFromActiveFedPayingToUser(Coin pegoutRequestValue) throws IOException {
            return createPegoutWithActivationsFromActiveFedPayingToUser(vetiver900Activations, pegoutRequestValue);
        }

        private BtcTransaction createPegoutWithActivationsFromActiveFedPayingToUser(ForBlock activations, Coin pegoutRequestValue) throws IOException {
            setUpBridgeAndFederationSupportWithActivations(PEGOUT_CREATION_BLOCK_NUMBER, activations);
            UTXO activeFederationUtxo = UTXOBuilder.builder()
                .withTransactionHash(BitcoinTestUtils.createHash(1))
                .withValue(INPUT_VALUE)
                .withScriptPubKey(segwitActiveFederation.getP2SHScript())
                .build();
            federationStorageProvider.getNewFederationBtcUTXOs(btcMainnetParams, activations).add(activeFederationUtxo);

            bridgeStorageProvider.getReleaseRequestQueue().add(
                userAddress,
                pegoutRequestValue,
                PEGOUT_REQUEST_RSK_TX_HASH
            );

            // settles the release request, storing the pegout change as federations pending utxos after RSKIP643,
            // or the pegout sighash in the pegout index before it
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            return getReleaseFromPegoutsWFC(bridgeStorageProvider);
        }

        private BtcTransaction createMigrationFromRetiringFedToActiveFed(Coin retiringFederationBalance) throws IOException {
            UTXO retiringFederationUtxo = UTXOBuilder.builder()
                .withTransactionHash(BitcoinTestUtils.createHash(3))
                .withValue(retiringFederationBalance)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .build();
            return createMigrationWithActivationsSpendingRetiringFedUtxos(allActivations, List.of(retiringFederationUtxo));
        }

        private BtcTransaction createMigrationForVetiverFromRetiringFedToActiveFed() throws IOException {
            UTXO retiringFederationUtxo = UTXOBuilder.builder()
                .withTransactionHash(BitcoinTestUtils.createHash(3))
                .withValue(INPUT_VALUE)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .build();
            return createMigrationWithActivationsSpendingRetiringFedUtxos(vetiver900Activations, List.of(retiringFederationUtxo));
        }

        private BtcTransaction createMigrationWithMaximumInputsFromRetiringFedToActiveFed() throws IOException {
            List<UTXO> retiringFederationUtxos = UTXOBuilder.builder()
                .withValue(EVENLY_DISTRIBUTED_MIGRATION_RETIRING_FEDERATION_UTXO_VALUE)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(MAXIMUM_MIGRATION_INPUTS, i -> BitcoinTestUtils.createHash(i + 1));
            return createMigrationWithActivationsSpendingRetiringFedUtxos(allActivations, retiringFederationUtxos);
        }

        private BtcTransaction createMigrationWithActivationsSpendingRetiringFedUtxos(ForBlock activations, List<UTXO> retiringFederationUtxos) throws IOException {
            setUpBridgeAndFederationSupportWithActivations(MIGRATION_CREATION_BLOCK_NUMBER, activations);
            federationStorageProvider.setOldFederation(retiringFederation);
            federationStorageProvider.getOldFederationBtcUTXOs().addAll(retiringFederationUtxos);

            // with the migration ongoing, migrates the retiring federation funds, storing the migrated outputs as federations pending utxos
            // after RSKIP643, or the migration sighash in the pegout index before it
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            return getReleaseFromPegoutsWFC(bridgeStorageProvider);
        }

        private void assertMigrationWasRegisteredInActiveFed(
            BtcTransaction migrationTransaction,
            List<Long> expectedOutputIndexes,
            int btcBlockWithReleaseHeight
        ) throws IOException {
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                migrationTransaction,
                segwitActiveFederation,
                btcBlockWithReleaseHeight
            );
            assertUtxosAreEqual(expectedUtxosRegistered, federationSupport.getActiveFederationBtcUTXOs());
            List<Coin> migratedValues = migrationTransaction.getOutputs().stream()
                .map(TransactionOutput::getValue)
                .toList();
            assertReleaseWasRegistered(
                bridgeStorageProvider,
                federationSupport,
                logs,
                (int) rskExecutionBlock.getNumber(),
                migrationTransaction,
                migratedValues,
                expectedOutputIndexes,
                segwitActiveFederation.getAddress()
            );
        }

        private void signAndRegisterReleaseTransaction(
            BtcTransaction releaseTransaction,
            Federation signingFederation,
            List<BtcECKey> signingFederationKeys,
            int btcBlockWithReleaseHeight
        ) throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            signInputs(
                signingFederation,
                signingFederationKeys,
                releaseTransaction
            );
            PartialMerkleTree pmtWithWitness = buildPMTAndRecreateChainForSegwitTransactionRegistration(
                bridgeStorageProvider,
                bridgeMainnetConstants,
                btcBlockWithReleaseHeight,
                releaseTransaction,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                rskTx,
                releaseTransaction.bitcoinSerialize(),
                btcBlockWithReleaseHeight,
                pmtWithWitness.bitcoinSerialize()
            );
            bridgeSupport.save();
        }
    }
}
