package co.rsk.peg;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.RskTestUtils.createRskBlock;
import static co.rsk.peg.BridgeEventsTestUtils.*;
import static co.rsk.peg.BridgeStorageIndexKey.*;
import static co.rsk.peg.BridgeSupportTestUtil.*;
import static co.rsk.peg.BridgeUtils.simulatePegoutTxSize;
import static co.rsk.peg.PegUtils.getFlyoverFederationOutputScript;
import static co.rsk.peg.PegUtils.getFlyoverFederationRedeemScript;
import static co.rsk.peg.bitcoin.BitcoinTestAssertions.assertUtxosAreEqual;
import static co.rsk.peg.bitcoin.BitcoinUtils.BTC_TX_VERSION_2;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.*;
import static co.rsk.peg.bitcoin.BitcoinUtils.*;
import static co.rsk.peg.federation.FederationStorageIndexKey.NEW_FEDERATION_BTC_UTXOS_KEY;
import static co.rsk.peg.federation.FederationTestUtils.signInputs;
import static co.rsk.peg.pegin.RejectedPeginReason.INVALID_AMOUNT;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.script.*;
import co.rsk.bitcoinj.store.BlockStoreException;
import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.bitcoin.*;
import co.rsk.peg.btcLockSender.*;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.constants.BridgeTestNetConstants;
import co.rsk.peg.federation.*;
import co.rsk.peg.federation.constants.FederationConstants;
import co.rsk.peg.feeperkb.FeePerKbStorageProviderImpl;
import co.rsk.peg.feeperkb.FeePerKbSupport;
import co.rsk.peg.feeperkb.FeePerKbSupportImpl;
import co.rsk.peg.pegininstructions.PeginInstructions;
import co.rsk.peg.pegininstructions.PeginInstructionsException;
import co.rsk.peg.pegininstructions.PeginInstructionsProvider;
import co.rsk.peg.storage.BridgeStorageAccessorImpl;
import co.rsk.peg.storage.InMemoryStorage;
import co.rsk.peg.storage.StorageAccessor;
import co.rsk.peg.utils.BridgeEventLogger;
import co.rsk.peg.utils.BridgeEventLoggerImpl;
import co.rsk.peg.utils.NonRefundablePeginReason;
import co.rsk.test.builders.BridgeSupportBuilder;
import co.rsk.test.builders.FederationSupportBuilder;
import co.rsk.test.builders.PegoutTransactionBuilder;
import java.io.IOException;
import java.util.*;

import co.rsk.test.builders.UTXOBuilder;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.*;
import org.ethereum.crypto.ECKey;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.LogInfo;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.*;

class BridgeSupportSvpTest {
    private static final ActivationConfig.ForBlock allActivations = ActivationConfigsForTest.all().forBlock(0);
    private static final ActivationConfig.ForBlock vetiverActivations = ActivationConfigsForTest.vetiver900().forBlock(0);
    // before RSKIP643 the btc tx height is not stored in the registered UTXOs
    private static final int UTXO_HEIGHT_BEFORE_CARDAMOM = 0;
    // federations pending UTXOs are stored when the release is created, before its btc tx height is known
    private static final int FEDERATIONS_PENDING_UTXO_HEIGHT = 0;
    private static final RskAddress bridgeContractAddress = PrecompiledContracts.BRIDGE_ADDR;
    private static final BridgeConstants bridgeMainNetConstants = BridgeMainNetConstants.getInstance();
    private static final NetworkParameters btcMainnetParams = bridgeMainNetConstants.getBtcParams();
    // past the pegout index start, so releases are not identified by their inputs as legacy releases are
    private static final int HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX = bridgeMainNetConstants.getBtcHeightWhenPegoutTxIndexActivates()
        + bridgeMainNetConstants.getPegoutTxIndexGracePeriodInBtcBlocks();
    private static final int BTC_BLOCKS_BETWEEN_PEGOUT_INDEX_AND_FEDERATIONS_PENDING_BTC_UTXOS = 100;
    private static final int HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS = HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX + BTC_BLOCKS_BETWEEN_PEGOUT_INDEX_AND_FEDERATIONS_PENDING_BTC_UTXOS;
    private static final FederationConstants federationMainNetConstants = bridgeMainNetConstants.getFederationConstants();
    private static final BtcLockSenderProvider btcLockSenderProvider = new BtcLockSenderProvider();
    private static final PeginInstructionsProvider peginInstructionsProvider = new PeginInstructionsProvider();
    private static final List<Coin> svpFundTxOutpointsValues = Arrays.asList(
        Coin.valueOf(1_000_000),
        Coin.valueOf(500_000),
        Coin.valueOf(300_000)
    );
    private static final List<BtcECKey> segwitActiveFederationKeys = BitcoinTestUtils.getBtcEcKeys(20, "active");
    private static final Federation segwitActiveFederation = P2shP2wshErpFederationBuilder.builder()
        .withMembersBtcPublicKeys(segwitActiveFederationKeys)
        .build();
    private static final List<UTXO> segwitActiveFederationUtxos = getSegwitActiveFedUtxos();
    private static final UTXO utxosToFundANewSpendTx = UTXOBuilder.builder()
        .withScriptPubKey(segwitActiveFederation.getP2SHScript())
        .withTransactionHash(createHash(999))
        .build();
    private static final Coin svpFundTxOutputsValue = bridgeMainNetConstants.getSvpFundTxOutputsValue();
    private static final Coin totalValueSentToProposedFederation = svpFundTxOutputsValue.multiply(2);
    private static final Coin feePerKb = Coin.valueOf(1000L);
    private static final Keccak256 svpSpendTxCreationHash = RskTestUtils.createHash(1);


    private static final Coin CHANGE_VALUE = Coin.COIN.multiply(10);
    private static final Coin SVP_SPEND_TX_OUTPUT_VALUE = Coin.valueOf(1762);
    // svp fund tx change output comes after the proposed and flyover proposed federation outputs
    private static final long OUTPUT_INDEX_FOR_SVP_FUND_TX_CHANGE = 2;
    // pegin output to the active federation is the first one
    private static final long OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED = 0;
    // svp spend tx output to the active federation is the only one
    private static final long OUTPUT_INDEX_FOR_SPEND_TX_OUTPUT_TO_FED = 0;

    private final BridgeSupportBuilder bridgeSupportBuilder = BridgeSupportBuilder.builder();

    private final List<BtcECKey> activeFederationKeys = BitcoinTestUtils.getBtcEcKeys(9);
    private final List<BtcECKey> proposedFederationKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{
        "member01", "member02", "member03", "member04", "member05", "member06", "member07", "member08", "member09", "member10",
        "member11", "member12", "member13", "member14", "member15", "member16", "member17", "member18", "member19", "member20"
    }, true);
    private List<LogInfo> logs;
    private BridgeEventLogger bridgeEventLogger;

    private Block rskExecutionBlock;
    private Transaction rskTx;

    private Repository repository;
    private BridgeStorageProvider bridgeStorageProvider;
    private StorageAccessor bridgeStorageAccessor;
    private FederationStorageProvider federationStorageProvider;

    private BridgeSupport bridgeSupport;
    private FederationSupport federationSupport;
    private FeePerKbSupport feePerKbSupport;

    private Federation activeFederation;
    private Federation proposedFederation;

    private BtcTransaction svpFundTransaction;
    private BtcTransaction svpSpendTransaction;

    private PartialMerkleTree pmtWithTransactions;
    private int btcBlockWithPmtHeight;

    @BeforeEach
    void setUp() {
        // rsk execution block
        long rskExecutionBlockNumber = 1000L;
        long rskExecutionBlockTimestamp = 10L;
        BlockHeader blockHeader = new BlockHeaderBuilder(mock(ActivationConfig.class))
            .setNumber(rskExecutionBlockNumber)
            .setTimestamp(rskExecutionBlockTimestamp)
            .build();
        rskExecutionBlock = Block.createBlockFromHeader(blockHeader, true);

        Keccak256 rskTxHash = RskTestUtils.createHash(1);
        rskTx = mock(Transaction.class);
        when(rskTx.getHash()).thenReturn(rskTxHash);

        ECKey key = RskTestUtils.getEcKeyFromSeed("key");
        RskAddress address = new RskAddress(key.getAddress());
        when(rskTx.getSender(any())).thenReturn(address); // to not throw when logging update collections after calling it

        // federation support
        bridgeStorageAccessor = new InMemoryStorage();
        federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);

        activeFederation = P2shErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(activeFederationKeys)
            .build();
        federationStorageProvider.setNewFederation(activeFederation);

        List<UTXO> activeFederationUTXOs = new ArrayList<>();
        Script outputScript = ScriptBuilder.createOutputScript(activeFederation.getAddress());
        int numberOfUtxos = 3;
        for (int i = 0; i < numberOfUtxos; i++) {
            Sha256Hash transactionHash = createHash(i + 1);
            UTXO utxo = UTXOBuilder.builder()
                .withScriptPubKey(outputScript)
                .withTransactionHash(transactionHash)
                .withValue(svpFundTxOutpointsValues.get(i))
                .build();
            activeFederationUTXOs.add(utxo);
        }
        bridgeStorageAccessor.saveToRepository(NEW_FEDERATION_BTC_UTXOS_KEY.getKey(), activeFederationUTXOs, BridgeSerializationUtils::serializeUTXOList);

        proposedFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(proposedFederationKeys)
            .build();
        federationStorageProvider.setProposedFederation(proposedFederation);

        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(federationMainNetConstants)
            .withFederationStorageProvider(federationStorageProvider)
            .withActivations(allActivations)
            .build();

        // fee per kb support
        feePerKbSupport = mock(FeePerKbSupport.class);
        when(feePerKbSupport.getFeePerKb()).thenReturn(feePerKb);

        // bridge storage provider
        repository = createRepository();
        bridgeStorageProvider = new BridgeStorageProvider(
            repository,
            btcMainnetParams,
            allActivations
        );

        // logs
        logs = new ArrayList<>();
        bridgeEventLogger = new BridgeEventLoggerImpl(
            bridgeMainNetConstants,
            allActivations,
            logs
        );

        // bridge support
        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(bridgeMainNetConstants)
            .withProvider(bridgeStorageProvider)
            .withEventLogger(bridgeEventLogger)
            .withActivations(allActivations)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .withExecutionBlock(rskExecutionBlock)
            .build();
    }

    private static List<UTXO> getSegwitActiveFedUtxos() {
        List<UTXO> segwitActiveFederationUtxos = new ArrayList<>();
        Script outputScript = segwitActiveFederation.getP2SHScript();
        for (int i = 0; i < svpFundTxOutpointsValues.size(); i++) {
            Sha256Hash transactionHash = createHash(i + 1);
            UTXO utxo = UTXOBuilder.builder()
                .withScriptPubKey(outputScript)
                .withTransactionHash(transactionHash)
                .withValue(svpFundTxOutpointsValues.get(i))
                .build();
            segwitActiveFederationUtxos.add(utxo);
        }
        return segwitActiveFederationUtxos;
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Failure tests")
    class FailureTests {

        @BeforeEach
        void setUp() {
            arrangeExecutionBlockIsAfterValidationPeriodEnded();

            bridgeSupport = bridgeSupportBuilder
                .withBridgeConstants(bridgeMainNetConstants)
                .withProvider(bridgeStorageProvider)
                .withEventLogger(bridgeEventLogger)
                .withActivations(allActivations)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(feePerKbSupport)
                .withExecutionBlock(rskExecutionBlock)
                .build();
        }

        @Test
        void updateCollections_whenSvpFundTxHashUnsignedIsSet_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            Sha256Hash svpFundTransactionHashUnsigned = BitcoinTestUtils.createHash(1);
            bridgeStorageProvider.setSvpFundTxHashUnsigned(svpFundTransactionHashUnsigned);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpFundTxHashUnsignedSavedInStorage_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            Sha256Hash svpFundTxHashUnsigned = BitcoinTestUtils.createHash(1);
            byte[] svpFundTxHashUnsignedSerialized = BridgeSerializationUtils.serializeSha256Hash(svpFundTxHashUnsigned);
            DataWord storageKey = SVP_FUND_TX_HASH_UNSIGNED.getKey();

            repository.addStorageBytes(bridgeContractAddress, storageKey, svpFundTxHashUnsignedSerialized);
            assertNotNull(repository.getStorageBytes(bridgeContractAddress, storageKey));

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpFundTxSignedIsSet_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            svpFundTransaction = new BtcTransaction(btcMainnetParams);
            bridgeStorageProvider.setSvpFundTxSigned(svpFundTransaction);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpFundTxSignedSavedInStorage_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            svpFundTransaction = new BtcTransaction(btcMainnetParams);
            byte[] svpFundTxSerialized = BridgeSerializationUtils.serializeBtcTransaction(svpFundTransaction);
            DataWord storageKey = SVP_FUND_TX_SIGNED.getKey();

            repository.addStorageBytes(bridgeContractAddress, storageKey, svpFundTxSerialized);
            assertNotNull(repository.getStorageBytes(bridgeContractAddress, storageKey));

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpSpendTxWFSIsSet_shouldLogValidationFailureAndClearSpendTxValues() throws IOException {
            // arrange
            svpSpendTransaction = new BtcTransaction(btcMainnetParams);
            Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendTxCreationHash, svpSpendTransaction);
            bridgeStorageProvider.setSvpSpendTxWaitingForSignatures(svpSpendTxWFS);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpSpendTxWFSSavedInStorage_shouldLogValidationFailureAndClearSpendTxValues() throws IOException {
            // arrange
            svpSpendTransaction = new BtcTransaction(btcMainnetParams);
            Map.Entry<Keccak256, BtcTransaction> svpSpendTxWFS = new AbstractMap.SimpleEntry<>(svpSpendTxCreationHash, svpSpendTransaction);
            byte[] svpSpendTxWfsSerialized = BridgeSerializationUtils.serializeRskTxWaitingForSignatures(svpSpendTxWFS);
            DataWord storageKey = SVP_SPEND_TX_WAITING_FOR_SIGNATURES.getKey();

            repository.addStorageBytes(bridgeContractAddress, storageKey, svpSpendTxWfsSerialized);
            assertNotNull(repository.getStorageBytes(bridgeContractAddress, storageKey));

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpSpendTxHashUnsignedIsSet_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            Sha256Hash svpSpendTransactionHashUnsigned = BitcoinTestUtils.createHash(2);
            bridgeStorageProvider.setSvpSpendTxHashUnsigned(svpSpendTransactionHashUnsigned);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        @Test
        void updateCollections_whenSvpSpendTxHashUnsignedSavedInStorage_shouldLogValidationFailureAndClearValue() throws IOException {
            // arrange
            Sha256Hash svpSpendTransactionHashUnsigned = BitcoinTestUtils.createHash(2);
            byte[] svpSpendTxHashUnsignedSerialized = BridgeSerializationUtils.serializeSha256Hash(svpSpendTransactionHashUnsigned);
            DataWord storageKey = SVP_SPEND_TX_HASH_UNSIGNED.getKey();

            repository.addStorageBytes(bridgeContractAddress, storageKey, svpSpendTxHashUnsignedSerialized);
            assertNotNull(repository.getStorageBytes(bridgeContractAddress, storageKey));

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertLogCommitFederationFailed(logs, proposedFederation, rskExecutionBlock.getNumber());
            assertNoProposedFederation();
            assertNoSVPValues();
        }

        private void assertNoSVPValues() {
            assertNoSvpFundTxHashUnsigned();
            assertNoSvpFundTxSigned();
            assertNoSvpSpendTxWFS();
            assertNoSvpSpendTxHash();
        }
    }

    @Nested
    class FundTxWithCoinbaseUtxo {
        private static final int COINBASE_MATURITY_IN_BTC_BLOCKS = 100;

        private final BtcECKey senderKey = BitcoinTestUtils.getBtcEcKeyFromSeed("coinbaseSender");
        private final Coin valueToFed = Coin.COIN;
        // the active federation starts without UTXOs, the coinbase one is added when registering it
        private final List<UTXO> emptyUtxos = new ArrayList<>();

        private BridgeConstants bridgeConstants;
        private int btcTxHeight;
        private BtcBlockStoreWithCache btcBlockStore;
        private BtcTransaction coinbaseTx;

        private void setupMainnet() {
            bridgeConstants = bridgeMainNetConstants;
            btcTxHeight = HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX;
            activeFederation = segwitActiveFederation;
            federationStorageProvider.setNewFederation(activeFederation);
            bridgeStorageAccessor.saveToRepository(NEW_FEDERATION_BTC_UTXOS_KEY.getKey(), emptyUtxos, BridgeSerializationUtils::serializeUTXOList);
        }

        @Test
        void updateCollections_preRSKIP643_withCoinbaseUtxo_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            setupMainnet();
            federationSupport = FederationSupportBuilder.builder()
                .withFederationConstants(federationMainNetConstants)
                .withFederationStorageProvider(federationStorageProvider)
                .withRskExecutionBlock(rskExecutionBlock)
                .withActivations(vetiverActivations)
                .build();

            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            setUpForTransactionRegistrationInVetiver(coinbaseTx, btcTxHeight);
            bridgeSupport.registerBtcTransaction(rskTx, coinbaseTx.bitcoinSerialize(), btcBlockWithPmtHeight, pmtWithTransactions.bitcoinSerialize());

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeSupport.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_withCoinbaseUtxo_shouldCreateFundTransactionSpendingIt() throws Exception {
            // arrange
            setupMainnet();

            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(btcMainnetParams, btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            setUpForTransactionRegistration(coinbaseTx, btcTxHeight);
            bridgeSupport.registerBtcTransaction(rskTx, coinbaseTx.bitcoinSerialize(), btcBlockWithPmtHeight, pmtWithTransactions.bitcoinSerialize());

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeSupport.save();

            // assert
            assertFundTransactionSpendsOnlyCoinbaseUtxo();
        }

        // On mainnet a coinbase utxo is always mature when registered, since btc2RskMinimumAcceptableConfirmations (100)
        // equals the coinbase maturity. Testnet requires fewer confirmations, so it is the only network
        // where an immature coinbase utxo can reach the federation wallet and must be skipped when building the fund tx.
        // That's why testnet tests were added.
        private void setupTestnet() {
            ActivationConfig.ForBlock activations = allActivations;
            bridgeConstants = BridgeTestNetConstants.getInstance();
            NetworkParameters networkParameters = bridgeConstants.getBtcParams();
            FederationConstants federationConstants = bridgeConstants.getFederationConstants();
            btcTxHeight = bridgeConstants.getBtcHeightWhenPegoutTxIndexActivates() + bridgeConstants.getPegoutTxIndexGracePeriodInBtcBlocks();

            repository = createRepository();
            bridgeStorageAccessor = new BridgeStorageAccessorImpl(repository);
            federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
            bridgeStorageProvider = new BridgeStorageProvider(repository, networkParameters, activations);

            activeFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(networkParameters)
                .withMembersBtcPublicKeys(segwitActiveFederationKeys)
                .build();
            federationStorageProvider.setNewFederation(activeFederation);
            rskExecutionBlock = createRskBlock(
                activeFederation.getCreationBlockNumber() + federationConstants.getFederationActivationAge(activations)
            );
            proposedFederation = P2shP2wshErpFederationBuilder.builder()
                .withNetworkParameters(networkParameters)
                .withMembersBtcPublicKeys(proposedFederationKeys)
                .withCreationBlockNumber(rskExecutionBlock.getNumber())
                .build();
            federationStorageProvider.setProposedFederation(proposedFederation);

            federationSupport = FederationSupportBuilder.builder()
                .withFederationConstants(federationConstants)
                .withFederationStorageProvider(federationStorageProvider)
                .withRskExecutionBlock(rskExecutionBlock)
                .withActivations(activations)
                .build();

            BtcBlockStoreWithCache.Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(networkParameters, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, bridgeConstants, bridgeStorageProvider, activations);

            logs = new ArrayList<>();
            bridgeSupport = BridgeSupportBuilder.builder()
                .withBridgeConstants(bridgeConstants)
                .withProvider(bridgeStorageProvider)
                .withRepository(repository)
                .withEventLogger(new BridgeEventLoggerImpl(bridgeConstants, activations, logs))
                .withActivations(activations)
                .withExecutionBlock(rskExecutionBlock)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(new FeePerKbSupportImpl(
                    bridgeConstants.getFeePerKbConstants(),
                    new FeePerKbStorageProviderImpl(bridgeStorageAccessor)
                ))
                .withBtcBlockStoreFactory(btcBlockStoreFactory)
                .withBtcLockSenderProvider(btcLockSenderProvider)
                .withPeginInstructionsProvider(peginInstructionsProvider)
                .build();
        }

        @Test
        void updateCollections_onTestnet_withImmatureCoinbaseUtxo_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            setupTestnet();
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerCoinbasePegin();

            // act
            bridgeSupport.updateCollections(buildUpdateCollectionsTransaction());
            bridgeSupport.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_onTestnet_withCoinbaseUtxoThatMatured_shouldCreateFundTransactionSpendingIt() throws Exception {
            // arrange
            setupTestnet();
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(bridgeConstants.getBtcParams(), btcTxHeight, senderKey);
            coinbaseTx.addOutput(valueToFed, activeFederation.getAddress());
            registerCoinbasePegin();
            setBtcChainHead(btcBlockStore, btcTxHeight + COINBASE_MATURITY_IN_BTC_BLOCKS - 1, bridgeConstants.getBtcParams());

            // act
            bridgeSupport.updateCollections(buildUpdateCollectionsTransaction());
            bridgeSupport.save();

            // assert
            assertFundTransactionSpendsOnlyCoinbaseUtxo();
        }

        private void registerCoinbasePegin() throws Exception {
            PartialMerkleTree pmtWithCoinbase = buildPMTAndRecreateChainForTransactionRegistration(
                bridgeStorageProvider,
                bridgeConstants,
                btcTxHeight,
                coinbaseTx,
                btcBlockStore
            );

            bridgeSupport.registerBtcTransaction(
                buildUpdateCollectionsTransaction(),
                coinbaseTx.bitcoinSerialize(),
                btcTxHeight,
                pmtWithCoinbase.bitcoinSerialize()
            );
            bridgeSupport.save();
        }

        private void assertFundTransactionSpendsOnlyCoinbaseUtxo() throws IOException {
            assertTrue(bridgeStorageProvider.getSvpFundTxHashUnsigned().isPresent());
            BtcTransaction fundTransaction = getReleaseFromPegoutsWFC(bridgeStorageProvider);
            assertEquals(1, fundTransaction.getInputs().size());
            assertEquals(coinbaseTx.getHash(), fundTransaction.getInput(0).getOutpoint().getHash());
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Fund transaction creation and processing tests")
    class FundTxCreationAndProcessingTests {

        @Test
        void updateCollections_whenProposedFederationDoesNotExist_shouldNotCreateFundTransaction() throws IOException {
            // arrange
            federationStorageProvider.setProposedFederation(null);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_whenThereAreNoEnoughUTXOs_shouldNotCreateFundTransaction() throws IOException {
            // arrange
            List<UTXO> insufficientUtxos = new ArrayList<>();
            bridgeStorageAccessor.saveToRepository(NEW_FEDERATION_BTC_UTXOS_KEY.getKey(), insufficientUtxos, BridgeSerializationUtils::serializeUTXOList);

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_whenFundTxCanBeCreated_whenActiveFedIsLegacy_forVetiver_createsExpectedFundTxAndSavesTheHashInStorageEntryAndPerformsPegoutActions() throws Exception {
            // arrange
            setUpBridgeSupportForVetiver();
            int activeFederationUtxosSizeBeforeCreatingFundTx = federationSupport.getActiveFederationBtcUTXOs().size();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            Optional<Sha256Hash> svpFundTxHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned();
            assertTrue(svpFundTxHashUnsigned.isPresent());

            svpFundTransaction = getReleaseFromPegoutsWFC(bridgeStorageProvider);
            assertReleaseWasSettledForVetiver(
                repository,
                bridgeStorageProvider,
                federationSupport,
                logs,
                rskExecutionBlock.getNumber(),
                rskTx.getHash(),
                svpFundTransaction,
                svpFundTxOutpointsValues,
                totalValueSentToProposedFederation
            );

            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeCreatingFundTx - svpFundTxOutpointsValues.size()); // using all outpoints
            assertSvpFundTransactionInputsAreFromLegacyActiveFederation();
            assertSvpFundTransactionHasExpectedOutputs(activeFederation);
        }

        @Test
        void updateCollections_whenFundTxCanBeCreated_whenActiveFedIsSegwit_forVetiver_createsExpectedFundTxAndSavesTheHashInStorageEntryAndPerformsPegoutActions() throws Exception {
            // arrange
            setUpBridgeSupportForVetiver();
            setupSegwitActiveFederationWithUtxos();
            int activeFederationUtxosSizeBeforeCreatingFundTx = federationSupport.getActiveFederationBtcUTXOs().size();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            Optional<Sha256Hash> svpFundTxHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned();
            assertTrue(svpFundTxHashUnsigned.isPresent());

            svpFundTransaction = getReleaseFromPegoutsWFC(bridgeStorageProvider);
            assertReleaseWasSettledForVetiver(
                repository,
                bridgeStorageProvider,
                federationSupport,
                logs,
                rskExecutionBlock.getNumber(),
                rskTx.getHash(),
                svpFundTransaction,
                svpFundTxOutpointsValues,
                totalValueSentToProposedFederation
            );

            assertSvpFundTxWasCreated(activeFederationUtxosSizeBeforeCreatingFundTx);
        }

        @Test
        void updateCollections_whenFundTxCanBeCreated_whenActiveFedIsSegwit_createsExpectedFundTxAndSavesTheHashInStorageEntryAndPerformsPegoutActions() throws Exception {
            // arrange
            setupSegwitActiveFederationWithUtxos();
            int activeFederationUtxosSizeBeforeCreatingFundTx = federationSupport.getActiveFederationBtcUTXOs().size();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            Optional<Sha256Hash> svpFundTxHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned();
            assertTrue(svpFundTxHashUnsigned.isPresent());

            svpFundTransaction = getReleaseFromPegoutsWFC(bridgeStorageProvider);
            assertReleaseWasSettled(
                repository,
                bridgeStorageProvider,
                federationStorageProvider,
                federationSupport,
                logs,
                rskExecutionBlock.getNumber(),
                rskTx.getHash(),
                svpFundTransaction,
                svpFundTxOutpointsValues,
                totalValueSentToProposedFederation
            );

            assertSvpFundTxWasCreated(activeFederationUtxosSizeBeforeCreatingFundTx);
        }

        private void assertSvpFundTransactionHasExpectedOutputs(Federation activeFederation) {
            int svpFundTransactionUnsignedOutputsExpectedSize = 3;
            assertEquals(svpFundTransactionUnsignedOutputsExpectedSize, svpFundTransaction.getOutputs().size());

            // assert outputs are the expected ones in the expected order
            TransactionOutput outputToProposedFed = svpFundTransaction.getOutput(0);
            assertEquals(outputToProposedFed.getScriptPubKey(), proposedFederation.getP2SHScript());
            assertEquals(outputToProposedFed.getValue(), bridgeMainNetConstants.getSvpFundTxOutputsValue());

            TransactionOutput outputToFlyoverProposedFed = svpFundTransaction.getOutput(1);
            Script proposedFederationWithFlyoverPrefixScriptPubKey =
                PegUtils.getFlyoverFederationScriptPubKey(bridgeMainNetConstants.getProposedFederationFlyoverPrefix(), proposedFederation);
            assertEquals(outputToFlyoverProposedFed.getScriptPubKey(), proposedFederationWithFlyoverPrefixScriptPubKey);
            assertEquals(outputToFlyoverProposedFed.getValue(), bridgeMainNetConstants.getSvpFundTxOutputsValue());

            TransactionOutput changeOutput = svpFundTransaction.getOutput(2);
            assertEquals(changeOutput.getScriptPubKey(), activeFederation.getP2SHScript());
        }

        private void assertSvpFundTransactionInputsAreFromLegacyActiveFederation() {
            Script activeFederationScriptSig = createBaseInputScriptThatSpendsFromRedeemScript(activeFederation.getRedeemScript());
            List<TransactionInput> inputs = svpFundTransaction.getInputs();

            for (TransactionInput input : inputs) {
                assertEquals(activeFederationScriptSig, input.getScriptSig());
            }
        }

        private void assertSvpFundTxWasCreated(int activeFederationUtxosSizeBeforeCreatingFundTx) {
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeCreatingFundTx - svpFundTxOutpointsValues.size()); // using all outpoints
            assertSvpFundTransactionInputsAreFromSegwitCompatibleActiveFederation();
            assertSvpFundTransactionHasExpectedOutputs(segwitActiveFederation);
        }

        private void assertSvpFundTransactionInputsAreFromSegwitCompatibleActiveFederation() {
            TransactionWitness witness = createBaseWitnessThatSpendsFromErpRedeemScript(segwitActiveFederation.getRedeemScript());

            for (int i = 0; i < svpFundTransaction.getInputs().size(); i++) {
                assertEquals(witness, svpFundTransaction.getWitness(i));
            }
        }

        @Test
        void updateCollections_whenWaitingForFundTxToBeRegistered_forVetiver_shouldNotCreateFundTransactionAgain() throws Exception {
            // arrange
            setUpBridgeSupportForVetiver();
            setupSegwitActiveFederationWithUtxos();
            setupUnsignedFundTxToBeRegistered();
            Sha256Hash svpFundTxHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned().orElseThrow();

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertFundTxWasNotCreatedAgain(svpFundTxHashUnsigned);
        }

        @Test
        void updateCollections_whenWaitingForFundTxToBeRegistered_shouldNotCreateFundTransactionAgain() throws Exception {
            // arrange
            setupSegwitActiveFederationWithUtxos();
            setupUnsignedFundTxToBeRegistered();
            Sha256Hash svpFundTxHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned().orElseThrow();

            // act
            bridgeSupport.updateCollections(rskTx);

            // assert
            assertFundTxWasNotCreatedAgain(svpFundTxHashUnsigned);
        }

        private void setupUnsignedFundTxToBeRegistered() throws IOException {
            // the first call creates the fund tx, spending all the active federation utxos
            bridgeSupport.updateCollections(rskTx);

            // so another fund tx could be created if the bridge did not wait for the first one to be registered
            federationSupport.getActiveFederationBtcUTXOs().add(utxosToFundANewSpendTx);

            // clears the log to catch only the log of the second call to updateCollections
            logs.clear();
        }

        private void assertFundTxWasNotCreatedAgain(Sha256Hash svpFundTxHashUnsigned) {
            assertEquals(Optional.of(svpFundTxHashUnsigned), bridgeStorageProvider.getSvpFundTxHashUnsigned());
            assertUtxosAreEqual(List.of(utxosToFundANewSpendTx), federationSupport.getActiveFederationBtcUTXOs()); // not spent
            assertJustUpdateCollectionsWasLogged();
        }

        @Test
        void updateCollections_whenFundTxSignedIsSaved_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            arrangeSvpFundTransactionSigned();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_whenFundTxSignedIsSaved_forVetiver_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            setUpBridgeSupportForVetiver();
            arrangeSvpFundTransactionSigned();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
        }

        @Test
        void updateCollections_whenWaitingForSpendTxToBeRegistered_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            arrangeSvpSpendTransaction();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
            assertJustUpdateCollectionsWasLogged();
        }

        @Test
        void updateCollections_whenWaitingForSpendTxToBeRegistered_forVetiver_shouldNotCreateFundTransaction() throws Exception {
            // arrange
            setUpBridgeSupportForVetiver();
            arrangeSvpSpendTransaction();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            assertNoSvpFundTxHashUnsigned();
            assertJustUpdateCollectionsWasLogged();
        }

        private void assertJustUpdateCollectionsWasLogged() {
            assertEquals(1, logs.size());
            assertLogUpdateCollections(logs, rskTx.getSender(mock(SignatureCache.class)));
        }
    }

    private void setUpBridgeSupportForVetiver() {
        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(federationMainNetConstants)
            .withFederationStorageProvider(federationStorageProvider)
            .withActivations(vetiverActivations)
            .build();
        bridgeStorageProvider = new BridgeStorageProvider(
            repository,
            btcMainnetParams,
            vetiverActivations
        );
        bridgeEventLogger = new BridgeEventLoggerImpl(
            bridgeMainNetConstants,
            vetiverActivations,
            logs
        );
        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(bridgeMainNetConstants)
            .withProvider(bridgeStorageProvider)
            .withEventLogger(bridgeEventLogger)
            .withActivations(vetiverActivations)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .withExecutionBlock(rskExecutionBlock)
            .build();
    }

    private void setupSegwitActiveFederationWithUtxos() {
        federationStorageProvider.setNewFederation(segwitActiveFederation);
        bridgeStorageAccessor.saveToRepository(NEW_FEDERATION_BTC_UTXOS_KEY.getKey(), segwitActiveFederationUtxos, BridgeSerializationUtils::serializeUTXOList);
    }

    private void arrangeSvpFundTransactionUnsigned() {
        recreateSvpFundTransactionUnsigned();
        addOutputChange(svpFundTransaction);

        saveSvpFundTransactionUnsigned();
        Optional<Sha256Hash> svpFundTransactionHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned();
        assertTrue(svpFundTransactionHashUnsigned.isPresent());
    }

    private void arrangeSvpFundTransactionUnsignedForVetiver() {
        recreateSvpFundTransactionUnsigned();
        addOutputChange(svpFundTransaction);

        saveSvpFundTransactionUnsignedForVetiver();
        Optional<Sha256Hash> svpFundTransactionHashUnsigned = bridgeStorageProvider.getSvpFundTxHashUnsigned();
        assertTrue(svpFundTransactionHashUnsigned.isPresent());
    }

    private void saveSvpFundTransactionUnsigned() {
        Sha256Hash svpFundTransactionHash = svpFundTransaction.getHash();
        List<UTXO> changeUtxosToActiveFederation = buildExpectedUtxosRegistered(
            svpFundTransaction,
            federationSupport.getActiveFederation(),
            FEDERATIONS_PENDING_UTXO_HEIGHT
        );
        federationSupport.storeFederationsPendingBtcUTXOs(svpFundTransactionHash, changeUtxosToActiveFederation);
        saveSvpFundTransactionHashUnsigned(svpFundTransactionHash);
    }

    private void saveSvpFundTransactionUnsignedForVetiver() {
        savePegoutIndex(svpFundTransaction);
        saveSvpFundTransactionHashUnsigned(svpFundTransaction.getHash());
    }

    private void savePegoutIndex(BtcTransaction pegout) {
        BitcoinUtils.getSigHashForPegoutIndex(pegout)
            .ifPresent(inputSigHash -> bridgeStorageProvider.setPegoutTxSigHash(inputSigHash));
    }

    private void saveSvpFundTransactionHashUnsigned(Sha256Hash svpFundTransactionHashUnsigned) {
        bridgeStorageProvider.setSvpFundTxHashUnsigned(svpFundTransactionHashUnsigned);
        bridgeSupport.save();
    }

    private void assertSvpFundTransactionValuesWereNotUpdated() {
        assertTrue(bridgeStorageProvider.getSvpFundTxHashUnsigned().isPresent());
        assertNoSvpFundTxSigned();
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Fund transaction registration tests")
    class FundTxRegistrationTests {

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenProposedFederationDoesNotExist_shouldRegisterTransactionButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionCreatedForCardamomFromSegwitActiveFederationToBeRegistered();
            federationStorageProvider.setProposedFederation(null);
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenProposedFederationDoesNotExist_forVetiver_shouldRegisterChangeUtxoButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionToBeRegisteredForVetiver();
            federationStorageProvider.setProposedFederation(null);
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredForVetiver(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenValidationPeriodEnded_forVetiver_shouldRegisterChangeUtxoButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            arrangeSvpFundTransactionToBeRegisteredForVetiver();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredForVetiver(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenValidationPeriodEnded_shouldRegisterChangeUtxoButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            arrangeSvpFundTransactionCreatedForCardamomFromSegwitActiveFederationToBeRegistered();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpValuesWereCleared_withFundTxCreatedForCardamom_shouldRegisterChangeUtxo() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            arrangeSvpFundTransactionCreatedForCardamomFromSegwitActiveFederationToBeRegistered();
            arrangeSvpValuesWereClearedAfterValidationPeriodEnded();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
            assertNoSvpFundTxHashUnsigned();
            assertNoSvpFundTxSigned();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpValuesWereCleared_forVetiver_shouldRegisterChangeUtxo() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            arrangeSvpFundTransactionToBeRegisteredForVetiver();
            arrangeSvpValuesWereClearedAfterValidationPeriodEnded();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredForVetiver(activeFederationUtxosBeforeRegisteringTx);
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpValuesWereCleared_withFundTxCreatedForVetiver_shouldRegisterChangeUtxo() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            arrangeSvpFundTransactionCreatedForVetiverFromSegwitActiveFederationToBeRegistered();
            arrangeSvpValuesWereClearedAfterValidationPeriodEnded();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
        }

        @Test
        void registerBtcTransaction_forNormalPegout_whenSvpPeriodIsOngoing_forVetiver_shouldRegisterTransactionButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionUnsignedForVetiver();

            BtcTransaction pegout = PegoutTransactionBuilder.builder()
                .withActiveFederation(activeFederation)
                .withInput(BitcoinTestUtils.createHash(2), 0, Coin.COIN)
                .withChangeAmount(CHANGE_VALUE)
                .withSignatures(activeFederationKeys)
                .build();

            savePegoutIndex(pegout);
            setUpForTransactionRegistration(pegout, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            setUpBridgeSupportForVetiver();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(pegout);

            // assert
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                activeFederation,
                UTXO_HEIGHT_BEFORE_CARDAMOM
            );
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertTransactionWasProcessed(pegout.getHash());
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forNormalPegout_whenSvpPeriodIsOngoing_shouldRegisterTransactionButNotUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            setupSegwitActiveFederationWithUtxos();
            arrangeSvpFundTransactionUnsigned();

            BtcTransaction pegout = PegoutTransactionBuilder.builder()
                .withActiveFederation(segwitActiveFederation)
                .withInput(BitcoinTestUtils.createHash(2), 0, Coin.COIN)
                .withChangeAmount(CHANGE_VALUE)
                .build();
            signInputs(segwitActiveFederation, segwitActiveFederationKeys, pegout);

            // after RSKIP643 the pegout change is saved as federations pending utxos instead of in the pegout index
            List<UTXO> pegoutChangeUtxos = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                FEDERATIONS_PENDING_UTXO_HEIGHT
            );
            federationSupport.storeFederationsPendingBtcUTXOs(pegout.getHash(), pegoutChangeUtxos);
            setUpForTransactionRegistration(pegout, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(pegout);

            // assert
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                btcBlockWithPmtHeight
            );
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(pegout.getHash()));
            assertTransactionWasProcessed(pegout.getHash());
            assertSvpFundTransactionValuesWereNotUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionWithoutChangeOutput_whenSvpPeriodIsOngoing_shouldJustUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            setupSegwitActiveFederationWithUtxos();
            recreateSvpFundTransactionUnsigned();
            // without change there are no outputs to the federations, so no pending UTXOs are stored
            saveSvpFundTransactionHashUnsigned(svpFundTransaction.getHash());

            signInputs(segwitActiveFederation, segwitActiveFederationKeys, svpFundTransaction);
            setUpForTransactionRegistration(svpFundTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxWithNoChangeWasRegistered(activeFederationUtxosBeforeRegisteringTx);
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(svpFundTransaction.getHash()));
            assertSvpFundTransactionValuesWereUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionWithoutChangeOutput_whenSvpPeriodIsOngoing_forVetiver_shouldJustUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            recreateSvpFundTransactionUnsigned();
            saveSvpFundTransactionUnsignedForVetiver();

            signInputs(activeFederation, activeFederationKeys, svpFundTransaction);
            setUpForTransactionRegistration(svpFundTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            setUpBridgeSupportForVetiver();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxWithNoChangeWasRegistered(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpPeriodIsOngoing_forVetiver_shouldRegisterTransactionAndUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionToBeRegisteredForVetiver();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredForVetiver(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpPeriodIsOngoing_withFundTxCreatedForCardamom_shouldRegisterTransactionAndUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionCreatedForCardamomFromSegwitActiveFederationToBeRegistered();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereUpdated();
        }

        @Test
        void registerBtcTransaction_forSvpFundTransactionChange_whenSvpPeriodIsOngoing_withFundTxCreatedForVetiver_shouldRegisterTransactionAndUpdateSvpFundTransactionValues() throws Exception {
            // arrange
            arrangeSvpFundTransactionCreatedForVetiverFromSegwitActiveFederationToBeRegistered();
            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            registerBtcTransaction(svpFundTransaction);

            // assert
            assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(activeFederationUtxosBeforeRegisteringTx);
            assertSvpFundTransactionValuesWereUpdated();
        }

        private void arrangeSvpFundTransactionCreatedForCardamomFromSegwitActiveFederationToBeRegistered() throws BlockStoreException {
            setupSegwitActiveFederationWithUtxos();
            arrangeSvpFundTransactionUnsigned();
            assertTrue(federationSupport.hasFederationsPendingBtcUTXOs(svpFundTransaction.getHash()));

            signInputs(segwitActiveFederation, segwitActiveFederationKeys, svpFundTransaction);
            setUpForTransactionRegistration(svpFundTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);
        }

        private void arrangeSvpFundTransactionCreatedForVetiverFromSegwitActiveFederationToBeRegistered() throws BlockStoreException {
            setupSegwitActiveFederationWithUtxos();
            // the fund tx was created before RSKIP643, so its pegout index was saved instead of its pending utxos
            arrangeSvpFundTransactionUnsignedForVetiver();
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(svpFundTransaction.getHash()));

            signInputs(segwitActiveFederation, segwitActiveFederationKeys, svpFundTransaction);
            // and it is registered after RSKIP643
            setUpForTransactionRegistration(svpFundTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
        }

        private void arrangeSvpFundTransactionToBeRegisteredForVetiver() throws BlockStoreException {
            arrangeSvpFundTransactionUnsignedForVetiver();

            signInputs(activeFederation, activeFederationKeys, svpFundTransaction);
            setUpForTransactionRegistration(svpFundTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            setUpBridgeSupportForVetiver();
        }

        private void arrangeSvpValuesWereClearedAfterValidationPeriodEnded() throws IOException {
            // the svp failed, so the next updateCollections clears the svp values
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();
            assertNoProposedFederation();
            assertNoSvpFundTxHashUnsigned();
            logs.clear();
        }

        private void registerBtcTransaction(BtcTransaction transaction) throws Exception {
            bridgeSupport.registerBtcTransaction(
                rskTx,
                transaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();
        }

        private void assertSvpFundTxChangeWasRegisteredInSegwitActiveFederation(List<UTXO> activeFederationUtxosBeforeRegisteringTx) throws IOException {
            Sha256Hash svpFundTransactionHash = svpFundTransaction.getHash();
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(svpFundTransactionHash));
            assertLogUtxosRegisteredForSvpFundTransaction(svpFundTransactionHash);
            UTXO expectedChangeUtxo = buildSvpFundTxChangeUtxo(segwitActiveFederation, btcBlockWithPmtHeight);
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, List.of(expectedChangeUtxo));
            assertTransactionWasProcessed(svpFundTransactionHash);
        }

        private void assertSvpFundTxChangeWasRegisteredForVetiver(List<UTXO> activeFederationUtxosBeforeRegisteringTx) throws IOException {
            UTXO expectedChangeUtxo = buildSvpFundTxChangeUtxo(activeFederation, UTXO_HEIGHT_BEFORE_CARDAMOM);
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, List.of(expectedChangeUtxo));
            assertTransactionWasProcessed(svpFundTransaction.getHash());
        }

        private void assertSvpFundTxWithNoChangeWasRegistered(List<UTXO> activeFederationUtxosBeforeRegisteringTx) throws IOException {
            List<UTXO> expectedUtxosRegistered = List.of();
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertUtxosRegisteredWasNotEmitted();
            assertTransactionWasProcessed(svpFundTransaction.getHash());
        }

        private UTXO buildSvpFundTxChangeUtxo(Federation changeFederation, int changeUtxoHeight) {
            return UTXOBuilder.builder()
                .withTransactionHash(svpFundTransaction.getHash())
                .withOutpointIndex(OUTPUT_INDEX_FOR_SVP_FUND_TX_CHANGE)
                .withValue(CHANGE_VALUE)
                .withBlockHeight(changeUtxoHeight)
                .withScriptPubKey(changeFederation.getP2SHScript())
                .build();
        }

        private void assertLogUtxosRegisteredForSvpFundTransaction(Sha256Hash svpFundTransactionHash) {
            assertLogUtxosRegistered(
                logs,
                svpFundTransactionHash,
                List.of(CHANGE_VALUE),
                List.of(OUTPUT_INDEX_FOR_SVP_FUND_TX_CHANGE),
                segwitActiveFederation.getAddress()
            );
        }

        private void assertSvpFundTransactionValuesWereUpdated() {
            Optional<BtcTransaction> svpFundTransactionSignedOpt = bridgeStorageProvider.getSvpFundTxSigned();
            assertTrue(svpFundTransactionSignedOpt.isPresent());

            assertNoSvpFundTxHashUnsigned();
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Spend transaction creation and processing tests")
    class SpendTxCreationAndProcessingTests {

        @Test
        void updateCollections_whenThereIsNoFundTxSigned_shouldNotCreateNorProcessSpendTx() throws IOException {
            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            assertNoSvpSpendTxHash();
            assertNoSvpSpendTxWFS();
        }

        @Test
        void updateCollections_whenSpendTxCanBeCreated_createsExpectedSpendTxAndSavesTheValuesAndLogsExpectedEvents() throws IOException {
            // arrange
            arrangeSvpFundTransactionSigned();

            // act
            bridgeSupport.updateCollections(rskTx);
            bridgeStorageProvider.save();

            // assert
            Optional<Sha256Hash> svpSpendTransactionHashUnsigned = bridgeStorageProvider.getSvpSpendTxHashUnsigned();
            assertTrue(svpSpendTransactionHashUnsigned.isPresent());

            Optional<Map.Entry<Keccak256, BtcTransaction>> svpSpendTxWaitingForSignaturesOpt = bridgeStorageProvider.getSvpSpendTxWaitingForSignatures();
            assertTrue(svpSpendTxWaitingForSignaturesOpt.isPresent());
            Map.Entry<Keccak256, BtcTransaction> svpSpendTxWaitingForSignatures = svpSpendTxWaitingForSignaturesOpt.get();
            svpSpendTransaction = svpSpendTxWaitingForSignatures.getValue();

            assertSvpSpendTxHasExpectedInputsAndOutputs();

            assertSvpFundTxSignedWasRemovedFromStorage();

            List<Coin> expectedOutpointsValues =
                List.of(bridgeMainNetConstants.getSvpFundTxOutputsValue(), bridgeMainNetConstants.getSvpFundTxOutputsValue());
            assertReleaseTransactionInfoWasProcessed(svpSpendTransaction, expectedOutpointsValues);

            TransactionOutput outputToActiveFed = svpSpendTransaction.getOutput(0);
            assertLogReleaseRequested(logs, rskTx.getHash(), svpSpendTransactionHashUnsigned.get(), outputToActiveFed.getValue());
        }

        private void assertSvpFundTxSignedWasRemovedFromStorage() {
            Optional<BtcTransaction> svpFundTxSigned = bridgeStorageProvider.getSvpFundTxSigned();
            assertFalse(svpFundTxSigned.isPresent());
        }

        private void assertSvpSpendTxHasExpectedInputsAndOutputs() {
            List<TransactionInput> inputs = svpSpendTransaction.getInputs();
            assertEquals(2, inputs.size());
            assertInputsHaveExpectedRedeemData(svpSpendTransaction);
            assertInputsOutpointHashIsFundTxHash(inputs, svpFundTransaction.getHash());

            List<TransactionOutput> outputs = svpSpendTransaction.getOutputs();
            assertEquals(1, outputs.size());

            long calculatedTransactionSize = simulatePegoutTxSize(allActivations, proposedFederation, 2, 1);
            Coin fees = feePerKb
                .multiply(calculatedTransactionSize * 12L / 10L) // back up calculation
                .divide(1000);

            Coin valueToSendBackToActiveFed = totalValueSentToProposedFederation
                .minus(fees);
            assertOutputWasSentToExpectedScriptWithExpectedAmount(outputs, activeFederation.getP2SHScript(), valueToSendBackToActiveFed);
        }

        private void assertInputsHaveExpectedRedeemData(BtcTransaction tx) {
            Script proposedFederationRedeemScript = proposedFederation.getRedeemScript();
            assertInputHasExpectedRedeemData(tx, 0, proposedFederationRedeemScript);

            Script flyoverRedeemScript = getFlyoverFederationRedeemScript(bridgeMainNetConstants.getProposedFederationFlyoverPrefix(), proposedFederationRedeemScript);
            assertInputHasExpectedRedeemData(tx, 1, flyoverRedeemScript);
        }

        private void assertInputHasExpectedRedeemData(BtcTransaction btcTx, int inputIndex, Script redeemScript) {
            TransactionInput input = btcTx.getInput(inputIndex);
            if (!inputHasWitness(btcTx, inputIndex)) {
                assertScriptSigHasExpectedInputRedeemData(input, redeemScript);
            }

            TransactionWitness inputWitness = btcTx.getWitness(inputIndex);
            assertWitnessAndScriptSigHaveExpectedInputRedeemData(inputWitness, input, redeemScript);
        }

        private void assertInputsOutpointHashIsFundTxHash(List<TransactionInput> inputs, Sha256Hash svpFundTxHashSigned) {
            for (TransactionInput input : inputs) {
                Sha256Hash outpointHash = input.getOutpoint().getHash();
                assertEquals(svpFundTxHashSigned, outpointHash);
            }
        }
    }

    private void assertSvpSpendTxHashUnsignedIsInStorage() {
        Optional<Sha256Hash> svpSpendTransactionHashUnsignedOpt = bridgeStorageProvider.getSvpSpendTxHashUnsigned();
        assertTrue(svpSpendTransactionHashUnsignedOpt.isPresent());
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Spend transaction signing tests")
    class SpendTxSigning {
        private final int threshold = proposedFederationKeys.size() / 2 + 1;
        private final List<BtcECKey> proposedFederationSignersKeys = proposedFederationKeys.subList(0, threshold);
        private List<Sha256Hash> svpSpendTxSigHashes;

        @BeforeEach
        void setUp() {
            arrangeSvpSpendTransaction();
            svpSpendTxSigHashes = generateTransactionInputsSigHashes(svpSpendTransaction);
        }

        @Test
        void addSignature_forSvpSpendTx_withWrongKeys_shouldThrowIllegalStateExceptionAndNotAddProposedFederatorSignatures() {
            // arrange
            List<BtcECKey> wrongSigningKeys =
                BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{"wrong01", "wrong02", "wrong03", "wrong04", "wrong05"}, true);

            // act & assert
            for (BtcECKey wrongSigningKey : wrongSigningKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(wrongSigningKey, svpSpendTxSigHashes);
                assertThrows(IllegalStateException.class,
                    () -> bridgeSupport.addSignature(wrongSigningKey, signatures, svpSpendTxCreationHash));
            }

            // assert
            for (BtcECKey wrongSigningKey : wrongSigningKeys) {
                assertFederatorDidNotSignInputs(svpSpendTransaction, svpSpendTxSigHashes, wrongSigningKey);
            }

            assertAddSignatureWasNotLogged();
            assertSvpSpendTxWFSWasNotRemoved();
        }

        @Test
        void addSignature_forSvpSpendTx_whenProposedFederationDoesNotExist_shouldNotAddProposedFederatorSignatures() throws Exception {
            // arrange
            federationStorageProvider.setProposedFederation(null);

            // act
            for (BtcECKey proposedFederatorSignerKey : proposedFederationSignersKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(proposedFederatorSignerKey, svpSpendTxSigHashes);
                bridgeSupport.addSignature(proposedFederatorSignerKey, signatures, svpSpendTxCreationHash);
            }

            // assert
            for (BtcECKey key : proposedFederationSignersKeys) {
                assertFederatorDidNotSignInputs(svpSpendTransaction, svpSpendTxSigHashes, key);
            }

            assertAddSignatureWasNotLogged();
            assertSvpSpendTxWFSWasNotRemoved();
        }

        @Test
        void addSignature_forSvpSpendTx_whenValidationPeriodEnded_shouldNotAddProposedFederatorsSignatures() throws Exception {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();
            bridgeSupport = bridgeSupportBuilder
                .withBridgeConstants(bridgeMainNetConstants)
                .withProvider(bridgeStorageProvider)
                .withActivations(allActivations)
                .withFederationSupport(federationSupport)
                .withFeePerKbSupport(feePerKbSupport)
                .withEventLogger(bridgeEventLogger)
                .withExecutionBlock(rskExecutionBlock)
                .build();

            // act
            for (BtcECKey proposedFederatorSignerKeys : proposedFederationSignersKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(proposedFederatorSignerKeys, svpSpendTxSigHashes);
                bridgeSupport.addSignature(proposedFederatorSignerKeys, signatures, svpSpendTxCreationHash);
            }

            // assert
            for (BtcECKey proposedFederatorSignerKeys : proposedFederationSignersKeys) {
                assertFederatorDidNotSignInputs(svpSpendTransaction, svpSpendTxSigHashes, proposedFederatorSignerKeys);
            }

            assertAddSignatureWasNotLogged();
            assertSvpSpendTxWFSWasNotRemoved();
        }

        @Test
        void addSignature_forSvpSpendTx_withoutEnoughSignatures_shouldNotAddProposedFederatorsSignatures() throws Exception {
            // act
            for (BtcECKey proposedFederatorSignerKey : proposedFederationSignersKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(proposedFederatorSignerKey, svpSpendTxSigHashes);
                List<byte[]> notEnoughSignatures = signatures.subList(0, signatures.size() - 1);
                bridgeSupport.addSignature(proposedFederatorSignerKey, notEnoughSignatures, svpSpendTxCreationHash);
            }

            // assert
            for (BtcECKey proposedFederatorSignerKeys : proposedFederationSignersKeys) {
                assertFederatorDidNotSignInputs(svpSpendTransaction, svpSpendTxSigHashes, proposedFederatorSignerKeys);
            }

            assertAddSignatureWasNotLogged();
            assertSvpSpendTxWFSWasNotRemoved();
        }

        private void assertAddSignatureWasNotLogged() {
            assertEquals(0, logs.size());
        }

        private void assertSvpSpendTxWFSWasNotRemoved() {
            assertTrue(bridgeStorageProvider.getSvpSpendTxWaitingForSignatures().isPresent());
        }

        @Test
        void addSignature_forSvpSpendTx_shouldAddProposedFederatorsSignatures() throws Exception {
            // act
            for (BtcECKey proposedFederatorSignerKey : proposedFederationSignersKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(proposedFederatorSignerKey, svpSpendTxSigHashes);
                bridgeSupport.addSignature(proposedFederatorSignerKey, signatures, svpSpendTxCreationHash);
            }

            // assert
            for (BtcECKey proposedFederatorSignerKey : proposedFederationSignersKeys) {
                assertFederatorSigning(
                    svpSpendTxCreationHash.getBytes(),
                    svpSpendTransaction,
                    svpSpendTxSigHashes,
                    proposedFederation,
                    proposedFederatorSignerKey,
                    logs
                );
            }
            assertLogReleaseBtc(logs, svpSpendTransaction, svpSpendTxCreationHash);
            assertLogsSize(proposedFederationSignersKeys.size() + 1); // proposedFedSigners size for addSignature, +1 for release btc
            assertNoSvpSpendTxWFS();
        }

        @Test
        void addSignature_forNormalPegout_whenSvpIsOngoing_shouldAddJustActiveFederatorsSignaturesToPegout() throws Exception {
            Keccak256 rskTxHash = RskTestUtils.createHash(2);

            BtcTransaction pegout = PegoutTransactionBuilder.builder()
                .withActiveFederation(activeFederation)
                .build();
            SortedMap<Keccak256, BtcTransaction> pegoutsWFS = bridgeStorageProvider.getPegoutsWaitingForSignatures();
            pegoutsWFS.put(rskTxHash, pegout);

            List<BtcECKey> activeFedSignersKeys = activeFederationKeys.subList(0, activeFederation.getNumberOfSignaturesRequired());

            List<Sha256Hash> pegoutTxSigHashes = generateTransactionInputsSigHashes(pegout);

            // act
            for (BtcECKey activeFedSignerKey : activeFedSignersKeys) {
                List<byte[]> signatures = generateSignerEncodedSignatures(activeFedSignerKey, pegoutTxSigHashes);
                bridgeSupport.addSignature(activeFedSignerKey, signatures, rskTxHash);
            }

            // assert
            for (BtcECKey key : activeFedSignersKeys) {
                assertFederatorSigning(
                    rskTxHash.getBytes(),
                    pegout,
                    pegoutTxSigHashes,
                    activeFederation,
                    key,
                    logs
                );
            }

            assertLogReleaseBtc(logs, pegout, rskTxHash);
            assertLogsSize(activeFedSignersKeys.size() + 1); // activeFedSignersKeys size for addSignature, +1 for release btc

            for (BtcECKey key : proposedFederationSignersKeys) {
                assertFederatorDidNotSignInputs(pegout, pegoutTxSigHashes, key);
            }
            assertSvpSpendTxWFSWasNotRemoved();
        }

        private void assertLogsSize(int expectedLogs) {
            assertEquals(expectedLogs, logs.size());
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @Tag("Spend transaction registration tests")
    class SpendTxRegistrationTests {
        @Test
        void registerBtcTransaction_forPegout_whenWaitingForSvpSpendTx_forVetiver_shouldProcessAndRegisterPegout_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);

            BtcTransaction pegout = PegoutTransactionBuilder.builder()
                .withActiveFederation(activeFederation)
                .withInput(BitcoinTestUtils.createHash(2), 0, Coin.COIN)
                .withChangeAmount(CHANGE_VALUE)
                .withSignatures(activeFederationKeys)
                .build();

            savePegoutIndex(pegout);
            setUpForTransactionRegistration(pegout, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            setUpBridgeSupportForVetiver();

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegout.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegout was registered and processed
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                activeFederation,
                UTXO_HEIGHT_BEFORE_CARDAMOM
            );
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertTransactionWasProcessed(pegout.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forPegout_whenWaitingForSvpSpendTx_shouldProcessAndRegisterPegout_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            setupSegwitActiveFederationWithUtxos();
            arrangeSvpSpendTransactionFromSegwitActiveFederation();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegout = PegoutTransactionBuilder.builder()
                .withActiveFederation(segwitActiveFederation)
                .withInput(BitcoinTestUtils.createHash(2), 0, Coin.COIN)
                .withChangeAmount(CHANGE_VALUE)
                .build();
            signInputs(segwitActiveFederation, segwitActiveFederationKeys, pegout);

            List<UTXO> pegoutChangeUtxos = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                FEDERATIONS_PENDING_UTXO_HEIGHT
            );
            federationSupport.storeFederationsPendingBtcUTXOs(pegout.getHash(), pegoutChangeUtxos);
            setUpForTransactionRegistration(pegout, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegout.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegout was registered and processed
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                pegout,
                segwitActiveFederation,
                btcBlockWithPmtHeight
            );
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertFalse(federationSupport.hasFederationsPendingBtcUTXOs(pegout.getHash()));
            assertTransactionWasProcessed(pegout.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forLegacyPeginFromP2pkh_whenWaitingForSvpSpendTx_shouldProcessAndRegisterPegin_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
            BtcECKey senderPubKey = getBtcEcKeyFromSeed("legacy_pegin_sender");
            Script scriptSig = ScriptBuilder.createInputScript(null, senderPubKey);
            pegin.addInput(BitcoinTestUtils.createHash(1), 0, scriptSig);
            Coin amountToSend = Coin.COIN;
            pegin.addOutput(amountToSend, activeFederation.getAddress());
            setUpForTransactionRegistration(pegin, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegin is legacy
            Optional<BtcLockSender> btcLockSender = btcLockSenderProvider.tryGetBtcLockSender(pegin);
            assertTrue(btcLockSender.isPresent());
            // and sender is p2pkh
            assertEquals(P2pkhBtcLockSender.class, btcLockSender.get().getClass());
            // pegin was registered and processed
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx + 1);
            assertLogUtxosRegisteredForPegin(pegin, amountToSend);
            assertTransactionWasProcessed(pegin.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forLegacyPeginFromP2shP2wpkh_whenWaitingForSvpSpendTx_shouldProcessAndRegisterPegin_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
            BtcECKey senderPubKey = getBtcEcKeyFromSeed("legacy_pegin_p2shp2wpkh_sender");
            // we need to only have one chunk in the scriptSig for p2sh-p2wpkh
            byte[] redeemScript = ByteUtil.merge(new byte[]{ 0x00, 0x14}, senderPubKey.getPubKeyHash());
            Script witnessScript = new ScriptBuilder()
                .data(redeemScript)
                .build();
            pegin.addInput(BitcoinTestUtils.createHash(1), 0, witnessScript);

            TransactionWitness txWit = new TransactionWitness(2);
            txWit.setPush(0, new byte[72]); // push for signatures
            txWit.setPush(1, senderPubKey.getPubKey());
            pegin.setWitness(0, txWit);

            Coin amountToSend = Coin.COIN;
            pegin.addOutput(amountToSend, activeFederation.getAddress());
            setUpForTransactionRegistration(pegin, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegin is legacy
            Optional<BtcLockSender> btcLockSender = btcLockSenderProvider.tryGetBtcLockSender(pegin);
            assertTrue(btcLockSender.isPresent());
            // and sender is p2sh-p2wpkh
            assertEquals(P2shP2wpkhBtcLockSender.class, btcLockSender.get().getClass());
            // pegin was registered and processed
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx + 1);
            assertLogUtxosRegisteredForPegin(pegin, amountToSend);
            assertTransactionWasProcessed(pegin.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forLegacyPeginFromP2shMultisig_whenWaitingForSvpSpendTx_shouldProcessButNotRegisterPegin_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
            List<BtcECKey> pubKeys = Arrays.asList(
                getBtcEcKeyFromSeed("legacy_pegin_p2sh_multisig_key_1"),
                getBtcEcKeyFromSeed("legacy_pegin_p2sh_multisig_key_2")
            );
            Script redeemScript = ScriptBuilder.createRedeemScript(2, pubKeys);
            Script scriptSig = BitcoinUtils.createBaseInputScriptThatSpendsFromRedeemScript(redeemScript);
            pegin.addInput(BitcoinTestUtils.createHash(1), 0, scriptSig);

            Coin amountToSend = Coin.COIN;
            pegin.addOutput(amountToSend, activeFederation.getAddress());
            setUpForTransactionRegistration(pegin, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegin is legacy
            Optional<BtcLockSender> btcLockSender = btcLockSenderProvider.tryGetBtcLockSender(pegin);
            assertTrue(btcLockSender.isPresent());
            // and sender is p2sh-multisig
            assertEquals(P2shMultisigBtcLockSender.class, btcLockSender.get().getClass());
            // pegin was not registered
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx);
            assertUtxosRegisteredWasNotEmitted();
            // but was marked as processed
            assertTransactionWasProcessed(pegin.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forLegacyPeginFromP2shP2wsh_whenWaitingForSvpSpendTx_shouldProcessButNotRegisterPegin_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
            List<BtcECKey> pubKeys = Arrays.asList(
                getBtcEcKeyFromSeed("legacy_pegin_p2sh_multisig_key_1"),
                getBtcEcKeyFromSeed("legacy_pegin_p2sh_multisig_key_2")
            );
            Script redeemScript = ScriptBuilder.createRedeemScript(2, pubKeys);
            // we need to only have one chunk in the scriptSig for p2sh-p2wsh
            Script witnessScript = new ScriptBuilder()
                .data(redeemScript.getProgram())
                .build();
            pegin.addInput(BitcoinTestUtils.createHash(1), 0, witnessScript);

            TransactionWitness txWit = new TransactionWitness(3);
            txWit.setPush(0, new byte[] { 0 });
            txWit.setPush(1, new byte[72]); // push for signatures
            txWit.setPush(2, redeemScript.getProgram());
            pegin.setWitness(0, txWit);

            Coin amountToSend = Coin.COIN;
            pegin.addOutput(amountToSend, activeFederation.getAddress());
            setUpForTransactionRegistration(pegin, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegin is legacy
            Optional<BtcLockSender> btcLockSender = btcLockSenderProvider.tryGetBtcLockSender(pegin);
            assertTrue(btcLockSender.isPresent());
            // and sender is p2sh-p2wsh
            assertEquals(P2shP2wshBtcLockSender.class, btcLockSender.get().getClass());
            // pegin was not registered
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx);
            assertUtxosRegisteredWasNotEmitted();
            // but was marked as processed
            assertTransactionWasProcessed(pegin.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        @Test
        void registerBtcTransaction_forPeginV1_whenWaitingForSvpSpendTx_shouldProcessAndRegisterPegin_shouldNotProcessNorRegisterSpendTx() throws BlockStoreException, BridgeIllegalArgumentException, IOException, PeginInstructionsException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            BtcTransaction pegin = new BtcTransaction(btcMainnetParams);
            BtcECKey senderPubKey = getBtcEcKeyFromSeed("legacy_pegin_sender");
            Script scriptSig = ScriptBuilder.createInputScript(null, senderPubKey);
            pegin.addInput(BitcoinTestUtils.createHash(1), 0, scriptSig);
            Coin amountToSend = Coin.COIN;
            pegin.addOutput(amountToSend, activeFederation.getAddress());
            Script opReturnScript = PegTestUtils.createOpReturnScriptForRsk(1, bridgeContractAddress, Optional.empty());
            pegin.addOutput(Coin.ZERO, opReturnScript);
            setUpForTransactionRegistration(pegin, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                pegin.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // pegin is v1
            Optional<PeginInstructions> peginInstructions = peginInstructionsProvider.buildPeginInstructions(pegin);
            assertTrue(peginInstructions.isPresent());
            assertEquals(1, peginInstructions.get().getProtocolVersion());
            // pegin was registered and processed
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx + 1);
            assertLogUtxosRegisteredForPegin(pegin, amountToSend);
            assertTransactionWasProcessed(pegin.getHash());

            // spend tx was not registered nor processed
            assertTransactionWasNotProcessed(svpSpendTransaction.getHash());
            // svp success was not processed
            assertSvpSpendTxHashUnsignedIsInStorage();
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        /*
         This is a hypothetical case, which is not realistic with the implementation of the svp.
         A btc tx hash that is not saved as a spend tx, is identified as a pegin, and will be
         rejected due to invalid amount, since the pegin amount is below the minimum.
         Therefore, this tx should be rejected as pegin and mark as processed
         */
        @Test
        void registerBtcTransaction_whenSpendTransactionHashIsNotSaved_shouldBeIdentifiedAsRejectedPeginAndMarkAsProcessed() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            recreateSvpSpendTransactionUnsigned();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            int activeFederationUtxosSizeBeforeRegisteringTx = federationSupport.getActiveFederationBtcUTXOs().size();
            Federation activeFederationBeforeRegisteringTx = federationSupport.getActiveFederation();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            // spend tx was not registered
            assertActiveFederationUtxosSize(activeFederationUtxosSizeBeforeRegisteringTx);
            assertUtxosRegisteredWasNotEmitted();

            assertTxIsRejectedPeginAndMarkedAsProcessed(svpSpendTransaction);

            // svp success was not processed
            assertNoHandoverToNewFederation(activeFederationBeforeRegisteringTx);
            assertProposedFederationExists();
        }

        private void assertProposedFederationExists() {
            assertTrue(federationSupport.getProposedFederation().isPresent());
        }

        @Test
        void registerBtcTransaction_whenIsTheSpendTransaction_shouldProcessSpendTxAndSvpSuccess() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            assertSvpSuccess(activeFederationUtxosBeforeRegisteringTx, btcBlockWithPmtHeight);
            assertLogUtxosRegisteredForSvpSpendTransaction(SVP_SPEND_TX_OUTPUT_VALUE);
        }

        @Test
        void registerBtcTransaction_whenIsTheSpendTransaction_forVetiver_shouldRegisterSpendTxUtxoWithZeroHeight() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_AT_WHICH_TO_START_USING_PEGOUT_INDEX);
            bridgeSupport = bridgeSupportBuilder
                .withActivations(vetiverActivations)
                .build();

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            assertSvpSuccess(activeFederationUtxosBeforeRegisteringTx, UTXO_HEIGHT_BEFORE_CARDAMOM);
            assertUtxosRegisteredWasNotEmitted();
        }

        @Test
        void registerBtcTransaction_evenIfValidationPeriodEnded_shouldRegisterSpendTxAndProcessSvpSuccess() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeExecutionBlockIsAfterValidationPeriodEnded();

            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            assertSvpSuccess(activeFederationUtxosBeforeRegisteringTx, btcBlockWithPmtHeight);
            assertLogUtxosRegisteredForSvpSpendTransaction(SVP_SPEND_TX_OUTPUT_VALUE);
        }

        @Test
        void registerBtcTransaction_whenIsTheSpendTransaction_withAmountBelowMinPeginValue_shouldProcessSpendTxAndSvpSuccess() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            createSpendTransaction();
            recreateSvpFundTransactionSignedByLegacyActiveFederation();
            addSpendTransactionInputs();
            Coin amountToSend = bridgeMainNetConstants.getMinimumPeginTxValue(allActivations).minus(Coin.valueOf(1));
            addSpendTransactionOutput(amountToSend);
            saveSvpSpendTransactionValues();

            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // assert
            assertSvpSuccess(activeFederationUtxosBeforeRegisteringTx, btcBlockWithPmtHeight);
            assertLogUtxosRegisteredForSvpSpendTransaction(amountToSend);
        }

        @Test
        void registerBtcTransaction_twice_whenIsTheSpendTransaction_shouldRegisterItJustOnce() throws BlockStoreException, BridgeIllegalArgumentException, IOException {
            // arrange
            arrangeSvpSpendTransaction();
            setUpForTransactionRegistration(svpSpendTransaction, HEIGHT_TO_USE_FEDERATIONS_PENDING_BTC_UTXOS);

            List<UTXO> activeFederationUtxosBeforeRegisteringTx = new ArrayList<>(federationSupport.getActiveFederationBtcUTXOs());

            // register spend tx for the first time
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );
            bridgeStorageProvider.save();

            // act
            bridgeSupport.registerBtcTransaction(
                rskTx,
                svpSpendTransaction.bitcoinSerialize(),
                btcBlockWithPmtHeight,
                pmtWithTransactions.bitcoinSerialize()
            );

            // assert utxo was registered just once
            assertSvpSuccess(activeFederationUtxosBeforeRegisteringTx, btcBlockWithPmtHeight);
            assertLogUtxosRegisteredForSvpSpendTransaction(SVP_SPEND_TX_OUTPUT_VALUE);
            assertEquals(1, getLogsBySignature(logs, BridgeEvents.UTXOS_REGISTERED.getEvent()).size());
        }

        private void assertLogUtxosRegisteredForSvpSpendTransaction(Coin expectedOutputValueSent) {
            assertLogUtxosRegistered(
                logs,
                svpSpendTransaction.getHash(),
                List.of(expectedOutputValueSent),
                List.of(OUTPUT_INDEX_FOR_SPEND_TX_OUTPUT_TO_FED),
                activeFederation.getAddress()
            );
        }

        private void assertLogUtxosRegisteredForPegin(BtcTransaction pegin, Coin expectedOutputValueSent) {
            assertLogUtxosRegistered(
                logs,
                pegin.getHash(),
                List.of(expectedOutputValueSent),
                List.of(OUTPUT_INDEX_FOR_PEGIN_OUTPUT_TO_FED),
                activeFederation.getAddress()
            );
        }

        private void assertSvpSuccess(List<UTXO> activeFederationUtxosBeforeRegisteringTx, int expectedBtcTxHeight) throws IOException {
            List<UTXO> activeFederationUtxosAfterRegisteringTx = Collections.unmodifiableList(federationSupport.getActiveFederationBtcUTXOs());

            // tx registration
            List<UTXO> expectedUtxosRegistered = buildExpectedUtxosRegistered(
                svpSpendTransaction,
                activeFederation,
                expectedBtcTxHeight
            );
            assertUtxosWereAddedToActiveFederation(activeFederationUtxosBeforeRegisteringTx, expectedUtxosRegistered);
            assertTransactionWasProcessed(svpSpendTransaction.getHash());

            // svp success
            assertNoSvpSpendTxHash();
            assertNoProposedFederation();

            assertHandoverToNewFederation(activeFederationUtxosAfterRegisteringTx);
        }

        private void assertHandoverToNewFederation(List<UTXO> utxosToMove) {
            assertUTXOsWereMovedFromNewToOldFederation(utxosToMove);
            assertNewAndOldFederationsWereSet();
            assertLastRetiredFederationScriptWasSet();
            assertNewActiveFederationCreationBlockHeightWasSet();
        }

        private void assertNoHandoverToNewFederation(Federation expectedActiveFederation) {
            assertUTXOsWereNotMovedToOldFederation();
            assertNewAndOldFederationsWereNotSet(expectedActiveFederation);
            assertLastRetiredFederationScriptWasNotSet();
            assertNewActiveFederationCreationBlockHeightWasNotSet();
        }

        private void assertUTXOsWereMovedFromNewToOldFederation(List<UTXO> utxosToMove) {
            // assert utxos were moved from new federation to old federation
            List<UTXO> oldFederationUTXOs = federationStorageProvider.getOldFederationBtcUTXOs();
            assertEquals(utxosToMove, oldFederationUTXOs);

            // assert new federation utxos were cleaned
            List<UTXO> newFederationUTXOs = federationStorageProvider.getNewFederationBtcUTXOs(btcMainnetParams, allActivations);
            assertTrue(newFederationUTXOs.isEmpty());
        }

        private void assertUTXOsWereNotMovedToOldFederation() {
            // assert old federation utxos are still empty
            List<UTXO> oldFederationUTXOs = federationStorageProvider.getOldFederationBtcUTXOs();
            assertTrue(oldFederationUTXOs.isEmpty());

            // assert new federation utxos are not empty
            List<UTXO> newFederationUTXOs = federationStorageProvider.getNewFederationBtcUTXOs(btcMainnetParams, allActivations);
            assertFalse(newFederationUTXOs.isEmpty());
        }

        private void assertNewAndOldFederationsWereSet() {
            // assert old federation was set as the active federation
            Federation oldFederation = federationStorageProvider.getOldFederation(federationMainNetConstants, allActivations);
            assertEquals(federationSupport.getActiveFederation(), oldFederation);

            // assert new federation was set as the proposed federation
            Federation newFederation = federationStorageProvider.getNewFederation(federationMainNetConstants, allActivations);
            assertEquals(proposedFederation, newFederation);
        }

        private void assertNewAndOldFederationsWereNotSet(Federation expectedActiveFederation) {
            // assert old federation is still null
            Federation oldFederation = federationStorageProvider.getOldFederation(federationMainNetConstants, allActivations);
            assertNull(oldFederation);

            // assert new federation is still the active federation
            Federation newFederation = federationStorageProvider.getNewFederation(federationMainNetConstants, allActivations);
            assertEquals(expectedActiveFederation, newFederation);
        }

        private void assertLastRetiredFederationScriptWasSet() {
            ErpFederation activeFederationCasted = (ErpFederation) federationSupport.getActiveFederation();
            Script activeFederationMembersP2SHScript = activeFederationCasted.getDefaultP2SHScript();
            Optional<Script> lastRetiredFederationP2SHScript = federationStorageProvider.getLastRetiredFederationP2SHScript(allActivations);
            assertTrue(lastRetiredFederationP2SHScript.isPresent());
            assertEquals(activeFederationMembersP2SHScript, lastRetiredFederationP2SHScript.get());
        }

        private void assertLastRetiredFederationScriptWasNotSet() {
            Optional<Script> lastRetiredFederationP2SHScript = federationStorageProvider.getLastRetiredFederationP2SHScript(allActivations);
            assertFalse(lastRetiredFederationP2SHScript.isPresent());
        }

        private void assertNewActiveFederationCreationBlockHeightWasSet() {
            Optional<Long> nextFederationCreationBlockHeight = federationStorageProvider.getNextFederationCreationBlockHeight(allActivations);
            assertTrue(nextFederationCreationBlockHeight.isPresent());
            assertEquals(proposedFederation.getCreationBlockNumber(), nextFederationCreationBlockHeight.get());
        }

        private void assertNewActiveFederationCreationBlockHeightWasNotSet() {
            Optional<Long> nextFederationCreationBlockHeight = federationStorageProvider.getNextFederationCreationBlockHeight(allActivations);
            assertFalse(nextFederationCreationBlockHeight.isPresent());
        }
    }

    private void arrangeExecutionBlockIsAfterValidationPeriodEnded() {
        long validationPeriodEndBlock = proposedFederation.getCreationBlockNumber()
            + bridgeMainNetConstants.getFederationConstants().getValidationPeriodDurationInBlocks();
        long rskExecutionBlockTimestamp = 10L;

        rskExecutionBlock = createRskBlock(validationPeriodEndBlock, rskExecutionBlockTimestamp);
    }

    private void arrangeSvpFundTransactionSigned() {
        recreateSvpFundTransactionSignedByLegacyActiveFederation();

        bridgeStorageProvider.setSvpFundTxSigned(svpFundTransaction);
        bridgeStorageProvider.save();
    }

    private void recreateSvpFundTransactionSignedByLegacyActiveFederation() {
        recreateSvpFundTransactionUnsigned();
        signInputs(activeFederation, activeFederationKeys, svpFundTransaction);
    }

    private void recreateSvpFundTransactionSignedBySegwitActiveFederation() {
        recreateSvpFundTransactionUnsigned();
        signInputs(segwitActiveFederation, segwitActiveFederationKeys, svpFundTransaction);
    }

    private void recreateSvpFundTransactionUnsigned() {
        svpFundTransaction = new BtcTransaction(btcMainnetParams);

        addInput(svpFundTransaction, federationSupport.getActiveFederation());

        svpFundTransaction.addOutput(svpFundTxOutputsValue, proposedFederation.getAddress());
        Address flyoverProposedFederationAddress = PegUtils.getFlyoverFederationAddress(
            btcMainnetParams,
            bridgeMainNetConstants.getProposedFederationFlyoverPrefix(),
            proposedFederation
        );
        svpFundTransaction.addOutput(svpFundTxOutputsValue, flyoverProposedFederationAddress);
    }

    private void addInput(BtcTransaction transaction, Federation federation) {
        // we need to add an input that we can actually sign
        var prevTx = new BtcTransaction(btcMainnetParams);
        prevTx.addOutput(Coin.COIN, federation.getAddress());
        TransactionOutput outpoint = prevTx.getOutput(0);

        int inputIndex = 0;
        transaction.addInput(outpoint);
        addSpendingFederationBaseScript(transaction, inputIndex, federation.getRedeemScript(), federation.getFormatVersion());
    }

    private void addOutputChange(BtcTransaction transaction) {
        // add output to the active fed
        Script activeFederationP2SHScript = federationSupport.getActiveFederation().getP2SHScript();
        transaction.addOutput(CHANGE_VALUE, activeFederationP2SHScript);
    }

    private void arrangeSvpSpendTransaction() {
        recreateSvpSpendTransactionUnsigned();
        saveSvpSpendTransactionValues();
    }

    private void arrangeSvpSpendTransactionFromSegwitActiveFederation() {
        recreateSvpSpendTransactionUnsignedFromSegwitActiveFederation();
        saveSvpSpendTransactionValues();
    }

    private void recreateSvpSpendTransactionUnsigned() {
        createSpendTransaction();
        recreateSvpFundTransactionSignedByLegacyActiveFederation();
        addSpendTransactionInputs();

        addSpendTransactionOutput(SVP_SPEND_TX_OUTPUT_VALUE);
    }

    private void recreateSvpSpendTransactionUnsignedFromSegwitActiveFederation() {
        createSpendTransaction();
        recreateSvpFundTransactionSignedBySegwitActiveFederation();
        addSpendTransactionInputs();

        addSpendTransactionOutput(SVP_SPEND_TX_OUTPUT_VALUE);
    }

    private void createSpendTransaction() {
        svpSpendTransaction = new BtcTransaction(btcMainnetParams);
        svpSpendTransaction.setVersion(BTC_TX_VERSION_2);
    }

    private void addSpendTransactionInputs() {
        // add inputs
        int proposedFederationFormatVersion = proposedFederation.getFormatVersion();

        addInputFromMatchingOutputScript(svpSpendTransaction, svpFundTransaction, proposedFederation.getP2SHScript());

        Script proposedFederationRedeemScript = proposedFederation.getRedeemScript();
        Script flyoverRedeemScript = getFlyoverFederationRedeemScript(bridgeMainNetConstants.getProposedFederationFlyoverPrefix(), proposedFederationRedeemScript);
        addInputFromMatchingOutputScript(svpSpendTransaction, svpFundTransaction, getFlyoverFederationOutputScript(flyoverRedeemScript, proposedFederationFormatVersion));

        addSpendingFederationBaseScript(svpSpendTransaction, 0, proposedFederationRedeemScript, proposedFederationFormatVersion);
        addSpendingFederationBaseScript(svpSpendTransaction, 1, flyoverRedeemScript, proposedFederationFormatVersion);
    }

    private void addSpendTransactionOutput(Coin amountToSend) {
        svpSpendTransaction.addOutput(amountToSend, federationSupport.getActiveFederationAddress());
    }

    private void saveSvpSpendTransactionValues() {
        // save outpoints values
        List<Coin> outpointsValues = new ArrayList<>();
        for (TransactionInput input : svpSpendTransaction.getInputs()) {
            outpointsValues.add(input.getValue());
        }
        repository.addStorageBytes(
            bridgeContractAddress,
            getStorageKeyForReleaseOutpointsValues(svpSpendTransaction.getHash()),
            BridgeSerializationUtils.serializeOutpointsValues(outpointsValues)
        );

        bridgeStorageProvider.setSvpSpendTxHashUnsigned(svpSpendTransaction.getHash());

        Map.Entry<Keccak256, BtcTransaction> svpSpendTxWaitingForSignatures = new AbstractMap.SimpleEntry<>(svpSpendTxCreationHash, svpSpendTransaction);
        bridgeStorageProvider.setSvpSpendTxWaitingForSignatures(svpSpendTxWaitingForSignatures);

        bridgeStorageProvider.save();
    }

    private void setUpForTransactionRegistration(BtcTransaction transaction, int btcBlockWithTransactionHeight) throws BlockStoreException {
        setUpForTransactionRegistration(transaction, btcBlockWithTransactionHeight, allActivations);
    }

    private void setUpForTransactionRegistrationInVetiver(BtcTransaction transaction, int btcBlockWithTransactionHeight) throws BlockStoreException {
        setUpForTransactionRegistration(transaction, btcBlockWithTransactionHeight, vetiverActivations);
    }

    private void setUpForTransactionRegistration(
        BtcTransaction transaction,
        int btcBlockWithTransactionHeight,
        ActivationConfig.ForBlock activations
    ) throws BlockStoreException {
        // recreate a valid chain that has the tx, so it passes the previous checks in registerBtcTransaction
        BtcBlockStoreWithCache.Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(btcMainnetParams, 100, 100);
        BtcBlockStoreWithCache btcBlockStoreWithCache = btcBlockStoreFactory.newInstance(repository, bridgeMainNetConstants, bridgeStorageProvider, activations);

        pmtWithTransactions = createValidPmtForTransactions(List.of(transaction), btcMainnetParams);
        btcBlockWithPmtHeight = btcBlockWithTransactionHeight;

        int chainHeight = btcBlockWithPmtHeight + bridgeMainNetConstants.getBtc2RskMinimumAcceptableConfirmations();
        recreateChainFromPmt(btcBlockStoreWithCache, chainHeight, pmtWithTransactions, btcBlockWithPmtHeight, btcMainnetParams);

        bridgeStorageProvider.save();

        bridgeSupport = bridgeSupportBuilder
            .withBridgeConstants(bridgeMainNetConstants)
            .withProvider(bridgeStorageProvider)
            .withActivations(activations)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .withExecutionBlock(rskExecutionBlock)
            .withBtcBlockStoreFactory(btcBlockStoreFactory)
            .withBtcLockSenderProvider(btcLockSenderProvider)
            .withPeginInstructionsProvider(peginInstructionsProvider)
            .withRepository(repository)
            .build();
    }

    private void assertNoProposedFederation() {
        assertFalse(federationSupport.getProposedFederation().isPresent());
    }

    private void assertActiveFederationUtxosSize(int expectedActiveFederationUtxosSize) {
        assertEquals(expectedActiveFederationUtxosSize, federationSupport.getActiveFederationBtcUTXOs().size());
    }

    private void assertUtxosWereAddedToActiveFederation(List<UTXO> activeFederationUtxosBeforeRegisteringTx, List<UTXO> expectedUtxosRegistered) {
        List<UTXO> expectedActiveFederationUtxos = new ArrayList<>(activeFederationUtxosBeforeRegisteringTx);
        expectedActiveFederationUtxos.addAll(expectedUtxosRegistered);
        assertUtxosAreEqual(expectedActiveFederationUtxos, federationSupport.getActiveFederationBtcUTXOs());
    }

    private void assertUtxosRegisteredWasNotEmitted() {
        assertEventWasNotEmitted(logs, BridgeEvents.UTXOS_REGISTERED.getEvent());
    }

    private void assertTransactionWasProcessed(Sha256Hash transactionHash) throws IOException {
        Optional<Long> rskBlockHeightAtWhichBtcTxWasProcessed = bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(transactionHash);
        assertTrue(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());

        long rskExecutionBlockNumber = rskExecutionBlock.getNumber();
        assertEquals(rskExecutionBlockNumber, rskBlockHeightAtWhichBtcTxWasProcessed.get());
    }

    private void assertTransactionWasNotProcessed(Sha256Hash transactionHash) throws IOException {
        Optional<Long> rskBlockHeightAtWhichBtcTxWasProcessed = bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(transactionHash);
        assertFalse(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());
    }

    private void assertTxIsRejectedPeginAndMarkedAsProcessed(BtcTransaction rejectedPegin)
        throws IOException {
        Optional<Long> rskBlockHeightAtWhichBtcTxWasProcessed = bridgeStorageProvider.getHeightIfBtcTxhashIsAlreadyProcessed(rejectedPegin.getHash());
        if (BridgeSupportTestUtil.shouldMarkRejectedPeginAsProcessed(allActivations)) {
            assertTrue(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());
        } else {
            assertFalse(rskBlockHeightAtWhichBtcTxWasProcessed.isPresent());
        }

        assertLogRejectedPegin(logs, rejectedPegin, INVALID_AMOUNT);
        assertLogUnrefundablePegin(logs, rejectedPegin, NonRefundablePeginReason.INVALID_AMOUNT);
    }

    private void assertNoSvpFundTxHashUnsigned() {
        assertFalse(bridgeStorageProvider.getSvpFundTxHashUnsigned().isPresent());
    }

    private void assertNoSvpFundTxSigned() {
        assertFalse(bridgeStorageProvider.getSvpFundTxSigned().isPresent());
    }

    private void assertNoSvpSpendTxWFS() {
        assertFalse(bridgeStorageProvider.getSvpSpendTxWaitingForSignatures().isPresent());
    }

    private void assertNoSvpSpendTxHash() {
        assertFalse(bridgeStorageProvider.getSvpSpendTxHashUnsigned().isPresent());
    }

    private void assertOutputWasSentToExpectedScriptWithExpectedAmount(List<TransactionOutput> transactionOutputs, Script expectedScriptPubKey, Coin expectedAmount) {
        Optional<TransactionOutput> expectedOutput = searchForOutput(transactionOutputs, expectedScriptPubKey);
        assertTrue(expectedOutput.isPresent());

        TransactionOutput output = expectedOutput.get();
        assertEquals(expectedAmount, output.getValue());
    }

    private void assertReleaseTransactionInfoWasProcessed(BtcTransaction releaseTransaction, List<Coin> expectedOutpointsValues) {
        assertLogPegoutTransactionCreated(logs, releaseTransaction, expectedOutpointsValues);
        assertReleasesOutpointsValuesWereSaved(releaseTransaction, expectedOutpointsValues);
    }

    private void assertReleasesOutpointsValuesWereSaved(BtcTransaction releaseTransaction, List<Coin> expectedOutpointsValues) {
        Sha256Hash releaseTransactionHash = releaseTransaction.getHash();
        // assert entry was saved in storage
        byte[] savedReleaseOutpointsValues = repository.getStorageBytes(
            bridgeContractAddress,
            getStorageKeyForReleaseOutpointsValues(releaseTransaction.getHash())
        );
        assertNotNull(savedReleaseOutpointsValues);

        // assert saved values are the expected ones
        Optional<List<Coin>> releaseOutpointsValues = bridgeStorageProvider.getReleaseOutpointsValues(releaseTransactionHash);
        assertTrue(releaseOutpointsValues.isPresent());
        assertEquals(expectedOutpointsValues, releaseOutpointsValues.get());
    }
}
