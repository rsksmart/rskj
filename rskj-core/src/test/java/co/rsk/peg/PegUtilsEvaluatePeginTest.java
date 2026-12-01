package co.rsk.peg;

import static co.rsk.peg.federation.FederationTestUtils.createP2shErpFederation;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import co.rsk.bitcoinj.core.*;
import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.script.Script;
import co.rsk.bitcoinj.script.ScriptBuilder;
import co.rsk.bitcoinj.wallet.Wallet;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.bitcoin.BitcoinTestUtils;
import co.rsk.peg.btcLockSender.BtcLockSender;
import co.rsk.peg.btcLockSender.BtcLockSenderProvider;
import co.rsk.peg.federation.Federation;
import co.rsk.peg.pegin.PeginEvaluationResult;
import co.rsk.peg.pegin.PeginProcessAction;
import co.rsk.peg.pegin.RejectedPeginReason;
import co.rsk.peg.pegininstructions.PeginInstructionsException;
import co.rsk.peg.pegininstructions.PeginInstructionsProvider;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PegUtilsEvaluatePeginTest {
    private static final BridgeConstants bridgeMainnetConstants = BridgeMainNetConstants.getInstance();
    private static final NetworkParameters networkParameters = bridgeMainnetConstants.getBtcParams();
    private static final Context context = new Context(networkParameters);
    private static final ActivationConfig.ForBlock activations = ActivationConfigsForTest.arrowhead600().forBlock(0);

    private Federation activeFederation;
    private Coin minimumPegInTxValue;
    private Wallet activeFedWallet;

    private static Stream<Arguments> protocolVersionArgs() {
        return Stream.of(
            Arguments.of(0),
            Arguments.of(1)
        );
    }

    private static Stream<Arguments> argumentsForWhenProtocolVersionLegacyIs0AndDifferentAddressTypes() {
        return Stream.of(
            Arguments.of(BtcLockSender.TxSenderAddressType.P2PKH, PeginProcessAction.REGISTER, null),
            Arguments.of(BtcLockSender.TxSenderAddressType.P2SHP2WPKH, PeginProcessAction.REGISTER, null),
            Arguments.of(BtcLockSender.TxSenderAddressType.P2SHMULTISIG, PeginProcessAction.REFUND, RejectedPeginReason.LEGACY_PEGIN_MULTISIG_SENDER),
            Arguments.of(BtcLockSender.TxSenderAddressType.P2SHP2WSH, PeginProcessAction.REFUND, RejectedPeginReason.LEGACY_PEGIN_MULTISIG_SENDER),
            Arguments.of(BtcLockSender.TxSenderAddressType.UNKNOWN, PeginProcessAction.NO_REFUND, RejectedPeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER)
        );
    }

    @BeforeEach
    void init() {
        List<BtcECKey> activeFedSigners = BitcoinTestUtils.getBtcEcKeysFromSeeds(
            new String[]{"fa01", "fa02", "fa03", "fa04", "fa05"}, true
        );
        activeFederation = createP2shErpFederation(bridgeMainnetConstants.getFederationConstants(), activeFedSigners);

        minimumPegInTxValue = bridgeMainnetConstants.getMinimumPeginTxValue(activations);
        activeFedWallet = new BridgeBtcWallet(context, Collections.singletonList(activeFederation));
    }

    @Test
    void evaluatePegin_preRSKIP379_throwsException() {
        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        ActivationConfig.ForBlock activationsForFingerrot = ActivationConfigsForTest.fingerroot500().forBlock(0);
        PeginInformation peginInformation = mock(PeginInformation.class);

        String expectedErrorMessage = "Can't call this method before RSKIP379 activation";

        Throwable thrownException = assertThrows(IllegalStateException.class, () -> PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activationsForFingerrot
        ), "When calling PegUtils.evaluatePegin before RSKIP379, it throws an exception.");

        assertEquals(expectedErrorMessage, thrownException.getMessage());
    }

    @Test
    void evaluatePegin_valueBelowMinimum_returnsPeginEvaluationResultWithCannotBeProcessAndInvalidAmount() {
        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        PeginInformation peginInformation = mock(PeginInformation.class);
        Coin belowMinimum = minimumPegInTxValue.minus(Coin.SATOSHI);

        btcTx.addOutput(belowMinimum, activeFederation.getAddress());

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(PeginProcessAction.NO_REFUND, peginEvaluationResult.getPeginProcessAction());
        assertTrue(peginEvaluationResult.getRejectedPeginReason().isPresent());
        assertEquals(RejectedPeginReason.INVALID_AMOUNT, peginEvaluationResult.getRejectedPeginReason().get());
    }

    @ParameterizedTest()
    @MethodSource("protocolVersionArgs")
    void evaluatePegin_btcRefundAddressNullAndDifferentProtocolVersions(int protocolVersion) throws PeginInstructionsException {
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getBtcRefundAddress()).thenReturn(null);
        when(peginInformation.getProtocolVersion()).thenReturn(protocolVersion);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        doThrow(new PeginInstructionsException("Could not get peg-in information")).when(peginInformation).parse(btcTx);

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(PeginProcessAction.NO_REFUND, peginEvaluationResult.getPeginProcessAction());
        assertTrue(peginEvaluationResult.getRejectedPeginReason().isPresent());
        assertEquals(RejectedPeginReason.PEGIN_V1_INVALID_PAYLOAD, peginEvaluationResult.getRejectedPeginReason().get());
    }

    @ParameterizedTest()
    @MethodSource("protocolVersionArgs")
    void evaluatePegin_parseThrowsExceptionAndBtcRefundAddressIsPresent(int protocolVersion) throws PeginInstructionsException {
        Address btcRefundAddress = BitcoinTestUtils.createP2PKHAddress(networkParameters, "test");
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getBtcRefundAddress()).thenReturn(btcRefundAddress);

        when(peginInformation.getProtocolVersion()).thenReturn(protocolVersion);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        doThrow(new PeginInstructionsException("Could not get peg-in information")).when(peginInformation).parse(btcTx);

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(PeginProcessAction.REFUND, peginEvaluationResult.getPeginProcessAction());
        assertTrue(peginEvaluationResult.getRejectedPeginReason().isPresent());
        assertEquals(RejectedPeginReason.PEGIN_V1_INVALID_PAYLOAD, peginEvaluationResult.getRejectedPeginReason().get());
    }

    @ParameterizedTest()
    @MethodSource("argumentsForWhenProtocolVersionLegacyIs0AndDifferentAddressTypes")
    void evaluatePegin_protocolVersionIs0AndDifferentTypesOfAddresses(
        BtcLockSender.TxSenderAddressType txSenderAddressType,
        PeginProcessAction peginProcessAction,
        RejectedPeginReason rejectedPeginReason
    ) {
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getProtocolVersion()).thenReturn(0);
        when(peginInformation.getSenderBtcAddressType()).thenReturn(txSenderAddressType);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(peginProcessAction, peginEvaluationResult.getPeginProcessAction());
        assertEquals(rejectedPeginReason, peginEvaluationResult.getRejectedPeginReason().orElse(null));
    }

    @Test
    void evaluatePegin_validPeginInformationWithProtocolVersion1_peginProcessActionCanBeRegistered() {
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getProtocolVersion()).thenReturn(1);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(PeginProcessAction.REGISTER, peginEvaluationResult.getPeginProcessAction());
    }

    @Test()
    void evaluatePegin_validPeginInformationWithInvalidProtocolVersion_throwsException() {
        PeginInformation peginInformation = mock(PeginInformation.class);
        int invalidProtocolVersion = -2;

        when(peginInformation.getProtocolVersion()).thenReturn(invalidProtocolVersion);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        String expectedErrorMessage = "Invalid state. Unexpected pegin protocol " + invalidProtocolVersion;

        Throwable thrownException = assertThrows(IllegalStateException.class, () -> PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        ));

        assertEquals(expectedErrorMessage, thrownException.getMessage());
    }

    @Test
    void evaluatePegin_pegout_peginProcessActionCanBeRegistered() {
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getProtocolVersion()).thenReturn(1);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);

        Address randomAddress = BitcoinTestUtils.createP2PKHAddress(networkParameters, "add1");

        btcTx.addInput(
                BitcoinTestUtils.createHash(1),
                0,
                ScriptBuilder.createP2SHMultiSigInputScript(null, activeFederation.getRedeemScript())
        ); // Fed spending utxo

        btcTx.addOutput(minimumPegInTxValue, randomAddress); // Output to random address
        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress()); // "change" output to fed

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
                btcTx,
                peginInformation,
                minimumPegInTxValue,
                activeFedWallet,
                activations
        );

        assertEquals(PeginProcessAction.REGISTER, peginEvaluationResult.getPeginProcessAction());
    }

    @Test
    void evaluatePegin_migration_peginProcessActionCanBeRegistered() {
        PeginInformation peginInformation = mock(PeginInformation.class);
        when(peginInformation.getProtocolVersion()).thenReturn(1);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addInput(
            BitcoinTestUtils.createHash(1),
            0,
            ScriptBuilder.createP2SHMultiSigInputScript(null, activeFederation.getRedeemScript())
        ); // Fed spending utxo

        btcTx.addOutput(minimumPegInTxValue, activeFederation.getAddress());

        PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
            btcTx,
            peginInformation,
            minimumPegInTxValue,
            activeFedWallet,
            activations
        );

        assertEquals(PeginProcessAction.REGISTER, peginEvaluationResult.getPeginProcessAction());
    }

    @Nested
    class CoinbasePegin {
        private static final int BTC_BLOCK_HEIGHT = 870_000;
        private static final BtcECKey SENDER_KEY = BitcoinTestUtils.getBtcEcKeyFromSeed("coinbaseSender");
        private static final Script P2PKH_SENDER_SCRIPT_SIG =
            BitcoinTestUtils.createCoinbaseScriptSigWithP2pkhSender(BTC_BLOCK_HEIGHT, SENDER_KEY);
        private static final Script P2SH_MULTISIG_SENDER_SCRIPT_SIG = BitcoinTestUtils.createCoinbaseScriptSigWithP2shMultisigSender(
            BTC_BLOCK_HEIGHT,
            ScriptBuilder.createRedeemScript(1, List.of(SENDER_KEY))
        );
        private static final Script NO_SENDER_SCRIPT_SIG = BitcoinTestUtils.createCoinbaseScriptSigWithoutSender(BTC_BLOCK_HEIGHT);
        private static final Optional<Script> NO_PAYLOAD = Optional.empty();
        private static final Optional<Script> VALID_V1_PAYLOAD = Optional.of(PegTestUtils.createOpReturnScriptForRsk(
            1,
            RskTestUtils.generateAddress("rskDestination"),
            Optional.empty()
        ));
        private static final Optional<Script> MALFORMED_V1_PAYLOAD =
            Optional.of(PegTestUtils.createOpReturnScriptForRskWithMalformedPayload());

        private static Stream<Arguments> coinbasePeginArgs() {
            return Stream.of(
                Arguments.of(P2PKH_SENDER_SCRIPT_SIG, NO_PAYLOAD, PeginProcessAction.REGISTER, Optional.empty()),
                Arguments.of(P2PKH_SENDER_SCRIPT_SIG, VALID_V1_PAYLOAD, PeginProcessAction.REGISTER, Optional.empty()),
                Arguments.of(P2PKH_SENDER_SCRIPT_SIG, MALFORMED_V1_PAYLOAD, PeginProcessAction.REFUND, Optional.of(RejectedPeginReason.PEGIN_V1_INVALID_PAYLOAD)),
                Arguments.of(P2SH_MULTISIG_SENDER_SCRIPT_SIG, NO_PAYLOAD, PeginProcessAction.REFUND, Optional.of(RejectedPeginReason.LEGACY_PEGIN_MULTISIG_SENDER)),
                Arguments.of(P2SH_MULTISIG_SENDER_SCRIPT_SIG, VALID_V1_PAYLOAD, PeginProcessAction.REGISTER, Optional.empty()),
                Arguments.of(P2SH_MULTISIG_SENDER_SCRIPT_SIG, MALFORMED_V1_PAYLOAD, PeginProcessAction.REFUND, Optional.of(RejectedPeginReason.PEGIN_V1_INVALID_PAYLOAD)),
                Arguments.of(NO_SENDER_SCRIPT_SIG, NO_PAYLOAD, PeginProcessAction.NO_REFUND, Optional.of(RejectedPeginReason.LEGACY_PEGIN_UNDETERMINED_SENDER)),
                Arguments.of(NO_SENDER_SCRIPT_SIG, VALID_V1_PAYLOAD, PeginProcessAction.REGISTER, Optional.empty()),
                Arguments.of(NO_SENDER_SCRIPT_SIG, MALFORMED_V1_PAYLOAD, PeginProcessAction.NO_REFUND, Optional.of(RejectedPeginReason.PEGIN_V1_INVALID_PAYLOAD))
            );
        }

        @ParameterizedTest
        @MethodSource("coinbasePeginArgs")
        void evaluatePegin_coinbaseToActiveFed_returnsExpectedPeginEvaluationResult(
            Script coinbaseScriptSig,
            Optional<Script> payload,
            PeginProcessAction expectedPeginProcessAction,
            Optional<RejectedPeginReason> expectedRejectedPeginReason
        ) {
            BtcTransaction coinbaseTx = BitcoinTestUtils.createCoinbaseTransaction(networkParameters, coinbaseScriptSig);
            coinbaseTx.addOutput(Coin.COIN, activeFederation.getAddress());
            payload.ifPresent(opReturnScript -> coinbaseTx.addOutput(Coin.ZERO, opReturnScript));
            PeginInformation peginInformation = new PeginInformation(
                new BtcLockSenderProvider(),
                new PeginInstructionsProvider(),
                activations
            );

            PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
                coinbaseTx,
                peginInformation,
                minimumPegInTxValue,
                activeFedWallet,
                activations
            );

            assertEquals(expectedPeginProcessAction, peginEvaluationResult.getPeginProcessAction());
            assertEquals(expectedRejectedPeginReason, peginEvaluationResult.getRejectedPeginReason());
        }

        @Test
        void evaluatePegin_coinbaseBelowMinimumToActiveFed_returnsNoRefundWithInvalidAmount() {
            BtcTransaction coinbaseTx = BitcoinTestUtils.createCoinbaseTransactionWithP2pkhSender(networkParameters, BTC_BLOCK_HEIGHT, SENDER_KEY);
            coinbaseTx.addOutput(minimumPegInTxValue.minus(Coin.SATOSHI), activeFederation.getAddress());
            PeginInformation peginInformation = new PeginInformation(
                new BtcLockSenderProvider(),
                new PeginInstructionsProvider(),
                activations
            );

            PeginEvaluationResult peginEvaluationResult = PegUtils.evaluatePegin(
                coinbaseTx,
                peginInformation,
                minimumPegInTxValue,
                activeFedWallet,
                activations
            );

            assertEquals(PeginProcessAction.NO_REFUND, peginEvaluationResult.getPeginProcessAction());
            assertEquals(Optional.of(RejectedPeginReason.INVALID_AMOUNT), peginEvaluationResult.getRejectedPeginReason());
        }
    }
}
