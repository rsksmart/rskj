package co.rsk.peg;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.peg.BridgeEventsTestUtils.assertLogReleaseRequested;
import static co.rsk.peg.BridgeSupportTestUtil.assertPegoutWasAddedToPegoutsWaitingForConfirmations;
import static co.rsk.peg.BridgeSupportTestUtil.assertReleaseWasSettled;
import static co.rsk.peg.BridgeSupportTestUtil.assertReleaseWasSettledForLovell;
import static co.rsk.peg.BridgeSupportTestUtil.assertReleaseWasSettledForReed;
import static co.rsk.peg.BridgeSupportTestUtil.assertReleaseWasSettledForVetiver;
import static co.rsk.peg.BridgeSupportTestUtil.buildPMTAndRecreateChainForTransactionRegistration;
import static co.rsk.peg.BridgeSupportTestUtil.buildUpdateCollectionsTransaction;
import static co.rsk.peg.BridgeSupportTestUtil.setBtcChainHead;
import static co.rsk.peg.BridgeSupportTestUtil.setUpFlyoverUtxoInStorage;
import static co.rsk.peg.BridgeSupportTestUtil.setUpFlyoverUtxosInStorage;
import static co.rsk.peg.ReleaseTransactionAssertions.*;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.createHash;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.getBtcEcKeysFromSeeds;
import static co.rsk.peg.bitcoin.UtxoUtils.extractOutpointValues;
import static co.rsk.peg.federation.FederationStorageIndexKey.OLD_FEDERATION_BTC_UTXOS_KEY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.script.Script;
import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.bitcoin.BitcoinTestUtils;
import co.rsk.peg.bitcoin.FlyoverRedeemScriptBuilderImpl;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.btcLockSender.BtcLockSenderProvider;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.constants.BridgeTestNetConstants;
import co.rsk.peg.federation.Federation;
import co.rsk.peg.federation.FederationStorageProviderImpl;
import co.rsk.peg.federation.FederationSupport;
import co.rsk.peg.federation.P2shErpFederationBuilder;
import co.rsk.peg.federation.P2shP2wshErpFederationBuilder;
import co.rsk.peg.federation.StandardMultiSigFederationBuilder;
import co.rsk.peg.federation.constants.FederationConstants;
import co.rsk.peg.feeperkb.FeePerKbStorageIndexKey;
import co.rsk.peg.feeperkb.FeePerKbStorageProvider;
import co.rsk.peg.feeperkb.FeePerKbStorageProviderImpl;
import co.rsk.peg.feeperkb.FeePerKbSupport;
import co.rsk.peg.feeperkb.FeePerKbSupportImpl;
import co.rsk.peg.feeperkb.constants.FeePerKbConstants;
import co.rsk.peg.pegininstructions.PeginInstructionsProvider;
import co.rsk.peg.storage.InMemoryStorage;
import co.rsk.peg.storage.StorageAccessor;
import co.rsk.peg.utils.BridgeEventLogger;
import co.rsk.peg.utils.BridgeEventLoggerImpl;
import co.rsk.test.builders.BridgeSupportBuilder;
import co.rsk.test.builders.FederationSupportBuilder;
import co.rsk.test.builders.UTXOBuilder;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.vm.LogInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class BridgeSupportProcessFundsMigrationTest {

    private static final BridgeConstants BRIDGE_CONSTANTS = BridgeMainNetConstants.getInstance();
    private static final Coin MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE = BRIDGE_CONSTANTS.getMigrationValueForMultipleOutputs();
    private static final FederationConstants FEDERATION_CONSTANTS = BRIDGE_CONSTANTS.getFederationConstants();
    private static final NetworkParameters NETWORK_PARAMETERS = BRIDGE_CONSTANTS.getBtcParams();
    private static final ActivationConfig.ForBlock ALL_ACTIVATIONS = ActivationConfigsForTest.all().forBlock(0L);
    private static final ActivationConfig.ForBlock VETIVER_ACTIVATIONS = ActivationConfigsForTest.vetiver900().forBlock(0L);
    private static final int MAX_INPUTS_PER_PEGOUT_TX = BRIDGE_CONSTANTS.getMaxInputsPerMigrationTransaction(ALL_ACTIVATIONS);
    private static final int ABOVE_MAX_INPUTS_PER_PEGOUT_TX = MAX_INPUTS_PER_PEGOUT_TX + 1;
    private static final int MAX_INPUTS_PER_PEGOUT_TX_LEGACY = BRIDGE_CONSTANTS.getMaxInputsPerMigrationTransaction(VETIVER_ACTIVATIONS);
    private static final int ABOVE_MAX_INPUTS_PER_PEGOUT_TX_LEGACY = MAX_INPUTS_PER_PEGOUT_TX_LEGACY + 1;
    private static final Coin MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE = BridgeUtils.getMultipleOutputsThresholdBtcValue(BRIDGE_CONSTANTS);
    private static final Coin LARGE_MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE = BridgeUtils.getLargeMultipleOutputsThresholdBtcValue(BRIDGE_CONSTANTS);
    private static final int NO_MIGRATION_TXS_COUNT = 0;
    private static final int ONE_MIGRATION_TX_COUNT = 1;
    private static final int TWO_MIGRATION_TXS_COUNT = 2;
    private static final Coin FEE_PER_KB = Coin.valueOf(8_000L);
    private static final Coin FUNDS_BELOW_MIGRATION_CREATION_THRESHOLD = FEE_PER_KB.divide(2);
    private static final long ACTIVE_FEDERATION_CREATION_BLOCK = 100L;
    private static final Sha256Hash BTC_TX_HASH_FLYOVER_UTXO = createHash(10_000);
    private static final Keccak256 FLYOVER_DERIVATION_HASH = RskTestUtils.createHash(100_000);
    private Transaction updateCollectionsTransaction = buildUpdateCollectionsTransaction();

    private StorageAccessor bridgeStorageAccessor;
    private BridgeStorageProvider bridgeStorageProvider;
    private FederationStorageProviderImpl federationStorageProvider;
    private FederationSupport federationSupport;
    private BridgeSupport bridgeSupport;
    private FeePerKbSupport feePerKbSupport;
    private Repository repository;
    private BtcBlockStoreWithCache.Factory btcBlockStoreFactory;
    private List<LogInfo> logs;

    @BeforeEach
    void setUp() {
        repository = createRepository();
        btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(NETWORK_PARAMETERS, 100, 100);
        bridgeStorageProvider = new BridgeStorageProvider(repository, NETWORK_PARAMETERS, ALL_ACTIVATIONS);
        bridgeStorageAccessor = new InMemoryStorage();
        federationStorageProvider = new FederationStorageProviderImpl(bridgeStorageAccessor);
        logs = new ArrayList<>();

        FeePerKbStorageProvider feePerKbStorageProvider = new FeePerKbStorageProviderImpl(bridgeStorageAccessor);
        FeePerKbConstants feePerKbConstants = BRIDGE_CONSTANTS.getFeePerKbConstants();
        feePerKbSupport = new FeePerKbSupportImpl(feePerKbConstants, feePerKbStorageProvider);
        setUpFeePerKb(FEE_PER_KB);
    }

    private void setUpFeePerKb(Coin feePerKb) {
        bridgeStorageAccessor.saveToRepository(FeePerKbStorageIndexKey.FEE_PER_KB.getKey(), feePerKb, BridgeSerializationUtils::serializeCoin);
    }

    @Nested
    class P2shP2wshErpFederationTest {

        private static final int THREE_MIGRATION_TXS_COUNT = 3;

        private final Federation retiringFederation = P2shP2wshErpFederationBuilder.builder().build();
        private final Federation activeFederation = P2shP2wshErpFederationBuilder.builder()
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
            .withMembersBtcPublicKeys(getActiveMemberKeys(20))
            .build();
        private final Script flyoverRedeemScript = FlyoverRedeemScriptBuilderImpl.builder().of(
            FLYOVER_DERIVATION_HASH,
            retiringFederation.getRedeemScript()
        );
        private final Script flyoverOutputScript = PegUtils.getFlyoverFederationOutputScript(flyoverRedeemScript, retiringFederation.getFormatVersion());
        private final UTXO flyoverUtxo = UTXOBuilder.builder()
            .withValue(Coin.COIN)
            .withScriptPubKey(flyoverOutputScript)
            .withTransactionHash(BTC_TX_HASH_FLYOVER_UTXO)
            .build();

        @Test
        void updateCollections_withNoRetiringFederation_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            setUpBridgeAndFederationSupportForExecutionBlock(ACTIVE_FEDERATION_CREATION_BLOCK + 1);
            setUpActiveFederation(activeFederation);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
        }

        @Test
        void updateCollections_withNewFederationAgeBeforeMigrationBegins_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .build()
            );

            long executionBlockNumber = blockNumberBeforeMigrationBegins();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_withZeroBalance_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of();
            long executionBlockNumber = duringMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_duringMigration_preRSKIP455_withManyMinNonDustRetiringUtxos_whenMigrationBuildFails_shouldThrowIllegalStateException() throws IOException {
            // Arrange
            int numberOfUtxos = 5;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));

            long executionBlockNumber = duringMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act & Assert
            assertThrows(IllegalStateException.class,
                () -> bridgeSupport.updateCollections(updateCollectionsTransaction));
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_postRSKIP455_withManyMinNonDustRetiringUtxos_whenMigrationBuildFails_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            int numberOfUtxos = 5;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));

            long executionBlockNumber = duringMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_preRSKIP455_withBalanceBelowMigrationCreationThreshold_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                    .withValue(FUNDS_BELOW_MIGRATION_CREATION_THRESHOLD)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .build()
            );

            long executionBlockNumber = duringMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, VETIVER_ACTIVATIONS);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_postRSKIP455_withBalanceBelowMigrationCreationThreshold_shouldNotCreateMigrationTx() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                    .withValue(FUNDS_BELOW_MIGRATION_CREATION_THRESHOLD)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .build()
            );

            long executionBlockNumber = duringMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_preRSKIP455_withMoreUtxosThanMaxInputs_shouldCreateAMigrationTxEachTime() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = duringMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpFlyoverUtxoInStorage(
                flyoverUtxo,
                flyoverOutputScript,
                retiringFederation,
                bridgeStorageProvider,
                FLYOVER_DERIVATION_HASH
            );
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                MAX_INPUTS_PER_PEGOUT_TX_LEGACY
            );
            assertRetiringFederationStillPresent();

            int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX_LEGACY;
            assertRetiringUtxosCount(remainingUtxos);

            // Act
            long secondExecutionBlockNumber = executionBlockNumber + 1;
            setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber, VETIVER_ACTIVATIONS);
            updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
                retiringFederation,
                retiringUtxos,
                TWO_MIGRATION_TXS_COUNT,
                remainingUtxos
            );
            assertRetiringFederationStillPresent();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withOneSpendableRetiringUtxo_shouldCreateMigrationTxAndClearRetiringFed() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                    .withValue(Coin.COIN)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .build()
            );

            long executionBlockNumber = pastMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                retiringUtxos.size()
            );
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withManySpendableRetiringUtxos_shouldCreateMigrationTxAndClearRetiringFed() throws IOException {
            // Arrange
            int numberOfUtxos = 2;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = pastMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpFlyoverUtxoInStorage(flyoverUtxo, flyoverOutputScript, retiringFederation, bridgeStorageProvider, FLYOVER_DERIVATION_HASH);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                retiringUtxos.size()
            );
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withMoreUtxosThanMaxInputs_shouldCreateLastMigrationTxWithMaxInputsAndClearRetiringFedEvenIfUtxosRemain() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = pastMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpFlyoverUtxoInStorage(
                flyoverUtxo,
                flyoverOutputScript,
                retiringFederation,
                bridgeStorageProvider,
                FLYOVER_DERIVATION_HASH
            );
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                MAX_INPUTS_PER_PEGOUT_TX_LEGACY
            );
            assertRetiringFederationCleared();

            int expectedRemainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX_LEGACY;
            assertRetiringUtxosCount(expectedRemainingUtxos);
        }

        @Test
        void updateCollections_pastMigrationAge_withZeroBalance_shouldClearRetiringFedWithoutMigrationTx() throws IOException {
            // Arrange
            long executionBlockNumber = pastMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, List.of());

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withManyMinNonDustRetiringUtxo_shouldClearRetiringFedWithoutMigrationTx() throws IOException {
            // Arrange
            int numberOfUtxos = 5;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));

            long executionBlockNumber = pastMigrationBlockNumber(VETIVER_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_pastMigrationAge_postRSKIP455_withMinNonDustRetiringUtxo_shouldClearRetiringFedWithoutMigrationTx() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                    .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .build()
            );

            long executionBlockNumber = pastMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_pastMigrationAge_postRSKIP455_withManyMinNonDustRetiringUtxo_shouldClearRetiringFedWithoutMigrationTx() throws IOException {
            // Arrange
            int numberOfUtxos = 5;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));

            long executionBlockNumber = pastMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_pastMigrationAge_withHighFees_shouldClearRetiringFedWithoutMigrationTx() throws IOException {
            // Arrange
            setUpHighFeePerKb();
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .build()
            );

            long executionBlockNumber = pastMigrationBlockNumber();
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Nested
        class WithUtxosSumBelowMTMUThreshold {

            private static final int BELOW_MAX_INPUTS_PER_PEGOUT_TX = MAX_INPUTS_PER_PEGOUT_TX - 1;
            private static final Coin BELOW_MTMU_THRESHOLD_BTC_VALUE = MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.subtract(Coin.SATOSHI);
            private static final Coin BELOW_MTMU_UTXO_BTC_VALUE = MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.divide(MAX_INPUTS_PER_PEGOUT_TX);
            private final UTXO flyoverUtxo = UTXOBuilder.builder()
                .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                .withScriptPubKey(flyoverOutputScript)
                .withTransactionHash(BTC_TX_HASH_FLYOVER_UTXO)
                .build();

            @Test
            void updateCollections_duringMigration_withOneUtxoBelowMTMUThresholdValue_shouldCreateMigrationTx() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(BELOW_MTMU_THRESHOLD_BTC_VALUE)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size()
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withLegacyMaxInputsPlusOneUtxos_shouldCreateMigrationTx() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size()
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTx() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size()
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_aboveMaxInputsPerPegoutTx_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call: MAX_INPUTS_PER_PEGOUT_TX inputs, 1 UTXO remaining
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX
                );
                assertRetiringFederationStillPresent();

                int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - second call: consumes the 1 remaining UTXO
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxos
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withTwoTimesMaxInputsPerPegoutTxUtxosPlusOneUtxos_whenEachUtxoSelectionSumIsBelowMTMUThreshold_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                int numberOfUtxos = MAX_INPUTS_PER_PEGOUT_TX * 2 + 1;
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(numberOfUtxos, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: consumes MAX_INPUTS_PER_PEGOUT_TX UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX
                );
                assertRetiringFederationStillPresent();
                int numberOfRetiringUtxos = retiringUtxos.size();
                int remainingUtxosCount = numberOfRetiringUtxos - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxosCount);

                // Act - second call: consumes MAX_INPUTS_PER_PEGOUT_TX more UTXOs
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX
                );
                assertRetiringFederationStillPresent();
                remainingUtxosCount -= MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxosCount);

                // Act - third call: consumes the final 1 UTXO
                long thirdExecutionBlockNumber = secondExecutionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(thirdExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(2);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - third call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    THREE_MIGRATION_TXS_COUNT,
                    remainingUtxosCount
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_pastMigrationAge_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTxAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(BELOW_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: migrates all UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size()
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - second call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(1));

                // Assert - second call
                assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }

            @Test
            void updateCollections_pastMigrationAge_aboveMaxInputsPerPegoutTx_whenFirstUtxosSelectionSumIsBelowMTMUThreshold_shouldCreateAMigrationTxEachTimeAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(BELOW_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: consumes MAX_INPUTS_PER_PEGOUT_TX UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX
                );
                assertRetiringFederationStillPresent();

                int remainingUtxosCount = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxosCount);

                // Act - second call: consumes the remaining UTXO
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxosCount
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - third call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(2));

                // Assert - third call
                assertMigrationTxCount(TWO_MIGRATION_TXS_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }
        }

        @Nested
        class WithUtxosSumBetweenMTMUAndLargeMTMUThreshold {
            private static final Coin UTXO_VALUE_BELOW_LARGE_MTMU_THRESHOLD = LARGE_MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.subtract(Coin.SATOSHI);
            private static final Coin ABOVE_MTMU_THRESHOLD_BTC_VALUE = MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.add(Coin.SATOSHI);
            private static final Coin ABOVE_MTMU_UTXO_BTC_VALUE = ABOVE_MTMU_THRESHOLD_BTC_VALUE.divide(MAX_INPUTS_PER_PEGOUT_TX).add(Coin.SATOSHI);
            private static final Coin ABOVE_MTMU_UTXO_BTC_VALUE_LEGACY = ABOVE_MTMU_THRESHOLD_BTC_VALUE.divide(MAX_INPUTS_PER_PEGOUT_TX_LEGACY);
            private static final Coin TOTAL_MTMU_MIGRATED_BTC_VALUE = ABOVE_MTMU_UTXO_BTC_VALUE.multiply(MAX_INPUTS_PER_PEGOUT_TX);
            private static final Coin LAST_MIGRATION_OUTPUT_BTC_VALUE = TOTAL_MTMU_MIGRATED_BTC_VALUE.subtract(MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE);
            private static final List<Coin> EXPECTED_OUTPUT_VALUES_FOR_MIGRATION = List.of(
                MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE,
                LAST_MIGRATION_OUTPUT_BTC_VALUE
            );
            // Maximum value for the last output in a fixed-value migration transaction.
            // If the remaining value exceeds this by even 1 satoshi, it will be split into 2 outputs.
            private static final Coin MAX_LAST_OUTPUT_VALUE_FOR_FIXED_VALUE_MIGRATION = MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE
                .multiply(2)
                .subtract(Coin.SATOSHI);

            private final UTXO flyoverUtxo = UTXOBuilder.builder()
                .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                .withScriptPubKey(flyoverOutputScript)
                .withTransactionHash(BTC_TX_HASH_FLYOVER_UTXO)
                .build();

            @Test
            void updateCollections_duringMigration_withOneUtxoExactlyMTMUThresholdValue_shouldCreateMigrationTxWithMultipleOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                List<Coin> expectedOutputValues = List.of(
                    MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE,
                    MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE
                );
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }
            @Test
            void updateCollections_duringMigration_withOneUtxoAboveMTMUThresholdValue_shouldCreateMigrationTxWithMultipleOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(ABOVE_MTMU_THRESHOLD_BTC_VALUE)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin lastMigrationOutputValue = MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE.add(Coin.SATOSHI);
                List<Coin> expectedOutputValues = List.of(
                    MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE,
                    lastMigrationOutputValue
                );
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withLegacyMaxInputsPlusOneUtxos_shouldCreateMigrationTxWithMultipleOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE_LEGACY)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin migratedAmount = getTotalValue(retiringUtxos);
                Coin lastMigrationOutputValue = migratedAmount.subtract(MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE);
                List<Coin> expectedOutputValues = List.of(
                    MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE,
                    lastMigrationOutputValue
                );
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTxWithMultipleOutputs() throws IOException {
                // Arrange
                int numberOfUtxos = MAX_INPUTS_PER_PEGOUT_TX - 1;
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(numberOfUtxos, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_aboveMaxInputsPerPegoutTx_whenFirstBatchSumIsAboveMTMUThreshold_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act — first call: picks up MAX_INPUTS_PER_PEGOUT_TX UTXOs whose sum is above MTMU threshold
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert — first migration tx has 2 outputs
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();

                int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act — second call: picks up the remaining 1 UTXO whose sum is below MTMU threshold
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert — second migration tx has 1 output
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxos
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withTwoTimesMaxInputsPerPegoutTxUtxosPlusOneUtxos_whenFirstTwoBatchesSumIsAboveThreshold_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                // 301 UTXOs: each batch of MAX_INPUTS_PER_PEGOUT_TX UTXOs sums > 40 BTC (2 outputs);
                // the single leftover (~0.267 BTC) is below the threshold (1 output)
                int numberOfUtxos = MAX_INPUTS_PER_PEGOUT_TX * 2;
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(numberOfUtxos, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: MAX_INPUTS_PER_PEGOUT_TX UTXOs above MTMU threshold, 2 outputs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();

                int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - second call: next MAX_INPUTS_PER_PEGOUT_TX UTXOs above MTMU threshold, 2 outputs
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();
                remainingUtxos -= MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - third call: 1 remaining UTXO, 1 output
                long thirdExecutionBlockNumber = secondExecutionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(thirdExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(2);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - third call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    THREE_MIGRATION_TXS_COUNT,
                    remainingUtxos
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withOneUtxoJustBelowLargeMTMUThreshold_shouldCreateMigrationTxWithMultipleOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(UTXO_VALUE_BELOW_LARGE_MTMU_THRESHOLD)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                List<Coin> expectedOutputValues = getExpectedOutputValuesForOneUtxoJustBelowLargeMTMUThreshold();

                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_pastMigrationAge_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTxWithMultipleOutputsAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX - 1, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: migrates all UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - second call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(1));

                // Assert - second call
                assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }

            @Test
            void updateCollections_pastMigrationAge_aboveMaxInputsPerPegoutTx_whenFirstBatchSumIsAboveMTMUThreshold_shouldCreateMigrationTxWithMultipleOutputsAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));
                retiringUtxos.add(flyoverUtxo);

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxoInStorage(
                    flyoverUtxo,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: consumes MAX_INPUTS_PER_PEGOUT_TX UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    EXPECTED_OUTPUT_VALUES_FOR_MIGRATION
                );
                assertRetiringFederationStillPresent();

                int remainingUtxosCount = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxosCount);

                // Act - second call: consumes the remaining UTXO, whose value is below the MTMU threshold
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxosCount
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - third call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(2));

                // Assert - third call
                assertMigrationTxCount(TWO_MIGRATION_TXS_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }

            @Test
            void updateCollections_pastMigration_withOneUtxoJustBelowLargeMTMUThreshold_shouldCreateMigrationTxWithMultipleOutputsAndClearRetiringFedOnceAllFundsAreMigrated() throws IOException {
                // Arrange
                Coin utxoValueBelowLargeMTMUThreshold = LARGE_MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.subtract(Coin.SATOSHI);
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(utxoValueBelowLargeMTMUThreshold)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: migrates all UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                List<Coin> expectedOutputValues = getExpectedOutputValuesForOneUtxoJustBelowLargeMTMUThreshold();
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - second call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(1));

                // Assert - second call
                assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }

            private List<Coin> getExpectedOutputValuesForOneUtxoJustBelowLargeMTMUThreshold() {
                int expectedOutputCount = BRIDGE_CONSTANTS.getMaxOutputsPerMigrationTransaction() - 1;
                List<Coin> expectedOutputValues = new ArrayList<>();
                for (int i = 0; i < expectedOutputCount - 1; i++) {
                    expectedOutputValues.add(MIGRATION_VALUE_PER_OUTPUT_BTC_VALUE);
                }

                expectedOutputValues.add(MAX_LAST_OUTPUT_VALUE_FOR_FIXED_VALUE_MIGRATION);
                return expectedOutputValues;
            }
        }

        @Nested
        class WithUtxosSumAboveLargeMTMUThreshold {

            private static final Coin ABOVE_LARGE_MTMU_THRESHOLD_BTC_VALUE = LARGE_MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE.add(Coin.SATOSHI);
            private static final Coin ABOVE_LARGE_MTMU_UTXO_BTC_VALUE = ABOVE_LARGE_MTMU_THRESHOLD_BTC_VALUE.divide(MAX_INPUTS_PER_PEGOUT_TX).add(Coin.SATOSHI);
            private static final Coin MIGRATED_VALUE_FOR_MAX_INPUTS_IN_BTC = ABOVE_LARGE_MTMU_UTXO_BTC_VALUE.multiply(MAX_INPUTS_PER_PEGOUT_TX);

            @Test
            void updateCollections_duringMigration_withOneUtxoExactlyAtLargeMTMUThreshold_shouldCreateMigrationTxWithMaxOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(LARGE_MULTIPLE_OUTPUTS_THRESHOLD_BTC_VALUE)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin migratedAmount = getTotalValue(retiringUtxos);
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(migratedAmount);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withOneUtxoAboveLargeMTMUThresholdValue_shouldCreateMigrationTxWithMaxOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = List.of(
                    UTXOBuilder.builder()
                        .withValue(ABOVE_LARGE_MTMU_THRESHOLD_BTC_VALUE)
                        .withScriptPubKey(retiringFederation.getP2SHScript())
                        .build()
                );

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin migratedAmount = getTotalValue(retiringUtxos);
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(migratedAmount);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTxWithMaxOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin migratedAmount = getTotalValue(retiringUtxos);
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(migratedAmount);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withMaxInputsPerPegoutTxUtxos_allFlyover_shouldCreateMigrationTxWithMaxOutputs() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(flyoverOutputScript)
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpFlyoverUtxosInStorage(
                    retiringUtxos,
                    flyoverOutputScript,
                    retiringFederation,
                    bridgeStorageProvider,
                    FLYOVER_DERIVATION_HASH
                );
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert
                Coin migratedAmount = getTotalValue(retiringUtxos);
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(migratedAmount);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_aboveMaxInputsPerPegoutTx_whenFirstBatchSumIsAboveLargeMTMUThreshold_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: MAX_INPUTS_PER_PEGOUT_TX UTXOs above large MTMU threshold, 50 outputs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(MIGRATED_VALUE_FOR_MAX_INPUTS_IN_BTC);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();

                int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - second call: 1 remaining UTXO below MTMU threshold, 1 output
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxos
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_duringMigration_withTwoTimesMaxInputsPerPegoutTxUtxosPlusOneUtxos_whenFirstTwoBatchesSumIsAboveLargeMTMUThreshold_shouldCreateAMigrationTxEachTime() throws IOException {
                // Arrange
                int numberOfUtxos = MAX_INPUTS_PER_PEGOUT_TX * 2 + 1;
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(numberOfUtxos, i -> createHash(i + 1));

                long executionBlockNumber = duringMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: MAX_INPUTS_PER_PEGOUT_TX UTXOs above large MTMU threshold, 50 outputs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(MIGRATED_VALUE_FOR_MAX_INPUTS_IN_BTC);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();

                int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - second call: next MAX_INPUTS_PER_PEGOUT_TX UTXOs above large MTMU threshold, 50 outputs
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                remainingUtxos -= MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxos);

                // Act - third call: 1 remaining UTXO below MTMU threshold, 1 output
                long thirdExecutionBlockNumber = secondExecutionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(thirdExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(2);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - third call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    THREE_MIGRATION_TXS_COUNT,
                    remainingUtxos
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();
            }

            @Test
            void updateCollections_pastMigrationAge_withMaxInputsPerPegoutTxUtxos_shouldCreateMigrationTxWithMaxOutputsAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: migrates all UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                Coin migratedAmount = getTotalValue(retiringUtxos);
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(migratedAmount);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    retiringUtxos.size(),
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - second call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(1));

                // Assert - second call
                assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }

            @Test
            void updateCollections_pastMigrationAge_aboveMaxInputsPerPegoutTx_whenFirstBatchSumIsAboveLargeMTMUThreshold_shouldCreateMigrationTxWithMaxOutputsAndClearRetiringFedOnceAllSpendableFundsAreMigrated() throws IOException {
                // Arrange
                List<UTXO> retiringUtxos = UTXOBuilder.builder()
                    .withValue(ABOVE_LARGE_MTMU_UTXO_BTC_VALUE)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

                long executionBlockNumber = pastMigrationBlockNumber();
                setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber);
                setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

                // Act - first call: consumes MAX_INPUTS_PER_PEGOUT_TX UTXOs
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - first call
                List<Coin> expectedOutputValues = buildEvenlyDistributedExpectedOutputValues(MIGRATED_VALUE_FOR_MAX_INPUTS_IN_BTC);
                assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    ONE_MIGRATION_TX_COUNT,
                    MAX_INPUTS_PER_PEGOUT_TX,
                    expectedOutputValues
                );
                assertRetiringFederationStillPresent();

                int remainingUtxosCount = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX;
                assertRetiringUtxosCount(remainingUtxosCount);

                // Act - second call: consumes the remaining UTXO, whose value is below the MTMU threshold
                long secondExecutionBlockNumber = executionBlockNumber + 1;
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber);
                updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
                bridgeSupport.updateCollections(updateCollectionsTransaction);
                bridgeStorageProvider.save();

                // Assert - second call
                assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
                    retiringFederation,
                    retiringUtxos,
                    TWO_MIGRATION_TXS_COUNT,
                    remainingUtxosCount
                );
                assertRetiringFederationStillPresent();
                assertNoRemainingRetiringUtxos();

                // Act - third call: no funds left to migrate
                setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber + 1);
                bridgeSupport.updateCollections(buildUpdateCollectionsTransaction(2));

                // Assert - third call
                assertMigrationTxCount(TWO_MIGRATION_TXS_COUNT, ALL_ACTIVATIONS);
                assertRetiringFederationCleared();
            }
        }

        private void assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpected(
            Federation retiringFederation,
            List<UTXO> retiringFederationUtxos,
            int expectedMigrationTxCount,
            int expectedInputCount
        ) throws IOException {
            assertMigrationTxCount(expectedMigrationTxCount, ALL_ACTIVATIONS);

            PegoutsWaitingForConfirmations.Entry migrationEntry = getLastMigrationEntryAdded(ALL_ACTIVATIONS);
            BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
            List<Coin> outpointValues = extractOutpointValues(migrationTransaction);
            List<UTXO> selectedUtxos = getSelectedUtxos(migrationTransaction, retiringFederationUtxos);
            Coin totalAmountMigrated = getTotalValue(selectedUtxos);

            assertReleaseWasSettled(
                repository,
                bridgeStorageProvider,
                federationStorageProvider,
                federationSupport,
                logs,
                migrationEntry.getPegoutCreationRskBlockNumber(),
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationTransaction,
                outpointValues,
                totalAmountMigrated
            );

            assertBtcTxVersionIs2(migrationTransaction);
            assertReleaseTxInputsP2shP2wshErp(
                migrationTransaction,
                retiringFederation.getRedeemScript(),
                retiringFederationUtxos,
                selectedUtxos,
                expectedInputCount
            );
            assertMigrationTxWithOneOutput(migrationTransaction, selectedUtxos);
            assertMigrationReleaseTxSizeIsBelowStandardSizeAllowed(retiringFederation, migrationTransaction, ALL_ACTIVATIONS);
        }

        private void assertLastMigrationTxAddedWithOneOutputWasBuiltAsExpectedForVETIVER(
            Federation retiringFederation,
            List<UTXO> retiringFederationUtxos,
            int expectedMigrationTxCount,
            int expectedInputCount
        ) throws IOException {
            assertMigrationTxCount(expectedMigrationTxCount, VETIVER_ACTIVATIONS);

            PegoutsWaitingForConfirmations.Entry migrationEntry = getLastMigrationEntryAdded(VETIVER_ACTIVATIONS);
            BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
            List<Coin> outpointValues = extractOutpointValues(migrationTransaction);
            List<UTXO> selectedUtxos = getSelectedUtxos(migrationTransaction, retiringFederationUtxos);
            Coin totalAmountMigrated = getTotalValue(selectedUtxos);

            assertReleaseWasSettledForVetiver(
                repository,
                bridgeStorageProvider,
                federationSupport,
                logs,
                migrationEntry.getPegoutCreationRskBlockNumber(),
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationTransaction,
                outpointValues,
                totalAmountMigrated
            );

            assertBtcTxVersionIs2(migrationTransaction);
            assertReleaseTxInputsP2shP2wshErp(
                migrationTransaction,
                retiringFederation.getRedeemScript(),
                retiringFederationUtxos,
                selectedUtxos,
                expectedInputCount
            );
            assertMigrationTxWithOneOutput(migrationTransaction, selectedUtxos);
            assertMigrationReleaseTxSizeIsBelowStandardSizeAllowed(retiringFederation, migrationTransaction, VETIVER_ACTIVATIONS);
        }

        private void assertLastMigrationTxAddedWithMultipleOutputsWasBuiltAsExpected(
            Federation retiringFederation,
            List<UTXO> retiringFederationUtxos,
            int expectedMigrationTxCount,
            int expectedInputCount,
            List<Coin> expectedOutputValues
        ) throws IOException {
            assertMigrationTxCount(expectedMigrationTxCount, ALL_ACTIVATIONS);

            PegoutsWaitingForConfirmations.Entry migrationEntry = getLastMigrationEntryAdded(ALL_ACTIVATIONS);
            BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
            List<Coin> outpointValues = extractOutpointValues(migrationTransaction);
            List<UTXO> selectedUtxos = getSelectedUtxos(migrationTransaction, retiringFederationUtxos);
            Coin totalAmountMigrated = getTotalValue(selectedUtxos);

            assertReleaseWasSettled(
                repository,
                bridgeStorageProvider,
                federationStorageProvider,
                federationSupport,
                logs,
                migrationEntry.getPegoutCreationRskBlockNumber(),
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationTransaction,
                outpointValues,
                totalAmountMigrated
            );

            assertBtcTxVersionIs2(migrationTransaction);
            assertReleaseTxInputsP2shP2wshErp(
                migrationTransaction,
                retiringFederation.getRedeemScript(),
                retiringFederationUtxos,
                selectedUtxos,
                expectedInputCount
            );
            assertMigrationTxWithMultipleOutputs(
                migrationTransaction,
                expectedOutputValues,
                federationSupport.getActiveFederationAddress(),
                NETWORK_PARAMETERS
            );
            assertMigrationReleaseTxSizeIsBelowStandardSizeAllowed(retiringFederation, migrationTransaction, ALL_ACTIVATIONS);
        }

        private List<Coin> buildEvenlyDistributedExpectedOutputValues(Coin migratedAmount) {
            int maxOutputsPerMigrationTransaction = BRIDGE_CONSTANTS.getMaxOutputsPerMigrationTransaction();
            Coin[] valueDistribution = migratedAmount.divideAndRemainder(maxOutputsPerMigrationTransaction);
            Coin valuePerOutput = valueDistribution[0];
            Coin valueRemainder = valueDistribution[1];

            List<Coin> expectedOutputValues = new ArrayList<>();
            for (int i = 0; i < maxOutputsPerMigrationTransaction - 1; i++) {
                expectedOutputValues.add(valuePerOutput);
            }
            expectedOutputValues.add(valuePerOutput.add(valueRemainder));
            return expectedOutputValues;
        }
    }

    @Nested
    class P2shErpFederationTest {
        // From Reed on, new federations are segwit. This means that for lovell activations, only legacy feds exist,
        // and that a legacy retiring fed and a segwit active one happens just in reed.
        private static final ActivationConfig.ForBlock LOVELL_ACTIVATIONS = ActivationConfigsForTest.lovell700().forBlock(0L);
        private static final ActivationConfig.ForBlock REED_ACTIVATIONS = ActivationConfigsForTest.reed800().forBlock(0L);

        private final Federation retiringFederation = P2shErpFederationBuilder.builder().build();
        private final Federation activeFederation = P2shErpFederationBuilder.builder()
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
            .withMembersBtcPublicKeys(getActiveMemberKeys(9))
            .build();
        private final Script flyoverRedeemScript = FlyoverRedeemScriptBuilderImpl.builder().of(
            FLYOVER_DERIVATION_HASH,
            retiringFederation.getRedeemScript()
        );
        private final Script flyoverOutputScript = PegUtils.getFlyoverFederationOutputScript(flyoverRedeemScript, retiringFederation.getFormatVersion());
        private final UTXO flyoverUtxo = UTXOBuilder.builder()
            .withValue(Coin.COIN)
            .withScriptPubKey(flyoverOutputScript)
            .withTransactionHash(BTC_TX_HASH_FLYOVER_UTXO)
            .build();

        @Test
        void updateCollections_duringMigration_preRSKIP455_withManyMinNonDustRetiringUtxos_whenMigrationBuildFails_shouldThrowIllegalStateException() throws IOException {
            // Arrange
            int numberOfUtxos = 5;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(MIN_NON_DUST_VALUE_FOR_P2SH_OUTPUT_SCRIPT)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));

            long executionBlockNumber = duringMigrationBlockNumber(LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act & Assert
            assertThrows(IllegalStateException.class,
                () -> bridgeSupport.updateCollections(updateCollectionsTransaction));
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(retiringUtxos.size());
        }

        @Test
        void updateCollections_duringMigration_preRSKIP455_withMoreUtxosThanMaxInputs_shouldCreateAMigrationTxEachTime() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = duringMigrationBlockNumber(LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(executionBlockNumber);
            setUpFlyoverUtxoInStorage(flyoverUtxo, flyoverOutputScript, retiringFederation, bridgeStorageProvider, FLYOVER_DERIVATION_HASH);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                MAX_INPUTS_PER_PEGOUT_TX_LEGACY
            );
            assertRetiringFederationStillPresent();

            int remainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX_LEGACY;
            assertRetiringUtxosCount(remainingUtxos);

            // Act
            long secondExecutionBlockNumber = executionBlockNumber + 1;
            setUpBridgeAndFederationSupportForExecutionBlock(secondExecutionBlockNumber, LOVELL_ACTIVATIONS);
            updateCollectionsTransaction = buildUpdateCollectionsTransaction(1);
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
                retiringFederation,
                retiringUtxos,
                TWO_MIGRATION_TXS_COUNT,
                retiringUtxos.size()
            );
            assertRetiringFederationStillPresent();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withOneSpendableRetiringUtxo_shouldCreateMigrationTxAndClearRetiringFed() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .build()
            );

            long executionBlockNumber = pastMigrationBlockNumber(LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                retiringUtxos.size()
            );
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withManySpendableRetiringUtxos_shouldCreateMigrationTxAndClearRetiringFed() throws IOException {
            // Arrange
            int numberOfUtxos = 2;
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(numberOfUtxos, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = pastMigrationBlockNumber(LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(executionBlockNumber);
            setUpFlyoverUtxoInStorage(flyoverUtxo, flyoverOutputScript, retiringFederation, bridgeStorageProvider, FLYOVER_DERIVATION_HASH);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                retiringUtxos.size()
            );
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP455_withMoreUtxosThanMaxInputs_shouldCreateLastMigrationTxWithMaxInputsAndClearRetiringFedEvenIfUtxosRemain() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(MAX_INPUTS_PER_PEGOUT_TX_LEGACY, i -> createHash(i + 1));
            retiringUtxos.add(flyoverUtxo);

            long executionBlockNumber = pastMigrationBlockNumber(LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(executionBlockNumber);
            setUpFlyoverUtxoInStorage(flyoverUtxo, flyoverOutputScript, retiringFederation, bridgeStorageProvider, FLYOVER_DERIVATION_HASH);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
                retiringFederation,
                retiringUtxos,
                ONE_MIGRATION_TX_COUNT,
                MAX_INPUTS_PER_PEGOUT_TX_LEGACY
            );
            assertRetiringFederationCleared();

            int expectedRemainingUtxos = retiringUtxos.size() - MAX_INPUTS_PER_PEGOUT_TX_LEGACY;
            assertRetiringUtxosCount(expectedRemainingUtxos);
        }

        private void setUpBridgeAndFederationSupportForExecutionBlockForLOVELL(long executionBlockNumber) {
            bridgeStorageProvider = new BridgeStorageProvider(repository, NETWORK_PARAMETERS, LOVELL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, LOVELL_ACTIVATIONS);
        }

        private void setUpBridgeAndFederationSupportForExecutionBlockForREED(long executionBlockNumber) {
            bridgeStorageProvider = new BridgeStorageProvider(repository, NETWORK_PARAMETERS, REED_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, REED_ACTIVATIONS);
        }

        private static int getExpectedInputCountInTxForLOVELL(int remainingExpectedInputs) {
            int maxInputsPerPegoutTx = BRIDGE_CONSTANTS.getMaxInputsPerMigrationTransaction(LOVELL_ACTIVATIONS);
            return Math.min(maxInputsPerPegoutTx, remainingExpectedInputs);
        }

        private void assertMigrationTransactionsBetweenP2shErpFedsWereBuiltAsExpectedForLOVELL(
            Federation retiringFederation,
            List<UTXO> retiringFederationUtxos,
            int expectedMigrationTxCount,
            int expectedTotalInputCount
        ) throws IOException {
            assertMigrationTxCount(expectedMigrationTxCount, LOVELL_ACTIVATIONS);

            List<PegoutsWaitingForConfirmations.Entry> migrationEntries = getMigrationEntriesSortedByCreationAndInputsCount(LOVELL_ACTIVATIONS);
            List<UTXO> migratedUtxos = new ArrayList<>();
            int remainingExpectedInputs = expectedTotalInputCount;
            for (PegoutsWaitingForConfirmations.Entry migrationEntry : migrationEntries) {
                BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
                assertBtcTxVersionIs2(migrationTransaction);

                int expectedInputCountInTx = getExpectedInputCountInTxForLOVELL(remainingExpectedInputs);
                List<UTXO> selectedUtxosInTx = getSelectedUtxos(migrationTransaction, retiringFederationUtxos);
                assertReleaseTxInputsP2shErp(
                    migrationTransaction,
                    expectedInputCountInTx,
                    retiringFederation.getRedeemScript(),
                    retiringFederationUtxos,
                    selectedUtxosInTx
                );

                List<Coin> outpointValues = extractOutpointValues(migrationTransaction);
                assertReleaseWasSettledForLovell(
                    bridgeStorageProvider,
                    federationSupport,
                    logs,
                    migrationEntry.getPegoutCreationRskBlockNumber(),
                    migrationEntry.getPegoutCreationRskTxHash(),
                    migrationTransaction,
                    outpointValues,
                    getTotalValue(selectedUtxosInTx)
                );

                migratedUtxos.addAll(selectedUtxosInTx);
                assertMigrationTxWithOneOutput(migrationTransaction, selectedUtxosInTx);
                remainingExpectedInputs -= expectedInputCountInTx;
            }
            assertAllExpectedInputsWereIncluded(remainingExpectedInputs);
            assertExpectedUtxosWereMigrated(migratedUtxos, retiringFederationUtxos, expectedTotalInputCount);
        }

        @Test
        void updateCollections_duringMigration_fromP2shErpRetiringFedToP2shP2wshErpActiveFed_shouldCreateMigrationTxToSegwitFed() throws IOException {
            // Arrange
            Federation segwitActiveFederation = P2shP2wshErpFederationBuilder.builder()
                .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
                .withMembersBtcPublicKeys(getActiveMemberKeys(20))
                .build();
            List<UTXO> retiringUtxos = List.of(
                UTXOBuilder.builder()
                    .withValue(Coin.COIN)
                    .withScriptPubKey(retiringFederation.getP2SHScript())
                    .build()
            );

            long executionBlockNumber = duringMigrationBlockNumber(REED_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForREED(executionBlockNumber);
            setUpActiveAndRetiringFederations(segwitActiveFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);
            bridgeStorageProvider.save();

            // Assert
            assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, REED_ACTIVATIONS);
            PegoutsWaitingForConfirmations.Entry migrationEntry = getLastMigrationEntryAdded(REED_ACTIVATIONS);
            BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
            assertReleaseTxInputsP2shErp(
                migrationTransaction,
                retiringUtxos.size(),
                retiringFederation.getRedeemScript(),
                retiringUtxos,
                retiringUtxos
            );
            List<Coin> outpointValues = extractOutpointValues(migrationTransaction);
            assertReleaseWasSettledForReed(
                repository,
                bridgeStorageProvider,
                federationSupport,
                logs,
                migrationEntry.getPegoutCreationRskBlockNumber(),
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationTransaction,
                outpointValues,
                getTotalValue(retiringUtxos)
            );
            assertMigrationTxWithOneOutput(migrationTransaction, retiringUtxos);
        }
    }

    @Nested
    class StandardMultisigFederationTest {

        private static final ActivationConfig.ForBlock IRIS_ACTIVATIONS = ActivationConfigsForTest.iris300().forBlock(0L);
        private final Federation retiringFederation = StandardMultiSigFederationBuilder.builder().build();
        private final Federation activeFederation = StandardMultiSigFederationBuilder.builder()
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
            .withMembersBtcPublicKeys(getActiveMemberKeys(9))
            .build();
        private final Script flyoverRedeemScript = FlyoverRedeemScriptBuilderImpl.builder().of(
            FLYOVER_DERIVATION_HASH,
            retiringFederation.getRedeemScript()
        );
        private final Script flyoverOutputScript = PegUtils.getFlyoverFederationOutputScript(flyoverRedeemScript, retiringFederation.getFormatVersion());
        private final UTXO flyoverUtxo = UTXOBuilder.builder()
            .withValue(Coin.COIN)
            .withScriptPubKey(flyoverOutputScript)
            .withTransactionHash(BTC_TX_HASH_FLYOVER_UTXO)
            .build();

        @Test
        void updateCollections_duringMigration_preRSKIP294_withMoreUtxosThanMaxInputs_shouldUseAllRetiringUtxos() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

            long executionBlockNumber = duringMigrationBlockNumber(IRIS_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForIRIS(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertMigrationTransactionBetweenStandardMultisigFedsWasBuiltAsExpectedForIRIS(
                retiringFederation,
                retiringUtxos,
                retiringUtxos.size()
            );
            assertRetiringFederationStillPresent();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP294_withMoreUtxosThanMaxInputs_shouldUseAllRetiringUtxos() throws IOException {
            // Arrange
            List<UTXO> retiringUtxos = UTXOBuilder.builder()
                .withValue(Coin.COIN)
                .withScriptPubKey(retiringFederation.getP2SHScript())
                .buildMany(ABOVE_MAX_INPUTS_PER_PEGOUT_TX, i -> createHash(i + 1));

            long executionBlockNumber = pastMigrationBlockNumber(IRIS_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlockForIRIS(executionBlockNumber);
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringUtxos);

            // Act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // Assert
            assertMigrationTransactionBetweenStandardMultisigFedsWasBuiltAsExpectedForIRIS(
                retiringFederation,
                retiringUtxos,
                ABOVE_MAX_INPUTS_PER_PEGOUT_TX
            );
            assertRetiringFederationCleared();
            assertNoRemainingRetiringUtxos();
        }

        private void setUpBridgeAndFederationSupportForExecutionBlockForIRIS(long executionBlockNumber) {
            bridgeStorageProvider = new BridgeStorageProvider(repository, NETWORK_PARAMETERS, IRIS_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, IRIS_ACTIVATIONS);
        }

        private void assertMigrationTransactionBetweenStandardMultisigFedsWasBuiltAsExpectedForIRIS(
            Federation retiringFederation,
            List<UTXO> retiringFederationUtxos,
            int expectedInputCount
        ) throws IOException {
            assertOneMigrationTxCountForIRIS();

            PegoutsWaitingForConfirmations.Entry migrationEntry = getMigrationEntryForIRIS();
            BtcTransaction migrationTransaction = migrationEntry.getBtcTransaction();
            assertBtcTxVersionIs1(migrationTransaction);
            List<UTXO> selectedUtxos = getSelectedUtxos(migrationTransaction, retiringFederationUtxos);
            assertReleaseTxInputsStandardMultisig(
                migrationTransaction,
                expectedInputCount,
                retiringFederation.getRedeemScript(),
                retiringFederationUtxos,
                selectedUtxos
            );

            assertPegoutWasAddedToPegoutsWaitingForConfirmations(
                bridgeStorageProvider.getPegoutsWaitingForConfirmations(),
                migrationTransaction.getHash(),
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationEntry.getPegoutCreationRskBlockNumber(),
                IRIS_ACTIVATIONS
            );
            assertLogReleaseRequested(
                logs,
                migrationEntry.getPegoutCreationRskTxHash(),
                migrationTransaction.getHash(),
                getTotalValue(selectedUtxos)
            );

            assertMigrationTxWithOneOutput(migrationTransaction, selectedUtxos);
            assertExpectedUtxosWereMigrated(selectedUtxos, retiringFederationUtxos, expectedInputCount);
        }

        private void assertOneMigrationTxCountForIRIS() throws IOException {
            assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, IRIS_ACTIVATIONS);
        }

        private PegoutsWaitingForConfirmations.Entry getMigrationEntryForIRIS() throws IOException {
            return bridgeStorageProvider.getPegoutsWaitingForConfirmations()
                .getEntries(IRIS_ACTIVATIONS)
                .iterator()
                .next();
        }
    }

    @Nested
    class MigrationWithCoinbaseUtxo {
        private static final int COINBASE_MATURITY_IN_BTC_BLOCKS = 100;
        private static final int BTC_TX_HEIGHT = BRIDGE_CONSTANTS.getBtcHeightWhenPegoutTxIndexActivates()
            + BRIDGE_CONSTANTS.getPegoutTxIndexGracePeriodInBtcBlocks();
        // on testnet a coinbase is registered with fewer confirmations than it needs to mature
        private static final BridgeConstants TESTNET_BRIDGE_CONSTANTS = BridgeTestNetConstants.getInstance();
        private static final FederationConstants TESTNET_FEDERATION_CONSTANTS = TESTNET_BRIDGE_CONSTANTS.getFederationConstants();
        private static final NetworkParameters TESTNET_NETWORK_PARAMETERS = TESTNET_BRIDGE_CONSTANTS.getBtcParams();
        private static final int TESTNET_BTC_TX_HEIGHT = TESTNET_BRIDGE_CONSTANTS.getBtcHeightWhenPegoutTxIndexActivates()
            + TESTNET_BRIDGE_CONSTANTS.getPegoutTxIndexGracePeriodInBtcBlocks();

        private final List<BtcECKey> retiringFederationKeys = BitcoinTestUtils.getBtcEcKeys(9, "retiring");
        private final List<BtcECKey> activeFederationKeys = BitcoinTestUtils.getBtcEcKeys(9, "active");
        private final Federation retiringFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(retiringFederationKeys)
            .build();
        private final Federation activeFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(activeFederationKeys)
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
            .build();
        private final Federation testnetRetiringFederation = P2shP2wshErpFederationBuilder.builder()
            .withNetworkParameters(TESTNET_NETWORK_PARAMETERS)
            .withMembersBtcPublicKeys(retiringFederationKeys)
            .build();
        private final Federation testnetActiveFederation = P2shP2wshErpFederationBuilder.builder()
            .withNetworkParameters(TESTNET_NETWORK_PARAMETERS)
            .withMembersBtcPublicKeys(activeFederationKeys)
            .withCreationBlockNumber(ACTIVE_FEDERATION_CREATION_BLOCK)
            .build();
        private final BtcECKey senderKey = BitcoinTestUtils.getBtcEcKeyFromSeed("coinbaseSender");
        private final Coin valueToRetiringFed = Coin.COIN;
        // the retiring federation starts without UTXOs, the coinbase one is added when registering it
        private final List<UTXO> retiringFederationUtxos = List.of();

        private BtcBlockStoreWithCache btcBlockStore;
        private BtcTransaction coinbaseTx;

        // on mainnet a coinbase is always registered with the confirmations it needs to mature
        @Test
        void updateCollections_duringMigration_preRSKIP643_withCoinbaseUtxo_shouldNotMigrateIt() throws Exception {
            // arrange
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringFederationUtxos);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(duringMigrationBlockNumber(VETIVER_ACTIVATIONS));
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, BRIDGE_CONSTANTS, bridgeStorageProvider, VETIVER_ACTIVATIONS);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(NETWORK_PARAMETERS, BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, retiringFederation.getAddress());
            registerCoinbasePegin(BRIDGE_CONSTANTS, BTC_TX_HEIGHT);

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxCount(NO_MIGRATION_TXS_COUNT, VETIVER_ACTIVATIONS);
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(1);
        }

        @Test
        void updateCollections_pastMigrationAge_preRSKIP643_withOnlyCoinbaseUtxo_shouldClearRetiringFed() throws Exception {
            // arrange
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringFederationUtxos);
            setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(duringMigrationBlockNumber(VETIVER_ACTIVATIONS));
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, BRIDGE_CONSTANTS, bridgeStorageProvider, VETIVER_ACTIVATIONS);
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(NETWORK_PARAMETERS, BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, retiringFederation.getAddress());
            registerCoinbasePegin(BRIDGE_CONSTANTS, BTC_TX_HEIGHT);

            // before RSKIP643 a coinbase UTXO is never spendable, so the retiring wallet balance leaves it out,
            // the federation looks empty and is cleared together with that UTXO
            setUpBridgeAndFederationSupportForExecutionBlock(pastMigrationBlockNumber(VETIVER_ACTIVATIONS), VETIVER_ACTIVATIONS);

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxCount(NO_MIGRATION_TXS_COUNT, VETIVER_ACTIVATIONS);
            assertRetiringFederationCleared();
        }

        @Test
        void updateCollections_duringMigration_withCoinbaseUtxo_shouldMigrateIt() throws Exception {
            // arrange
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringFederationUtxos);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(duringMigrationBlockNumber());
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(NETWORK_PARAMETERS, BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, retiringFederation.getAddress());
            registerCoinbasePegin(BRIDGE_CONSTANTS, BTC_TX_HEIGHT);

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxSpendsOnlyCoinbaseUtxo();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_withCoinbaseUtxo_shouldMigrateItWithoutClearingRetiringFed() throws Exception {
            // arrange
            setUpActiveAndRetiringFederations(activeFederation, retiringFederation, retiringFederationUtxos);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(duringMigrationBlockNumber());
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(NETWORK_PARAMETERS, BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, retiringFederation.getAddress());
            registerCoinbasePegin(BRIDGE_CONSTANTS, BTC_TX_HEIGHT);

            setUpBridgeAndFederationSupportForExecutionBlock(pastMigrationBlockNumber());

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxSpendsOnlyCoinbaseUtxo();
            assertNoRemainingRetiringUtxos();
            assertRetiringFederationStillPresent();
        }

        @Test
        void updateCollections_duringMigration_onTestnet_withImmatureCoinbaseUtxo_shouldNotMigrateIt() throws Exception {
            // arrange
            bridgeStorageProvider = new BridgeStorageProvider(repository, TESTNET_NETWORK_PARAMETERS, ALL_ACTIVATIONS);
            setUpActiveAndRetiringFederations(testnetActiveFederation, testnetRetiringFederation, retiringFederationUtxos);
            btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(TESTNET_NETWORK_PARAMETERS, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, TESTNET_BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                duringMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(TESTNET_NETWORK_PARAMETERS, TESTNET_BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, testnetRetiringFederation.getAddress());
            registerCoinbasePegin(TESTNET_BRIDGE_CONSTANTS, TESTNET_BTC_TX_HEIGHT);

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertNoMigrationTxCreated();
            assertRetiringFederationStillPresent();
            assertRetiringUtxosCount(1);
        }

        @Test
        void updateCollections_duringMigration_onTestnet_withCoinbaseUtxoThatMatured_shouldMigrateIt() throws Exception {
            // arrange
            bridgeStorageProvider = new BridgeStorageProvider(repository, TESTNET_NETWORK_PARAMETERS, ALL_ACTIVATIONS);
            setUpActiveAndRetiringFederations(testnetActiveFederation, testnetRetiringFederation, retiringFederationUtxos);
            btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(TESTNET_NETWORK_PARAMETERS, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, TESTNET_BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                duringMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(TESTNET_NETWORK_PARAMETERS, TESTNET_BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, testnetRetiringFederation.getAddress());
            registerCoinbasePegin(TESTNET_BRIDGE_CONSTANTS, TESTNET_BTC_TX_HEIGHT);
            setBtcChainHead(btcBlockStore, TESTNET_BTC_TX_HEIGHT + COINBASE_MATURITY_IN_BTC_BLOCKS - 1, TESTNET_NETWORK_PARAMETERS);

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxSpendsOnlyCoinbaseUtxo();
            assertNoRemainingRetiringUtxos();
        }

        @Test
        void updateCollections_pastMigrationAge_onTestnet_withOnlyImmatureCoinbaseUtxo_shouldClearRetiringFed() throws Exception {
            // arrange
            bridgeStorageProvider = new BridgeStorageProvider(repository, TESTNET_NETWORK_PARAMETERS, ALL_ACTIVATIONS);
            setUpActiveAndRetiringFederations(testnetActiveFederation, testnetRetiringFederation, retiringFederationUtxos);
            btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(TESTNET_NETWORK_PARAMETERS, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, TESTNET_BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                duringMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(TESTNET_NETWORK_PARAMETERS, TESTNET_BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, testnetRetiringFederation.getAddress());
            registerCoinbasePegin(TESTNET_BRIDGE_CONSTANTS, TESTNET_BTC_TX_HEIGHT);

            // the retiring wallet balance leaves out the immature coinbase UTXO, so the federation
            // looks empty and is cleared together with that UTXO
            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                pastMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertNoMigrationTxCreated();
            assertRetiringFederationCleared();
        }

        @Test
        void updateCollections_pastMigrationAge_onTestnet_withCoinbaseUtxoThatMatured_shouldMigrateItWithoutClearingRetiringFed() throws Exception {
            // arrange
            bridgeStorageProvider = new BridgeStorageProvider(repository, TESTNET_NETWORK_PARAMETERS, ALL_ACTIVATIONS);
            setUpActiveAndRetiringFederations(testnetActiveFederation, testnetRetiringFederation, retiringFederationUtxos);
            btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(TESTNET_NETWORK_PARAMETERS, 100, 100);
            btcBlockStore = btcBlockStoreFactory.newInstance(repository, TESTNET_BRIDGE_CONSTANTS, bridgeStorageProvider, ALL_ACTIVATIONS);
            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                duringMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );
            coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(TESTNET_NETWORK_PARAMETERS, TESTNET_BTC_TX_HEIGHT, senderKey);
            coinbaseTx.addOutput(valueToRetiringFed, testnetRetiringFederation.getAddress());
            registerCoinbasePegin(TESTNET_BRIDGE_CONSTANTS, TESTNET_BTC_TX_HEIGHT);
            setBtcChainHead(btcBlockStore, TESTNET_BTC_TX_HEIGHT + COINBASE_MATURITY_IN_BTC_BLOCKS - 1, TESTNET_NETWORK_PARAMETERS);

            setUpBridgeAndFederationSupportForExecutionBlock(
                TESTNET_BRIDGE_CONSTANTS,
                pastMigrationBlockNumber(TESTNET_FEDERATION_CONSTANTS, ALL_ACTIVATIONS),
                ALL_ACTIVATIONS
            );

            // act
            bridgeSupport.updateCollections(updateCollectionsTransaction);

            // assert
            assertMigrationTxSpendsOnlyCoinbaseUtxo();
            assertNoRemainingRetiringUtxos();
            assertRetiringFederationStillPresent();
        }

        private void assertMigrationTxSpendsOnlyCoinbaseUtxo() throws IOException {
            assertMigrationTxCount(ONE_MIGRATION_TX_COUNT, ALL_ACTIVATIONS);
            BtcTransaction migrationTx = getLastMigrationEntryAdded(ALL_ACTIVATIONS).getBtcTransaction();
            assertEquals(1, migrationTx.getInputs().size());
            assertEquals(coinbaseTx.getHash(), migrationTx.getInput(0).getOutpoint().getHash());
        }

        private void registerCoinbasePegin(BridgeConstants bridgeConstants, int btcTxHeight) throws Exception {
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
    }

    private static void assertAllExpectedInputsWereIncluded(int remainingExpectedInputs) {
        assertEquals(0, remainingExpectedInputs);
    }

    private List<PegoutsWaitingForConfirmations.Entry> getMigrationEntriesSortedByCreationAndInputsCount(ActivationConfig.ForBlock activations) throws IOException {
        return bridgeStorageProvider.getPegoutsWaitingForConfirmations()
            .getEntries(activations)
            .stream()
            .sorted(Comparator
                .comparing(PegoutsWaitingForConfirmations.Entry::getPegoutCreationRskBlockNumber)
                .thenComparing(
                    entry -> entry.getBtcTransaction().getInputs().size(),
                    Comparator.reverseOrder()
                )
            ).toList();
    }

    private PegoutsWaitingForConfirmations.Entry getLastMigrationEntryAdded(ActivationConfig.ForBlock activations) throws IOException {
        List<PegoutsWaitingForConfirmations.Entry> migrationEntries = getMigrationEntriesSortedByCreationAndInputsCount(activations);
        return migrationEntries.get(migrationEntries.size() - 1);
    }

    private void assertExpectedUtxosWereMigrated(
        List<UTXO> migratedUtxos,
        List<UTXO> retiringFederationUtxos,
        int expectedTotalInputCount
    ) {
        assertEquals(expectedTotalInputCount, migratedUtxos.size());
        assertTrue(retiringFederationUtxos.containsAll(migratedUtxos));
        assertEquals(migratedUtxos.size(), migratedUtxos.stream().distinct().count());
    }

    private void assertMigrationTxWithOneOutput(BtcTransaction migrationTransaction, List<UTXO> migratedUtxos) {
        Coin migratedAmount = getTotalValue(migratedUtxos);
        ReleaseTransactionAssertions.assertOneMigrationTxOutput(
            migrationTransaction,
            migratedAmount,
            federationSupport.getActiveFederationAddress(),
            NETWORK_PARAMETERS
        );
    }

    private static Coin getTotalValue(List<UTXO> selectedUtxos) {
        return selectedUtxos.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
    }

    private void setUpHighFeePerKb() {
        Coin highFeePerKb = Coin.COIN.multiply(2);
        setUpFeePerKb(highFeePerKb);
    }

    private void setUpBridgeAndFederationSupportForExecutionBlock(long executionBlockNumber) {
        setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, ALL_ACTIVATIONS);
    }

    private void setUpBridgeAndFederationSupportForExecutionBlockForVETIVER(long executionBlockNumber) {
        bridgeStorageProvider = new BridgeStorageProvider(repository, NETWORK_PARAMETERS, VETIVER_ACTIVATIONS);
        setUpBridgeAndFederationSupportForExecutionBlock(executionBlockNumber, VETIVER_ACTIVATIONS);
    }

    private void setUpBridgeAndFederationSupportForExecutionBlock(long executionBlockNumber, ActivationConfig.ForBlock activations) {
        setUpBridgeAndFederationSupportForExecutionBlock(BRIDGE_CONSTANTS, executionBlockNumber, activations);
    }

    private void setUpBridgeAndFederationSupportForExecutionBlock(
        BridgeConstants bridgeConstants,
        long executionBlockNumber,
        ActivationConfig.ForBlock activations
    ) {
        org.ethereum.core.Block executionBlock = new BlockGenerator().createBlock(executionBlockNumber, 1);

        federationSupport = FederationSupportBuilder.builder()
            .withFederationConstants(bridgeConstants.getFederationConstants())
            .withFederationStorageProvider(federationStorageProvider)
            .withRskExecutionBlock(executionBlock)
            .withActivations(activations)
            .build();

        BridgeEventLogger bridgeEventLogger = new BridgeEventLoggerImpl(bridgeConstants, activations, logs);

        bridgeSupport = BridgeSupportBuilder.builder()
            .withBridgeConstants(bridgeConstants)
            .withProvider(bridgeStorageProvider)
            .withRepository(repository)
            .withExecutionBlock(executionBlock)
            .withActivations(activations)
            .withFederationSupport(federationSupport)
            .withFeePerKbSupport(feePerKbSupport)
            .withEventLogger(bridgeEventLogger)
            .withBtcBlockStoreFactory(btcBlockStoreFactory)
            .withBtcLockSenderProvider(new BtcLockSenderProvider())
            .withPeginInstructionsProvider(new PeginInstructionsProvider())
            .build();
    }

    private void setUpActiveFederation(Federation activeFederation) {
        federationStorageProvider.setNewFederation(activeFederation);
    }

    private void setUpActiveAndRetiringFederations(
        Federation activeFederation,
        Federation retiringFederation,
        List<UTXO> retiringUtxos
    ) {
        federationStorageProvider.setNewFederation(activeFederation);
        federationStorageProvider.setOldFederation(retiringFederation);
        bridgeStorageAccessor.saveToRepository(
            OLD_FEDERATION_BTC_UTXOS_KEY.getKey(),
            retiringUtxos,
            BridgeSerializationUtils::serializeUTXOList
        );
    }

    private long blockNumberBeforeMigrationBegins() {
        return blockNumberBeforeMigrationBegins(ALL_ACTIVATIONS);
    }

    private long blockNumberBeforeMigrationBegins(ActivationConfig.ForBlock activations) {
        return blockNumberBeforeMigrationBegins(FEDERATION_CONSTANTS, activations);
    }

    private long blockNumberBeforeMigrationBegins(FederationConstants federationConstants, ActivationConfig.ForBlock activations) {
        long activationAge = federationConstants.getFederationActivationAge(activations);
        return ACTIVE_FEDERATION_CREATION_BLOCK +
            activationAge +
            federationConstants.getFundsMigrationAgeSinceActivationBegin();
    }

    private long duringMigrationBlockNumber() {
        return duringMigrationBlockNumber(ALL_ACTIVATIONS);
    }

    private long duringMigrationBlockNumber(ActivationConfig.ForBlock activations) {
        return duringMigrationBlockNumber(FEDERATION_CONSTANTS, activations);
    }

    private long duringMigrationBlockNumber(FederationConstants federationConstants, ActivationConfig.ForBlock activations) {
        return blockNumberBeforeMigrationBegins(federationConstants, activations) + 1;
    }

    private long pastMigrationBlockNumber() {
        return pastMigrationBlockNumber(ALL_ACTIVATIONS);
    }

    private long pastMigrationBlockNumber(ActivationConfig.ForBlock activations) {
        return pastMigrationBlockNumber(FEDERATION_CONSTANTS, activations);
    }

    private long pastMigrationBlockNumber(FederationConstants federationConstants, ActivationConfig.ForBlock activations) {
        long migrationPeriodDuration = federationConstants.getFundsMigrationAgeSinceActivationEnd(activations) -
            federationConstants.getFundsMigrationAgeSinceActivationBegin();
        return blockNumberBeforeMigrationBegins(federationConstants, activations) + migrationPeriodDuration;
    }

    private List<UTXO> getSelectedUtxos(BtcTransaction migrationTransaction, List<UTXO> federationUtxos) {
        return migrationTransaction.getInputs()
            .stream()
            .map(input -> federationUtxos.stream()
                .filter(utxo -> utxo.getHash().equals(input.getOutpoint().getHash()) &&
                    utxo.getIndex() == input.getOutpoint().getIndex())
                .findFirst()
                .orElseThrow())
            .toList();
    }

    private void assertMigrationTxCount(int expectedCount, ActivationConfig.ForBlock activations) throws IOException {
        assertEquals(expectedCount, bridgeStorageProvider.getPegoutsWaitingForConfirmations().getEntries(activations).size());
    }

    private void assertNoMigrationTxCreated() throws IOException {
        assertMigrationTxCount(0, ALL_ACTIVATIONS);
    }

    private void assertRetiringFederationStillPresent() {
        assertTrue(federationSupport.getRetiringFederation().isPresent());
    }

    private void assertRetiringFederationCleared() {
        assertTrue(federationSupport.getRetiringFederation().isEmpty());
    }

    private void assertRetiringUtxosCount(int expectedCount) {
        assertEquals(expectedCount, federationStorageProvider.getOldFederationBtcUTXOs().size());
    }

    private void assertNoRemainingRetiringUtxos() {
        assertEquals(0, federationStorageProvider.getOldFederationBtcUTXOs().size());
    }

    private List<BtcECKey> getActiveMemberKeys(int numberOfMembers) {
        String[] memberSeeds = new String[numberOfMembers];
        for (int i = 0; i < numberOfMembers; i++) {
            memberSeeds[i] = String.format("newActiveMember-%s", i);
        }
        return getBtcEcKeysFromSeeds(memberSeeds, true);
    }
}
