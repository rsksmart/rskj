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

import co.rsk.RskTestUtils;
import co.rsk.bitcoinj.core.*;
import co.rsk.bitcoinj.crypto.TransactionSignature;
import co.rsk.bitcoinj.params.RegTestParams;
import co.rsk.bitcoinj.script.*;
import co.rsk.bitcoinj.wallet.CoinSelector;
import co.rsk.bitcoinj.wallet.RedeemData;
import co.rsk.bitcoinj.wallet.Wallet;
import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.peg.bitcoin.BitcoinTestUtils;
import co.rsk.peg.bitcoin.FlyoverRedeemScriptBuilderImpl;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.peg.constants.BridgeMainNetConstants;
import co.rsk.peg.constants.BridgeRegTestConstants;
import co.rsk.core.RskAddress;
import co.rsk.core.genesis.TestGenesisLoader;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.bitcoin.RskAllowUnconfirmedCoinSelector;
import co.rsk.peg.federation.*;
import co.rsk.peg.flyover.FlyoverTxResponseCode;
import co.rsk.test.builders.PegoutTransactionBuilder;
import co.rsk.test.builders.UTXOBuilder;
import co.rsk.trie.TrieStore;
import co.rsk.trie.TrieStoreImpl;
import org.bouncycastle.util.BigIntegers;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.*;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static co.rsk.RskTestUtils.createRepository;
import static co.rsk.peg.BridgeUtils.calculateMigrationTransactionOutputsValues;
import static co.rsk.peg.PegUtils.getFlyoverFederationOutputScript;
import static co.rsk.peg.ReleaseTransactionBuilder.MAX_STANDARD_TX_SIZE_ALLOWED;
import static co.rsk.peg.bitcoin.BitcoinTestAssertions.assertUtxosAreEqual;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.generateSignerEncodedSignatures;
import static co.rsk.peg.bitcoin.BitcoinTestUtils.generateTransactionInputsSigHashes;
import static co.rsk.peg.bitcoin.BitcoinUtils.*;
import static co.rsk.peg.federation.FederationTestUtils.REGTEST_FEDERATION_PRIVATE_KEYS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BridgeUtilsTest {
    private static final String TO_ADDRESS = "0000000000000000000000000000000000000006";
    private static final BigInteger AMOUNT = new BigInteger("1");
    private static final BigInteger NONCE = new BigInteger("0");
    private static final BigInteger GAS_PRICE = new BigInteger("100");
    private static final BigInteger GAS_LIMIT = new BigInteger("1000");
    private static final String DATA = "80af2871";
    private static final byte[] MISSING_SIGNATURE = new byte[0];
    private static final int BTC_TX_HEIGHT = 100;
    private static final int UTXO_HEIGHT_BEFORE_CARDAMOM = 0;

    private Constants constants;
    private ActivationConfig activationConfig;
    private ActivationConfig.ForBlock activations;
    private BridgeConstants bridgeConstantsRegtest;
    private BridgeConstants bridgeConstantsMainnet;
    private NetworkParameters networkParameters;

    @BeforeEach
    void setupConfig() {
        constants = Constants.regtest();
        activationConfig = spy(ActivationConfigsForTest.all());
        activations = mock(ActivationConfig.ForBlock.class);
        bridgeConstantsRegtest = new BridgeRegTestConstants();
        bridgeConstantsMainnet = BridgeMainNetConstants.getInstance();
        networkParameters = bridgeConstantsRegtest.getBtcParams();
    }

    @Test
    void getAddressFromEthTransaction() {
        org.ethereum.core.Transaction tx = Transaction
            .builder()
            .nonce(NONCE)
            .gasPrice(GAS_PRICE)
            .gasLimit(GAS_LIMIT)
            .receiveAddress(Hex.decode(TO_ADDRESS))
            .data(Hex.decode(DATA))
            .chainId(constants.getChainId())
            .value(AMOUNT)
            .build();
        byte[] privKey = generatePrivKey();
        tx.sign(privKey);

        Address expectedAddress = BtcECKey.fromPrivate(privKey).toAddress(RegTestParams.get());
        Address result = BridgeUtils.recoverBtcAddressFromEthTransaction(tx, RegTestParams.get());

        assertEquals(expectedAddress, result);
    }

    @Test
    void getAddressFromEthNotSignTransaction() {
        org.ethereum.core.Transaction tx = Transaction
            .builder()
            .nonce(NONCE)
            .gasPrice(GAS_PRICE)
            .gasLimit(BigIntegers.asUnsignedByteArray(GAS_LIMIT))
            .receiveAddress(Hex.decode(TO_ADDRESS))
            .data(Hex.decode(DATA))
            .chainId(constants.getChainId())
            .value(AMOUNT)
            .build();
        Assertions.assertThrows(Exception.class, () -> BridgeUtils.recoverBtcAddressFromEthTransaction(tx, RegTestParams.get()));
    }

    @Test
    void hasEnoughSignatures_two_signatures() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, sign2), 1);
        Assertions.assertTrue(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_one_signature() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, MISSING_SIGNATURE), 1);
        Assertions.assertFalse(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_no_signatures() {
        BtcTransaction btcTx = createPegOutTxLegacy(Collections.emptyList(), 1);
        Assertions.assertFalse(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_several_inputs_all_signed() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, sign2), 3);
        Assertions.assertTrue(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_several_inputs_all_signed_non_standard_erp_fed() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        ErpFederation nonStandardErpFederation = createNonStandardErpFederation();
        BtcTransaction btcTx = createPegOutTxLegacy(
            Arrays.asList(sign1, sign2),
            3,
            nonStandardErpFederation,
            false
        );

        Assertions.assertTrue(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_several_inputs_all_signed_fast_bridge() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxForFlyover(
            Arrays.asList(sign1, sign2),
            3,
            null
        );

        Assertions.assertTrue(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_several_inputs_all_signed_non_standard_erp_fast_bridge() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        ErpFederation nonStandardErpFederation = createNonStandardErpFederation();
        BtcTransaction btcTx = createPegOutTxForFlyover(
            Arrays.asList(sign1, sign2),
            3,
            nonStandardErpFederation
        );

        Assertions.assertTrue(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void hasEnoughSignatures_several_inputs_one_missing_signature() {
        // Create 1 signature
        byte[] sign1 = new byte[]{0x79};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, MISSING_SIGNATURE), 3);
        Assertions.assertFalse(BridgeUtils.hasEnoughSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_two_signatures() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, sign2), 1);
        Assertions.assertEquals(0, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_one_signature() {
        // Add 1 signature
        byte[] sign1 = new byte[]{0x79};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, MISSING_SIGNATURE), 1);
        Assertions.assertEquals(1, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_no_signatures() {
        // As no signature was added, missing signatures is 2
        BtcTransaction btcTx = createPegOutTxLegacy(Collections.emptyList(), 1);
        Assertions.assertEquals(2, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_several_inputs_all_signed() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, sign2), 3);
        Assertions.assertEquals(0, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_several_inputs_all_signed_non_standard_erp_fed() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        ErpFederation nonStandardErpFederation = createNonStandardErpFederation();
        BtcTransaction btcTx = createPegOutTxLegacy(
            Arrays.asList(sign1, sign2),
            3,
            nonStandardErpFederation,
            false
        );

        Assertions.assertEquals(0, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_several_inputs_all_signed_fast_bridge() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        BtcTransaction btcTx = createPegOutTxForFlyover(
            Arrays.asList(sign1, sign2),
            3,
            null
        );

        Assertions.assertEquals(0, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_several_inputs_all_signed_non_standard_erp_fast_bridge() {
        // Create 2 signatures
        byte[] sign1 = new byte[]{0x79};
        byte[] sign2 = new byte[]{0x78};

        ErpFederation nonStandardErpFederation = createNonStandardErpFederation();
        BtcTransaction btcTx = createPegOutTxForFlyover(
            Arrays.asList(sign1, sign2),
            3,
            nonStandardErpFederation
        );

        Assertions.assertEquals(0, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void countMissingSignatures_several_inputs_one_missing_signature() {
        // Create 1 signature
        byte[] sign1 = new byte[]{0x79};

        BtcTransaction btcTx = createPegOutTxLegacy(Arrays.asList(sign1, MISSING_SIGNATURE), 3);
        Assertions.assertEquals(1, BridgeUtils.countMissingSignatures(mock(Context.class), btcTx));
    }

    @Test
    void isFreeBridgeTxTrue() {
        activationConfig = ActivationConfigsForTest.bridgeUnitTest();
        isFreeBridgeTx(true, PrecompiledContracts.BRIDGE_ADDR, REGTEST_FEDERATION_PRIVATE_KEYS.get(0).getPrivKeyBytes());
    }

    @Test
    void isFreeBridgeTxOtherContract() {
        activationConfig = ActivationConfigsForTest.bridgeUnitTest();
        isFreeBridgeTx(false, PrecompiledContracts.IDENTITY_ADDR, REGTEST_FEDERATION_PRIVATE_KEYS.get(0).getPrivKeyBytes());
    }

    @Test
    void isFreeBridgeTxFreeTxDisabled() {
        activationConfig = ActivationConfigsForTest.only(ConsensusRule.ARE_BRIDGE_TXS_PAID);
        isFreeBridgeTx(false, PrecompiledContracts.BRIDGE_ADDR, REGTEST_FEDERATION_PRIVATE_KEYS.get(0).getPrivKeyBytes());
    }

    @Test
    void isFreeBridgeTxNonFederatorKey() {
        activationConfig = ActivationConfigsForTest.bridgeUnitTest();
        isFreeBridgeTx(false, PrecompiledContracts.BRIDGE_ADDR, new BtcECKey().getPrivKeyBytes());
    }

    @Test
    void getFederationNoSpendWallet() {
        test_getNoSpendWallet(false);
    }

    @Test
    void getFederationNoSpendWallet_flyoverCompatible() {
        test_getNoSpendWallet(true);
    }

    @Test
    void getFederationSpendWallet() {
        test_getSpendWallet(false);
    }

    @Test
    void getFederationSpendWallet_flyoverCompatible() {
        test_getSpendWallet(true);
    }

    @Test
    void testIsContractTx() {
        Assertions.assertFalse(
            BridgeUtils.isContractTx(
                Transaction.builder()
                     .gasPrice(co.rsk.core.Coin.valueOf(1))
                     .gasLimit(co.rsk.core.Coin.valueOf(1))
                     .value(co.rsk.core.Coin.valueOf(1))
                     .build()
            )
        );
        Assertions.assertTrue(
            BridgeUtils.isContractTx(new org.ethereum.vm.program.InternalTransaction(
                Keccak256.ZERO_HASH.getBytes(),
                0,
                0,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null
            ))
        );
    }

    @Test
    void testIsContractTxInvalidTx() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> new ImmutableTransaction(null));
    }

    @Test
    void getCoinFromBigInteger_bigger_than_long_value() {
        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> BridgeUtils.getCoinFromBigInteger(new BigInteger("9223372036854775808")));
    }

    @Test
    void getCoinFromBigInteger_null_value() {
        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> BridgeUtils.getCoinFromBigInteger(null));
    }

    @Test
    void getCoinFromBigInteger() throws BridgeIllegalArgumentException {
        Assertions.assertEquals(Coin.COIN, BridgeUtils.getCoinFromBigInteger(BigInteger.valueOf(Coin.COIN.getValue())));
    }

    @Test
    void validateHeightAndConfirmations_invalid_height() {
        assertThrows(VerificationException.class, () -> BridgeUtils.validateHeightAndConfirmations(-1, 0, bridgeConstantsMainnet, null));
    }

    @Test
    void validateHeightAndConfirmation_insufficient_confirmations() {
        Sha256Hash btcTxHash = Sha256Hash.of(Hex.decode("ab"));
        assertThrows(VerificationException.class, () -> BridgeUtils.validateHeightAndConfirmations(200, 298, bridgeConstantsMainnet, btcTxHash));
    }

    @Test
    void validateHeightAndConfirmation_enough_confirmations() {
        assertDoesNotThrow(() -> BridgeUtils.validateHeightAndConfirmations(
            200,
            300,
            bridgeConstantsMainnet,
            Sha256Hash.of(Hex.decode("ab")))
        );
    }

    @Test
    void calculateMerkleRoot_invalid_pmt() {
        Assertions.assertThrows(Exception.class, () -> BridgeUtils.calculateMerkleRoot(networkParameters, Hex.decode("ab"), null));
    }

    @Test
    void calculateMerkleRoot_hashes_not_in_pmt() {
        byte[] bits = new byte[1];
        bits[0] = 0x01;
        List<Sha256Hash> hashes = new ArrayList<>();
        hashes.add(PegTestUtils.createHash(2));

        BtcTransaction tx = new BtcTransaction(networkParameters);
        PartialMerkleTree pmt = new PartialMerkleTree(networkParameters, bits, hashes, 1);

        Assertions.assertTrue(BridgeUtils.calculateMerkleRoot(networkParameters, pmt.bitcoinSerialize(), tx.getHash()).isEmpty());
    }

    @Test
    void calculateMerkleRoot_hashes_in_pmt() {
        BtcTransaction tx = new BtcTransaction(networkParameters);
        byte[] bits = new byte[1];
        bits[0] = 0x5;
        List<Sha256Hash> hashes = new ArrayList<>();
        hashes.add(Sha256Hash.ZERO_HASH);
        hashes.add(tx.getHash());
        PartialMerkleTree pmt = new PartialMerkleTree(networkParameters, bits, hashes, 2);
        Sha256Hash merkleRoot = BridgeUtils.calculateMerkleRoot(networkParameters, pmt.bitcoinSerialize(), tx.getHash()).get();
        assertNotNull(merkleRoot);
    }

    @Test
    void validateInputsCount_active_rskip() {
        byte[] decode = Hex.decode("00000000000100");
        when(activations.isActive(ConsensusRule.RSKIP143)).thenReturn(true);
        assertThrows(VerificationException.class, () -> BridgeUtils.validateInputsCount(decode, activations));
    }

    @Test
    void validateInputsCount_inactive_rskip() {
        BtcTransaction tx = new BtcTransaction(networkParameters);
        byte[] btcTxSerialized = tx.bitcoinSerialize();
        assertThrows(VerificationException.class, () -> BridgeUtils.validateInputsCount(btcTxSerialized, activations));
    }

    @Test
    void isInputSignedByThisFederator_isSigned() {
        // Arrange
        BtcECKey federator1Key = new BtcECKey();
        BtcECKey federator2Key = new BtcECKey();
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(Arrays.asList(federator1Key, federator2Key)),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a tx from the Fed to a random btc address
        BtcTransaction tx = new BtcTransaction(networkParameters);
        TransactionInput txInput = new TransactionInput(
            networkParameters,
            tx,
            new byte[]{},
            new TransactionOutPoint(networkParameters, 0, Sha256Hash.ZERO_HASH)
        );

        // Create script to be signed by federation members
        Script inputScript = PegTestUtils.createBaseInputScriptThatSpendsFromTheFederation(federation);
        txInput.setScriptSig(inputScript);

        tx.addInput(txInput);
        int inputIndex = 0;

        List<ScriptChunk> chunks = inputScript.getChunks();
        byte[] program = chunks.get(chunks.size() - 1).data;
        Script redeemScript = new Script(program);

        Sha256Hash sighash = tx.hashForSignature(inputIndex, redeemScript, BtcTransaction.SigHash.ALL, false);
        BtcECKey.ECDSASignature sig = federator1Key.sign(sighash);

        TransactionSignature txSig = new TransactionSignature(sig, BtcTransaction.SigHash.ALL, false);
        byte[] txSigEncoded = txSig.encodeToBitcoin();

        int sigIndex = inputScript.getSigInsertionIndex(sighash, federator1Key);
        inputScript = ScriptBuilder.updateScriptWithSignature(inputScript, txSigEncoded, sigIndex, 1, 1);
        txInput.setScriptSig(inputScript);

        // Act
        boolean isSigned = BridgeUtils.isInputSignedByThisFederator(tx, inputIndex, federator1Key, sighash);

        // Assert
        Assertions.assertTrue(isSigned);
    }

    @Test
    void isInputSignedByThisFederator_whenSigningWithCorrectFederator_forSegwitFed_shouldBeTrue() {
        // Arrange
        Federation federation = P2shP2wshErpFederationBuilder.builder().build();
        List<BtcECKey> federationSignersKeys = BitcoinTestUtils.getBtcEcKeysFromSeeds(new String[]{
            "member01", "member02", "member03", "member04", "member05", "member06", "member07", "member08", "member09"
        }, true); // we need the priv keys

        BtcTransaction prevTx = new BtcTransaction(bridgeConstantsMainnet.getBtcParams());
        prevTx.setVersion(BTC_TX_VERSION_2);
        Coin prevValue = Coin.COIN;
        prevTx.addOutput(prevValue, federation.getAddress());

        BtcTransaction tx = new BtcTransaction(networkParameters);
        tx.setVersion(BTC_TX_VERSION_2);
        tx.addInput(prevTx.getOutput(0));

        int inputIndex = 0;
        addSpendingFederationBaseScript(tx, inputIndex, federation.getRedeemScript(), federation.getFormatVersion());

        BtcECKey federatorSigningKey = federationSignersKeys.get(0);

        // generate signatures
        List<Sha256Hash> sigHashes = generateTransactionInputsSigHashes(tx);
        Sha256Hash sigHash = sigHashes.get(inputIndex);
        int sigInsertionIndex = getSigInsertionIndex(tx, inputIndex, sigHash, federatorSigningKey);
        List<byte[]> federatorSigs = generateSignerEncodedSignatures(federatorSigningKey, sigHashes);
        byte[] federatorSig = federatorSigs.get(inputIndex);
        TransactionSignature txSig = new TransactionSignature(BtcECKey.ECDSASignature.decodeFromDER(federatorSig), BtcTransaction.SigHash.ALL, false);

        // sign
        TransactionWitness inputWitness = tx.getWitness(inputIndex);
        TransactionWitness inputWitnessWithSignature = inputWitness.updateWitnessWithSignature(federation.getP2SHScript(), txSig.encodeToBitcoin(), sigInsertionIndex);
        tx.setWitness(inputIndex, inputWitnessWithSignature);

        // Act
        boolean isSigned = BridgeUtils.isInputSignedByThisFederator(tx, inputIndex, federatorSigningKey, sigHash);

        // assert
        assertTrue(isSigned);
    }

    @Test
    void isInputSignedByThisFederator_isSignedByAnotherFederator() {
        // Arrange
        BtcECKey federator1Key = new BtcECKey();
        BtcECKey federator2Key = new BtcECKey();
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(Arrays.asList(federator1Key, federator2Key)),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a tx from the Fed to a random btc address
        BtcTransaction tx = new BtcTransaction(networkParameters);
        TransactionInput txInput = new TransactionInput(
            networkParameters,
            tx,
            new byte[]{},
            new TransactionOutPoint(networkParameters, 0, Sha256Hash.ZERO_HASH)
        );

        // Create script to be signed by federation members
        Script inputScript = PegTestUtils.createBaseInputScriptThatSpendsFromTheFederation(federation);
        txInput.setScriptSig(inputScript);

        tx.addInput(txInput);
        int inputIndex = 0;

        List<ScriptChunk> chunks = inputScript.getChunks();
        byte[] program = chunks.get(chunks.size() - 1).data;
        Script redeemScript = new Script(program);

        Sha256Hash sighash = tx.hashForSignature(inputIndex, redeemScript, BtcTransaction.SigHash.ALL, false);
        BtcECKey.ECDSASignature sig = federator1Key.sign(sighash);

        TransactionSignature txSig = new TransactionSignature(sig, BtcTransaction.SigHash.ALL, false);
        byte[] txSigEncoded = txSig.encodeToBitcoin();

        int sigIndex = inputScript.getSigInsertionIndex(sighash, federator1Key);
        inputScript = ScriptBuilder.updateScriptWithSignature(inputScript, txSigEncoded, sigIndex, 1, 1);
        txInput.setScriptSig(inputScript);

        // Act
        boolean isSigned = BridgeUtils.isInputSignedByThisFederator(tx, inputIndex, federator2Key, sighash);

        // Assert
        Assertions.assertFalse(isSigned);
    }

    @Test
    void isInputSignedByThisFederator_notSigned() {
        // Arrange
        BtcECKey federator1Key = new BtcECKey();
        BtcECKey federator2Key = new BtcECKey();
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(Arrays.asList(federator1Key, federator2Key)),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a tx from the Fed to a random btc address
        BtcTransaction tx = new BtcTransaction(networkParameters);
        TransactionInput txInput = new TransactionInput(
            networkParameters,
            tx,
            new byte[]{},
            new TransactionOutPoint(networkParameters, 0, Sha256Hash.ZERO_HASH)
        );

        // Create script to be signed by federation members
        Script inputScript = PegTestUtils.createBaseInputScriptThatSpendsFromTheFederation(federation);
        txInput.setScriptSig(inputScript);

        tx.addInput(txInput);
        int inputIndex = 0;

        List<ScriptChunk> chunks = inputScript.getChunks();
        byte[] program = chunks.get(chunks.size() - 1).data;
        Script redeemScript = new Script(program);

        Sha256Hash sighash = tx.hashForSignature(inputIndex, redeemScript, BtcTransaction.SigHash.ALL, false);

        // Act
        boolean isSigned = BridgeUtils.isInputSignedByThisFederator(tx, inputIndex, federator1Key, sighash);

        // Assert
        Assertions.assertFalse(isSigned);
    }

    @Test
    void serializeBtcAddressWithVersion_p2pkh_testnet_before_rskip284() {
        Address address = Address.fromBase58(networkParameters, "mmWFbkYYKCT9jvCUzJD9XoVjSkfachVpMs");
        byte[] serializedVersion = Hex.decode("6f"); // Testnet pubkey hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(false, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2sh_testnet_before_rskip284() {
        Address address = Address.fromBase58(networkParameters, "2MyEXHyt2fXqdFm3r4xXEkTdbwdZm7qFiDP");
        byte[] serializedVersion = Hex.decode("00c4"); // Testnet script hash, with leading zeroes
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(false, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2pkh_mainnet_before_rskip284() {
        Address address = Address.fromBase58(bridgeConstantsMainnet.getBtcParams(), "16zJJhTZWB1txoisGjEmhtHQam4sikpTd2");
        byte[] serializedVersion = Hex.decode("00"); // Mainnet pubkey hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(false, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2sh_mainnet_before_rskip284() {
        Address address = Address.fromBase58(bridgeConstantsMainnet.getBtcParams(), "37gKEEx145LH3yRJPpuN8WeLjHMbJJo8vn");
        byte[] serializedVersion = Hex.decode("05"); // Mainnet script hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(false, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2pkh_testnet_after_rskip284() {
        Address address = Address.fromBase58(networkParameters, "mmWFbkYYKCT9jvCUzJD9XoVjSkfachVpMs");
        byte[] serializedVersion = Hex.decode("6f"); // Testnet pubkey hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(true, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2sh_testnet_after_rskip284() {
        Address address = Address.fromBase58(networkParameters, "2MyEXHyt2fXqdFm3r4xXEkTdbwdZm7qFiDP");
        byte[] serializedVersion = Hex.decode("c4"); // Testnet script hash, no leading zeroes after HF activation
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(true, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2pkh_mainnet_after_rskip284() {
        Address address = Address.fromBase58(bridgeConstantsMainnet.getBtcParams(), "16zJJhTZWB1txoisGjEmhtHQam4sikpTd2");
        byte[] serializedVersion = Hex.decode("00"); // Mainnet pubkey hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(true, address, serializedVersion, serializedAddress);
    }

    @Test
    void serializeBtcAddressWithVersion_p2sh_mainnet_after_rskip284() {
        Address address = Address.fromBase58(bridgeConstantsMainnet.getBtcParams(), "37gKEEx145LH3yRJPpuN8WeLjHMbJJo8vn");
        byte[] serializedVersion = Hex.decode("05"); // Mainnet script hash
        byte[] serializedAddress = Hex.decode("41aec8ca3fcf17e62077e9f35961385360d6a570");

        test_serializeBtcAddressWithVersion(true, address, serializedVersion, serializedAddress);
    }

    @Test
    void deserializeBtcAddressWithVersion_before_rskip284_p2sh_testnet() {
        String addressVersionHex = "c4"; // Testnet script hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        Assertions.assertThrows(IllegalArgumentException.class, () -> {
            // Should use the legacy method and fail for using testnet script hash
            test_deserializeBtcAddressWithVersion(
                false,
                NetworkParameters.ID_TESTNET,
                addressBytes,
                0,
                new byte[]{},
                ""
            );
        });
    }

    @Test
    void deserializeBtcAddressWithVersion_before_rskip284_p2pkh_testnet() throws BridgeIllegalArgumentException {
        int addressVersion = 111;
        String addressVersionHex = "6f"; // Testnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));
        String addressBase58 = "mmWFbkYYKCT9jvCUzJD9XoVjSkfachVpMs";

        // Should use the legacy method and deserialize correctly if using testnet p2pkh
        test_deserializeBtcAddressWithVersion(
            false,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            addressVersion,
            Hex.decode(addressHash160Hex),
            addressBase58
        );
    }

    @Test
    void deserializeBtcAddressWithVersion_null_bytes() {
        when(activations.isActive(ConsensusRule.RSKIP284)).thenReturn(true);
        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> {
            BridgeUtils.deserializeBtcAddressWithVersion(
                bridgeConstantsRegtest.getBtcParams(),
                activations,
                null
            );
        });
    }

    @Test
    void deserializeBtcAddressWithVersion_empty_bytes() {
        when(activations.isActive(ConsensusRule.RSKIP284)).thenReturn(true);

        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> {
            BridgeUtils.deserializeBtcAddressWithVersion(
                bridgeConstantsRegtest.getBtcParams(),
                activations,
                new byte[]{}
            );
        });
    }

    @Test
    void deserializeBtcAddressWithVersion_p2pkh_testnet() throws BridgeIllegalArgumentException {
        int addressVersion = 111;
        String addressVersionHex = "6f"; // Testnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));
        String addressBase58 = "mmWFbkYYKCT9jvCUzJD9XoVjSkfachVpMs";

        test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            addressVersion,
            Hex.decode(addressHash160Hex),
            addressBase58
        );
    }

    @Test
    void deserializeBtcAddressWithVersion_p2pkh_testnet_wrong_network() {
        String addressVersionHex = "6f"; // Testnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        Assertions.assertThrows(IllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_MAINNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void deserializeBtcAddressWithVersion_p2sh_testnet() throws BridgeIllegalArgumentException {
        int addressVersion = 196;
        String addressVersionHex = "c4"; // Testnet script hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));
        String addressBase58 = "2MyEXHyt2fXqdFm3r4xXEkTdbwdZm7qFiDP";

        test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            addressVersion,
            Hex.decode(addressHash160Hex),
            addressBase58
        );
    }

    @Test
    void deserializeBtcAddressWithVersion_p2sh_testnet_wrong_network() {
        String addressVersionHex = "c4"; // Testnet script hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        Assertions.assertThrows(IllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_MAINNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void deserializeBtcAddressWithVersion_p2pkh_mainnet() throws BridgeIllegalArgumentException {
        int addressVersion = 0;
        String addressVersionHex = "00"; // Mainnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));
        String addressBase58 = "16zJJhTZWB1txoisGjEmhtHQam4sikpTd2";

        test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_MAINNET,
            addressBytes,
            addressVersion,
            Hex.decode(addressHash160Hex),
            addressBase58
        );
    }

    @Test
    void deserializeBtcAddressWithVersion_p2pkh_mainnet_wrong_network() {
        String addressVersionHex = "00"; // Mainnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        Assertions.assertThrows(IllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void deserializeBtcAddressWithVersion_p2sh_mainnet() throws BridgeIllegalArgumentException {
        int addressVersion = 5;
        String addressVersionHex = "05"; // Mainnet script hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));
        String addressBase58 = "37gKEEx145LH3yRJPpuN8WeLjHMbJJo8vn";

        test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_MAINNET,
            addressBytes,
            addressVersion,
            Hex.decode(addressHash160Hex),
            addressBase58
        );
    }

    @Test
    void deserializeBtcAddressWithVersion_p2sh_mainnet_wrong_network() {
        String addressVersionHex = "05"; // Mainnet script hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        Assertions.assertThrows(IllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void deserializeBtcAddressWithVersion_with_extra_bytes() {
        String addressVersionHex = "6f"; // Testnet pubkey hash
        String addressHash160Hex = "41aec8ca3fcf17e62077e9f35961385360d6a570";
        String extraData = "0000aaaaeeee1111ffff";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex).concat(extraData));

        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void deserializeBtcAddressWithVersion_invalid_address_hash() {
        String addressVersionHex = "6f"; // Testnet pubkey hash
        String addressHash160Hex = "41";
        byte[] addressBytes = Hex.decode(addressVersionHex.concat(addressHash160Hex));

        // Should fail for having less than 21 bytes
        Assertions.assertThrows(BridgeIllegalArgumentException.class, () -> test_deserializeBtcAddressWithVersion(
            true,
            NetworkParameters.ID_TESTNET,
            addressBytes,
            0,
            new byte[]{},
            ""
        ));
    }

    @Test
    void testCalculatePegoutTxSize_ZeroInput_ZeroOutput() {

        List<BtcECKey> keys = PegTestUtils.createRandomBtcECKeys(13);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        Assertions.assertThrows(IllegalArgumentException.class, () -> BridgeUtils.simulatePegoutTxSize(activations, federation, 0, 0));
    }

    @Test
    void testCalculatePegoutTxSize_2Inputs_2Outputs() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);
        List<BtcECKey> keys = PegTestUtils.createRandomBtcECKeys(13);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        int inputSize = 2;
        int outputSize = 2;
        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, federation, inputSize, outputSize);

        assertEquals(2058, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 1% in any direction
        int origTxSize = 2076; // Data for 2 inputs, 2 outputs From https://www.blockchain.com/btc/tx/e92cab54ecf738a00083fd8990515247aa3404df4f76ec358d9fe87d95102ae4
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .01;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(keys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(694, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage > 59);

    }

    @Test
    void testCalculatePegoutTxSize_9Inputs_2Outputs() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);
        List<BtcECKey> keys = PegTestUtils.createRandomBtcECKeys(13);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        int inputSize = 9;
        int outputSize = 2;
        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, federation, inputSize, outputSize);

        assertEquals(9002, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 1% in any direction
        int origTxSize = 9069; // Data for 9 inputs, 2 outputs From https://www.blockchain.com/btc/tx/15adf52f7b4b7a7e563fca92aec7bbe8149b87fac6941285a181e6fcd799a1cd
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .01;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(keys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(2866, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage > 59);

    }

    @Test
    void testCalculatePegoutTxSize_10Inputs_20Outputs() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);

        List<BtcECKey> keys = PegTestUtils.createRandomBtcECKeys(13);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a pegout tx with 10 inputs and 20 outputs
        int inputSize = 10;
        int outputSize = 20;
        BtcTransaction pegoutTx = createPegOutTxLegacy(inputSize, outputSize, federation, keys);

        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, federation, inputSize, outputSize);

        assertEquals(10570, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 2% in any direction
        int origTxSize = pegoutTx.bitcoinSerialize().length;
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .02;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(keys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(3752, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage >= 59);

    }

    @Test
    void testCalculatePegoutTxSize_50Inputs_200Outputs() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);
        List<BtcECKey> keys = PegTestUtils.createRandomBtcECKeys(13);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a pegout tx with 50 inputs and 200 outputs
        int inputSize = 50;
        int outputSize = 200;
        BtcTransaction pegoutTx = createPegOutTxLegacy(inputSize, outputSize, federation, keys);

        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, federation, inputSize, outputSize);

        assertEquals(56010, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 2% in any direction
        int origTxSize = pegoutTx.bitcoinSerialize().length;
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .02;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(keys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(21922, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage >= 59);

    }

    @Test
    void testCalculatePegoutTxSize_50Inputs_200Outputs_nonStandardErpFederation() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);
        List<BtcECKey> defaultFederationKeys = Arrays.asList(
            BtcECKey.fromPrivate(Hex.decode("fa01")),
            BtcECKey.fromPrivate(Hex.decode("fa02")),
            BtcECKey.fromPrivate(Hex.decode("fa03"))
        );
        defaultFederationKeys.sort(BtcECKey.PUBKEY_COMPARATOR);

        List<BtcECKey> erpFederationPublicKeys = Arrays.asList(
            BtcECKey.fromPrivate(Hex.decode("fa03")),
            BtcECKey.fromPrivate(Hex.decode("fa04")),
            BtcECKey.fromPrivate(Hex.decode("fa05"))
        );
        erpFederationPublicKeys.sort(BtcECKey.PUBKEY_COMPARATOR);

        FederationArgs federationArgs = new FederationArgs(
            FederationTestUtils.getFederationMembersWithBtcKeys(defaultFederationKeys),
            Instant.ofEpochMilli(1000L),
            0L,
            networkParameters
        );
        ErpFederation nonStandardErpFederation =
            FederationFactory.buildNonStandardErpFederation(federationArgs, erpFederationPublicKeys, 500L, activations);

        // Create a pegout tx with 50 inputs and 200 outputs
        int inputSize = 50;
        int outputSize = 200;
        BtcTransaction pegoutTx = createPegOutTxLegacy(inputSize, outputSize, nonStandardErpFederation, defaultFederationKeys);

        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, nonStandardErpFederation, inputSize, outputSize);

        assertEquals(26510, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 3% in any direction
        int origTxSize = pegoutTx.bitcoinSerialize().length;
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .03;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(defaultFederationKeys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(13172, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage >= 49);
    }

    @ParameterizedTest
    @CsvSource({
        "183, 14",
        "182, 29",
        "181, 43",
        "180, 57"
    })
    void estimateUnsignedSegwitTxVSize_forRecreatedTx_almostExceedingMaxTxSizeAllowed_shouldReturnLessThanMaximumAllowed(int inputsCount, int outputsCount) {
        // arrange
        Federation federation = P2shP2wshErpFederationBuilder.builder().build();

        PegoutTransactionBuilder pegoutTxBuilder = PegoutTransactionBuilder.builder()
            .withActiveFederation(federation)
            .withoutChange();
        Sha256Hash prevTxHash = Sha256Hash.ZERO_HASH;
        Coin inputValue = Coin.COIN;
        for (int i = 0; i < inputsCount; i++) {
            pegoutTxBuilder.withInput(prevTxHash, i, inputValue);
        }
        Coin outputValue = Coin.COIN;
        for (int i = 0; i < outputsCount; i++) {
            Address userAddress = BitcoinTestUtils.createP2PKHAddress(networkParameters, String.valueOf(i));
            pegoutTxBuilder.withOutput(outputValue, userAddress);
        }

        BtcTransaction pegoutTx = pegoutTxBuilder.build();

        // act & assert
        int pegoutTxSize = BridgeUtils.estimateUnsignedSegwitTxVSize(pegoutTx, federation);
        assertTrue(pegoutTxSize < MAX_STANDARD_TX_SIZE_ALLOWED);
    }

    @Test
    void estimateUnsignedSegwitTxVSize_forRealTx_200inputs50outputs() {
        // https://mempool.space/testnet/tx/aa46df617eeabd5a0c1f82dde9d7a9383f698b4ef3bf15141aefd2add562c750
        // arrange
        int realVSize = 96980;
        Federation federation = P2shP2wshErpFederationBuilder.builder().build();

        PegoutTransactionBuilder pegoutTxBuilder = PegoutTransactionBuilder.builder()
            .withActiveFederation(federation)
            .withoutChange();
        int inputsCount = 200;
        Sha256Hash prevTxHash = Sha256Hash.ZERO_HASH;
        Coin inputValue  = Coin.valueOf(5_000);
        for (int i = 0; i < inputsCount; i++) {
            pegoutTxBuilder.withInput(prevTxHash, i, inputValue);
        }

        int outputsCount = 50;
        Coin outputValue = Coin.valueOf(20_000);
        for (int i = 0; i < outputsCount; i++) {
            Address userAddress = Address.fromBase58(networkParameters, "mi2KEWHb9WUBLBm4LCTUx75jWCSr68uxRr");
            pegoutTxBuilder.withOutput(outputValue, userAddress);
        }

        BtcTransaction pegoutTx = pegoutTxBuilder.build();

        // act
        int calculatedPegoutTxSize = BridgeUtils.estimateUnsignedSegwitTxVSize(pegoutTx, federation);

        // assert
        assertEquals(inputsCount, pegoutTx.getInputs().size());
        assertEquals(outputsCount, pegoutTx.getOutputs().size());

        int expectedCalculatedPegoutTxSize = 99511;
        assertEquals(expectedCalculatedPegoutTxSize, calculatedPegoutTxSize);
        // we expect calculated size to be greater than real one
        assertTrue(calculatedPegoutTxSize > realVSize);
        double diff = calculatedPegoutTxSize - realVSize;
        // and the diff to be less than 3%
        assertTrue(diff < realVSize * 0.03);
    }

    @Test
    void testCalculatePegoutTxSize_100Inputs_50Outputs_nonStandardErpFederation() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);
        when(activations.isActive(ConsensusRule.RSKIP305)).thenReturn(true);
        List<BtcECKey> defaultFederationKeys = Arrays.asList(
            BtcECKey.fromPrivate(Hex.decode("fa01")),
            BtcECKey.fromPrivate(Hex.decode("fa02")),
            BtcECKey.fromPrivate(Hex.decode("fa03"))
        );
        defaultFederationKeys.sort(BtcECKey.PUBKEY_COMPARATOR);

        List<BtcECKey> erpFederationPublicKeys = Arrays.asList(
            BtcECKey.fromPrivate(Hex.decode("fa03")),
            BtcECKey.fromPrivate(Hex.decode("fa04")),
            BtcECKey.fromPrivate(Hex.decode("fa05"))
        );
        erpFederationPublicKeys.sort(BtcECKey.PUBKEY_COMPARATOR);

        FederationArgs federationArgs = new FederationArgs(
            FederationTestUtils.getFederationMembersWithBtcKeys(defaultFederationKeys),
            Instant.ofEpochMilli(1000L),
            0L,
            networkParameters
        );
        ErpFederation nonStandardErpFederation =
            FederationFactory.buildNonStandardErpFederation(federationArgs, erpFederationPublicKeys, 500L, activations);

        // Create a pegout tx with 100 inputs and 50 outputs
        int inputSize = 100;
        int outputSize = 50;
        BtcTransaction pegoutTx = createPegOutTxLegacy(inputSize, outputSize, nonStandardErpFederation, defaultFederationKeys);

        int pegoutTxSize = BridgeUtils.simulatePegoutTxSize(activations, nonStandardErpFederation, inputSize, outputSize);

        assertEquals(41810, pegoutTxSize);

        // The difference between the calculated size and a real tx size should be smaller than 3% in any direction
        int origTxSize = pegoutTx.bitcoinSerialize().length;
        int difference = origTxSize - pegoutTxSize;
        double tolerance = origTxSize * .03;

        assertTrue(difference < tolerance && difference > -tolerance);

        ErpFederation p2shP2wshFederation = P2shP2wshErpFederationBuilder.builder()
            .withMembersBtcPublicKeys(defaultFederationKeys)
            .build();

        int pegoutTxSizeSegwit = BridgeUtils.simulatePegoutTxSize(activations, p2shP2wshFederation, inputSize, outputSize);

        assertEquals(15135, pegoutTxSizeSegwit);

        double segWitSavingPercentage = (100 - ((double) pegoutTxSizeSegwit / pegoutTxSize * 100));

        assertTrue(segWitSavingPercentage >= 49);

    }

    @Test
    void getRegularPegoutTxSize_has_proper_calculations() {
        when(activations.isActive(ConsensusRule.RSKIP271)).thenReturn(true);

        BtcECKey key1 = new BtcECKey();
        BtcECKey key2 = new BtcECKey();
        BtcECKey key3 = new BtcECKey();
        List<BtcECKey> keys = Arrays.asList(key1, key2, key3);
        FederationArgs federationArgs = new FederationArgs(
            FederationMember.getFederationMembersFromKeys(keys),
            Instant.now(),
            0,
            networkParameters
        );
        Federation fed = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );

        // Create a pegout tx with two inputs and two outputs
        int inputs = 2;
        BtcTransaction pegoutTx = createPegOutTxLegacy(Collections.emptyList(), inputs, fed, false);

        for (int inputIndex = 0; inputIndex < inputs; inputIndex++) {
            Script inputScript = pegoutTx.getInput(inputIndex).getScriptSig();

            Sha256Hash sighash = pegoutTx.hashForSignature(inputIndex, fed.getRedeemScript(), BtcTransaction.SigHash.ALL, false);

            for (int keyIndex = 0; keyIndex < keys.size() - 1; keyIndex++) {
                BtcECKey key = keys.get(keyIndex);
                BtcECKey.ECDSASignature sig = key.sign(sighash);
                TransactionSignature txSig = new TransactionSignature(sig, BtcTransaction.SigHash.ALL, false);
                byte[] txSigEncoded = txSig.encodeToBitcoin();

                int sigIndex = inputScript.getSigInsertionIndex(sighash, key);
                inputScript = ScriptBuilder.updateScriptWithSignature(inputScript, txSigEncoded, sigIndex, 1, 1);
                pegoutTx.getInput(inputIndex).setScriptSig(inputScript);
            }
        }

        int pegoutTxSize = BridgeUtils.getRegularPegoutTxSize(activations, fed);

        // The difference between the calculated size and a real tx size should be smaller than 10% in any direction
        int difference = pegoutTx.bitcoinSerialize().length - pegoutTxSize;
        double tolerance = pegoutTxSize * .1;
        assertTrue(difference < tolerance && difference > -tolerance);
    }

    private void test_getSpendWallet(boolean isFlyoverCompatible) {
        List<FederationMember> federationMembers =
            FederationTestUtils.getFederationMembersWithBtcKeys(
                Arrays.asList(
                    BtcECKey.fromPublicOnly(Hex.decode("036bb9eab797eadc8b697f0e82a01d01cabbfaaca37e5bafc06fdc6fdd38af894a")),
                    BtcECKey.fromPublicOnly(Hex.decode("031da807c71c2f303b7f409dd2605b297ac494a563be3b9ca5f52d95a43d183cc5"))
                )
            );
        FederationArgs federationArgs = new FederationArgs(
            federationMembers,
            Instant.ofEpochMilli(5005L),
            0L,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs
        );
        Context mockedBtcContext = mock(Context.class);
        when(mockedBtcContext.getParams()).thenReturn(networkParameters);

        List<UTXO> mockedUtxos = new ArrayList<>();
        mockedUtxos.add(mock(UTXO.class));
        mockedUtxos.add(mock(UTXO.class));
        mockedUtxos.add(mock(UTXO.class));

        RskUTXOProvider expectedUtxoProvider = new RskUTXOProvider(networkParameters, mockedUtxos, RskUTXOProvider.BTC_CHAIN_HEAD_HEIGHT_BEFORE_CARDAMOM);
        Wallet wallet = BridgeUtils.getFederationSpendWallet(mockedBtcContext, federation, expectedUtxoProvider, isFlyoverCompatible, null);

        if (isFlyoverCompatible) {
            Assertions.assertEquals(FlyoverCompatibleBtcWalletWithStorage.class, wallet.getClass());
        } else {
            Assertions.assertEquals(BridgeBtcWallet.class, wallet.getClass());
        }

        assertIsWatching(federation.getAddress(), wallet, networkParameters);
        CoinSelector selector = wallet.getCoinSelector();
        Assertions.assertEquals(RskAllowUnconfirmedCoinSelector.class, selector.getClass());
        Assertions.assertSame(expectedUtxoProvider, wallet.getUTXOProvider());
    }

    private void test_getNoSpendWallet(boolean isFlyoverCompatible) {
        List<FederationMember> federationMembers =
            FederationTestUtils.getFederationMembersWithBtcKeys(
                Arrays.asList(
                    BtcECKey.fromPublicOnly(Hex.decode("036bb9eab797eadc8b697f0e82a01d01cabbfaaca37e5bafc06fdc6fdd38af894a")),
                    BtcECKey.fromPublicOnly(Hex.decode("031da807c71c2f303b7f409dd2605b297ac494a563be3b9ca5f52d95a43d183cc5"))
                )
            );
        FederationArgs federationArgs = new FederationArgs(
            federationMembers,
            Instant.ofEpochMilli(5005L),
            0L,
            networkParameters
        );
        Federation federation = FederationFactory.buildStandardMultiSigFederation(
            federationArgs);
        Context mockedBtcContext = mock(Context.class);
        when(mockedBtcContext.getParams()).thenReturn(networkParameters);

        Wallet wallet = BridgeUtils.getFederationNoSpendWallet(mockedBtcContext, federation, isFlyoverCompatible, null);

        if (isFlyoverCompatible) {
            Assertions.assertEquals(FlyoverCompatibleBtcWalletWithStorage.class, wallet.getClass());
        } else {
            Assertions.assertEquals(BridgeBtcWallet.class, wallet.getClass());
        }

        assertIsWatching(federation.getAddress(), wallet, networkParameters);
    }

    private void getAmountSentToAddresses_ok_by_network(BridgeConstants bridgeConstants) {
        Federation activeFederation = PegTestUtils.createFederation(bridgeConstants, "fa03", "fa04");
        Address activeFederationAddress = activeFederation.getAddress();

        Federation retiringFederation = PegTestUtils.createFederation(bridgeConstants, "fa01", "fa02");
        Address retiringFederationAddress = retiringFederation.getAddress();

        Coin valueToTransfer = Coin.COIN;
        BtcTransaction btcTx = new BtcTransaction(bridgeConstants.getBtcParams());
        btcTx.addOutput(valueToTransfer, activeFederationAddress);
        btcTx.addOutput(valueToTransfer, retiringFederationAddress);

        Coin totalAmountExpected = valueToTransfer.multiply(2);

        Assertions.assertEquals(
            totalAmountExpected,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(
                    activeFederationAddress,
                    retiringFederationAddress
                )
            )
        );

        btcTx = new BtcTransaction(bridgeConstants.getBtcParams());
        btcTx.addOutput(valueToTransfer, activeFederationAddress);
        totalAmountExpected = Coin.COIN;
        Assertions.assertEquals(
            totalAmountExpected,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(
                    activeFederationAddress,
                    retiringFederationAddress
                )
            )
        );

        btcTx = new BtcTransaction(bridgeConstants.getBtcParams());
        btcTx.addOutput(valueToTransfer, activeFederationAddress);
        totalAmountExpected = Coin.COIN;
        Assertions.assertEquals(
            totalAmountExpected,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(activeFederationAddress)
            )
        );

        btcTx = new BtcTransaction(bridgeConstants.getBtcParams());
        btcTx.addOutput(valueToTransfer, retiringFederationAddress);
        totalAmountExpected = Coin.COIN;
        Assertions.assertEquals(
            totalAmountExpected,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(retiringFederationAddress)
            )
        );
    }

    @Test
    void getAmountSentToAddresses_ok() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);
        getAmountSentToAddresses_ok_by_network(bridgeConstantsMainnet);
        getAmountSentToAddresses_ok_by_network(bridgeConstantsRegtest);
    }

    private void getAmountSentToAddresses_no_output_for_address_by_network(BridgeConstants bridgeConstants) {
        Federation genesisFederation = FederationTestUtils.getGenesisFederation(bridgeConstantsMainnet.getFederationConstants());
        Address receiver = genesisFederation.getAddress();
        BtcTransaction btcTx = new BtcTransaction(bridgeConstants.getBtcParams());

        Assertions.assertEquals(
            Coin.ZERO,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(receiver)
            )
        );
    }

    @Test
    void getAmountSentToAddresses_no_output_for_address() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);
        getAmountSentToAddresses_no_output_for_address_by_network(bridgeConstantsMainnet);
        getAmountSentToAddresses_no_output_for_address_by_network(bridgeConstantsRegtest);
    }

    private void getAmountSentToAddresses_output_value_is_0_by_network(BridgeConstants bridgeConstants) {
        Federation genesisFederation = FederationTestUtils.getGenesisFederation(bridgeConstantsMainnet.getFederationConstants());
        Address receiver = genesisFederation.getAddress();

        Coin valueToTransfer = Coin.ZERO;

        BtcTransaction btcTx = new BtcTransaction(bridgeConstants.getBtcParams());
        btcTx.addOutput(valueToTransfer, receiver);

        Assertions.assertEquals(
            Coin.ZERO,
            BridgeUtils.getAmountSentToAddresses(
                activations,
                bridgeConstants.getBtcParams(),
                new Context(bridgeConstants.getBtcParams()),
                btcTx,
                Arrays.asList(receiver)
            )
        );
    }

    @Test
    void getAmountSentToAddresses_output_value_is_0() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);
        getAmountSentToAddresses_output_value_is_0_by_network(bridgeConstantsMainnet);
        getAmountSentToAddresses_output_value_is_0_by_network(bridgeConstantsRegtest);
    }

    private void test_serializeBtcAddressWithVersion(boolean isRskip284Active, Address address, byte[] serializedVersion, byte[] serializedAddress) {
        when(activations.isActive(ConsensusRule.RSKIP284)).thenReturn(isRskip284Active);

        byte[] addressWithVersionBytes = BridgeUtils.serializeBtcAddressWithVersion(activations, address);
        int expectedLength = serializedVersion.length + serializedAddress.length;
        Assertions.assertEquals(expectedLength, addressWithVersionBytes.length);

        byte[] versionBytes = new byte[serializedVersion.length];
        System.arraycopy(addressWithVersionBytes, 0, versionBytes, 0, serializedVersion.length);

        byte[] addressBytes = new byte[serializedAddress.length];
        System.arraycopy(addressWithVersionBytes, serializedVersion.length, addressBytes, 0, serializedAddress.length);

        Assertions.assertArrayEquals(serializedVersion, versionBytes);
        Assertions.assertArrayEquals(serializedAddress, addressBytes);
    }

    private void test_deserializeBtcAddressWithVersion(boolean isRskip284Active, String networkId, byte[] serializedAddress,
        int expectedVersion, byte[] expectedHash, String expectedAddress) throws BridgeIllegalArgumentException {

        when(activations.isActive(ConsensusRule.RSKIP284)).thenReturn(isRskip284Active);

        BridgeConstants bridgeConstants = networkId.equals(NetworkParameters.ID_MAINNET) ?
            BridgeMainNetConstants.getInstance() :
            new BridgeRegTestConstants();

        Address address = BridgeUtils.deserializeBtcAddressWithVersion(
            bridgeConstants.getBtcParams(),
            activations,
            serializedAddress
        );

        Assertions.assertEquals(expectedVersion, address.getVersion());
        Assertions.assertArrayEquals(expectedHash, address.getHash160());
        Assertions.assertEquals(expectedAddress, address.toBase58());
    }

    private void assertIsWatching(Address address, Wallet wallet, NetworkParameters parameters) {
        List<Script> watchedScripts = wallet.getWatchedScripts();
        Assertions.assertEquals(1, watchedScripts.size());
        Script watchedScript = watchedScripts.get(0);
        Assertions.assertTrue(watchedScript.isPayToScriptHash());
        Assertions.assertEquals(address.toString(), watchedScript.getToAddress(parameters).toString());
    }

    private void isFreeBridgeTx(boolean expected, RskAddress destinationAddress, byte[] privKeyBytes) {
        SignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
            new RepositoryBtcBlockStoreWithCache.Factory(constants.getBridgeConstants().getBtcParams()),
            constants.getBridgeConstants(),
            activationConfig,
                signatureCache);

        Bridge bridge = new Bridge(PrecompiledContracts.BRIDGE_ADDR, constants, activationConfig, bridgeSupportFactory, signatureCache);
        org.ethereum.core.Transaction rskTx = CallTransaction.createCallTransaction(
            0,
            1,
            1,
            destinationAddress,
            0,
            Bridge.UPDATE_COLLECTIONS, constants.getChainId());
        rskTx.sign(privKeyBytes);

        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = createRepository();
        Block rskExecutionBlock = new BlockGenerator().createChildBlock(getGenesisInstance(trieStore));
        bridge.init(rskTx, rskExecutionBlock, repository.startTracking(), null, null, null);
        Assertions.assertEquals(expected, BridgeUtils.isFreeBridgeTx(rskTx, constants, activationConfig.forBlock(rskExecutionBlock.getNumber()), signatureCache));
    }

    private Genesis getGenesisInstance(TrieStore trieStore) {
        return new TestGenesisLoader(trieStore, "frontier.json", constants.getInitialNonce(), false, true, true).load();
    }

    private ErpFederation createNonStandardErpFederation() {
        Federation genesisFederation = FederationTestUtils.getGenesisFederationLegacy(bridgeConstantsRegtest.getFederationConstants());
        FederationArgs genesisFederationArgs = genesisFederation.getArgs();
        List<BtcECKey> erpPubKeys = bridgeConstantsRegtest.getFederationConstants().getErpFedPubKeysList();
        long activationDelay = bridgeConstantsRegtest.getFederationConstants().getErpFedActivationDelay();

        return FederationFactory.buildNonStandardErpFederation(genesisFederationArgs, erpPubKeys, activationDelay, activations);
    }

    private BtcTransaction createPegOutTxLegacy(
        List<byte[]> signatures,
        int inputsToAdd,
        Federation federation,
        boolean isFlyover
    ) {
        // Setup
        Address address;
        byte[] program;

        if (federation == null) {
            federation = FederationTestUtils.getGenesisFederationLegacy(bridgeConstantsRegtest.getFederationConstants());
        }

        if (isFlyover) {
            Keccak256 flyoverDerivationHash = RskTestUtils.createHash(1);

            Script flyoverRedeemScript = FlyoverRedeemScriptBuilderImpl.builder().of(
                flyoverDerivationHash,
                federation.getRedeemScript()
            );

            Script flyoverP2SH = getFlyoverFederationOutputScript(flyoverRedeemScript, federation.getFormatVersion());
            address = Address.fromP2SHHash(networkParameters, flyoverP2SH.getPubKeyHash());
            program = flyoverRedeemScript.getProgram();

        } else {
            address = federation.getAddress();
            program = federation.getRedeemScript().getProgram();
        }

        // Build prev btc tx
        BtcTransaction prevTx = new BtcTransaction(networkParameters);
        TransactionOutput prevOut = new TransactionOutput(networkParameters, prevTx, Coin.FIFTY_COINS, address);
        prevTx.addOutput(prevOut);

        // Build btc tx to be signed
        BtcTransaction btcTx = new BtcTransaction(networkParameters);

        // Add inputs
        for (int i = 0; i < inputsToAdd; i++) {
            btcTx.addInput(prevOut);
        }

        Script scriptSig;

        if (signatures.isEmpty()) {
            scriptSig = PegTestUtils.createBaseInputScriptThatSpendsFromTheFederation(federation);
        } else {
            scriptSig = ScriptBuilder.createMultiSigInputScriptBytes(signatures, program);
        }

        // Sign inputs
        for (int i = 0; i < inputsToAdd; i++) {
            btcTx.getInput(i).setScriptSig(scriptSig);
        }

        TransactionOutput output = new TransactionOutput(
            networkParameters,
            btcTx,
            Coin.COIN,
            new BtcECKey().toAddress(networkParameters)
        );
        btcTx.addOutput(output);

        TransactionOutput changeOutput = new TransactionOutput(
            networkParameters,
            btcTx,
            Coin.COIN,
            federation.getAddress()
        );
        btcTx.addOutput(changeOutput);

        return btcTx;
    }

    private BtcTransaction createPegOutTxLegacy(int inputSize, int outputSize, Federation federation, List<BtcECKey> keys) {
        Address randomAddress = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);

        TransactionInput transInput = new TransactionInput(
            networkParameters,
            btcTx,
            new byte[]{},
            new TransactionOutPoint(networkParameters, 0, Sha256Hash.ZERO_HASH)
        );

        // Add inputs
        for (int i = 0; i < inputSize; i++) {
            btcTx.addInput(transInput);
            // sign input
            signWithNecessaryKeys(federation, keys, transInput, btcTx);
        }

        // Add outputs
        for (int i = 0; i < outputSize; i++) {
            btcTx.addOutput(Coin.COIN, randomAddress);
        }

        return btcTx;
    }

    private BtcTransaction createPegOutTxLegacy(List<byte[]> signatures, int inputsToAdd) {
        return createPegOutTxLegacy(signatures, inputsToAdd, null, false);
    }

    private BtcTransaction createPegOutTxForFlyover(List<byte[]> signatures, int inputsToAdd, Federation federation) {
        return createPegOutTxLegacy(signatures, inputsToAdd, federation, true);
    }

    private byte[] generatePrivKey() {
        SecureRandom random = new SecureRandom();
        byte[] privKey = new byte[32];
        random.nextBytes(privKey);
        return privKey;
    }

    private void signWithNecessaryKeys(
        Federation federation,
        List<BtcECKey> privateKeys,
        TransactionInput txIn,
        BtcTransaction tx) {

        signWithNecessaryKeys(
            federation,
            federation.getRedeemScript(),
            privateKeys,
            txIn,
            tx
        );
    }

    private void signWithNecessaryKeys(
        Federation federation,
        Script federationRedeemScript,
        List<BtcECKey> privateKeys,
        TransactionInput txIn,
        BtcTransaction tx) {

        signWithNKeys(
            federation,
            federationRedeemScript,
            privateKeys,
            txIn,
            tx,
            federation.getNumberOfSignaturesRequired()
        );
    }

    private void signWithNKeys(
        Federation federation,
        Script federationRedeemScript,
        List<BtcECKey> privateKeys,
        TransactionInput txIn,
        BtcTransaction tx,
        int numberOfSignatures) {

        Script scriptPubKey = federation.getP2SHScript();
        RedeemData redeemData = RedeemData.of(federation.getBtcPublicKeys(), federationRedeemScript);
        Script inputScript = scriptPubKey.createEmptyInputScript(redeemData.keys.get(0), redeemData.redeemScript);

        txIn.setScriptSig(inputScript);

        Sha256Hash sighash = tx.hashForSignature(
            0,
            federationRedeemScript,
            BtcTransaction.SigHash.ALL,
            false
        );

        for (int i = 0; i < numberOfSignatures; i++) {
            inputScript = signWithOneKey(federation, privateKeys, inputScript, sighash, i);
        }
        txIn.setScriptSig(inputScript);
    }

    private Script signWithOneKey(
        Federation federation,
        List<BtcECKey> privateKeys,
        Script inputScript,
        Sha256Hash sighash,
        int federatorIndex) {

        BtcECKey federatorPrivKey = privateKeys.get(federatorIndex);
        BtcECKey federatorPublicKey = federation.getBtcPublicKeys().get(federatorIndex);

        BtcECKey.ECDSASignature sig = federatorPrivKey.sign(sighash);
        TransactionSignature txSig = new TransactionSignature(sig, BtcTransaction.SigHash.ALL, false);

        int sigIndex = inputScript.getSigInsertionIndex(sighash, federatorPublicKey);
        inputScript = ScriptBuilder.updateScriptWithSignature(inputScript, txSig.encodeToBitcoin(), sigIndex, 1, 1);

        return inputScript;
    }

    @Test
    void testValidateFlyoverPeginValue_sent_zero_amount_before_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Address btcAddressReceivingFunds = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Context btcContext = new Context(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(Coin.ZERO, btcAddressReceivingFunds);
        /* Send funds also to random addresses in order to assure the method distinguishes that those funds
        were not sent to the given address(normally the federation address */
        btcTx.addOutput(Coin.COIN, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));
        btcTx.addOutput(Coin.COIN, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));

        Assertions.assertEquals(
            FlyoverTxResponseCode.UNPROCESSABLE_TX_VALUE_ZERO_ERROR,
            BridgeUtils.validateFlyoverPeginValue(
                activations,
                bridgeConstantsRegtest,
                btcContext,
                btcTx,
                Collections.singletonList(btcAddressReceivingFunds)
            )
        );
    }

    @Test
    void testValidateFlyoverPeginValue_sent_one_utxo_with_amount_below_minimum_before_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Address addressReceivingFundsBelowMinimum = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address addressReceivingFundsAboveMinimum = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());

        Coin valueBelowMinimum = bridgeConstantsRegtest.getMinimumPeginTxValue(activations).minus(Coin.SATOSHI);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(valueBelowMinimum, addressReceivingFundsBelowMinimum);
        btcTx.addOutput(Coin.COIN, addressReceivingFundsAboveMinimum);

        Assertions.assertEquals(
            FlyoverTxResponseCode.VALID_TX,
            BridgeUtils.validateFlyoverPeginValue(
                activations,
                bridgeConstantsRegtest,
                btcContext,
                btcTx,
                Arrays.asList(addressReceivingFundsBelowMinimum, addressReceivingFundsAboveMinimum)
            )
        );
    }

    @Test
    void testValidateFlyoverPeginValue_sent_one_utxo_with_amount_below_minimum_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);

        Context btcContext = new Context(networkParameters);
        Address btcAddressReceivingFunds = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        Coin valueBelowMinimum = bridgeConstantsRegtest.getMinimumPeginTxValue(activations).minus(Coin.SATOSHI);
        btcTx.addOutput(valueBelowMinimum, btcAddressReceivingFunds);
        btcTx.addOutput(Coin.COIN, btcAddressReceivingFunds);

        Assertions.assertEquals(
            FlyoverTxResponseCode.UNPROCESSABLE_TX_UTXO_AMOUNT_SENT_BELOW_MINIMUM_ERROR,
            BridgeUtils.validateFlyoverPeginValue(
                activations,
                bridgeConstantsRegtest,
                btcContext,
                btcTx,
                Arrays.asList(btcAddressReceivingFunds)
            )
        );
    }

    @Test
    void testValidateFlyoverPeginValue_funds_sent_equal_to_minimum_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);

        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());
        Address btcAddressReceivingFundsEqualToMin = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address secondBtcAddressReceivingFundsEqualToMin = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        Coin minimumPegInTxValue = bridgeConstantsRegtest.getMinimumPeginTxValue(activations);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(minimumPegInTxValue, btcAddressReceivingFundsEqualToMin);
        btcTx.addOutput(minimumPegInTxValue, secondBtcAddressReceivingFundsEqualToMin);

        Assertions.assertEquals(
            FlyoverTxResponseCode.VALID_TX,
            BridgeUtils.validateFlyoverPeginValue(
                activations,
                bridgeConstantsRegtest,
                btcContext,
                btcTx,
                Arrays.asList(btcAddressReceivingFundsEqualToMin, secondBtcAddressReceivingFundsEqualToMin)
            )
        );
    }

    @Test
    void testValidateFlyoverPeginValue_funds_sent_above_minimum_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);

        Address btcAddressReceivingFundsEqualToMin = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddressReceivingFundsAboveMin = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());

        Coin minimumPegInTxValue = bridgeConstantsRegtest.getMinimumPeginTxValue(activations);
        Coin aboveMinimumPegInTxValue = minimumPegInTxValue.plus(Coin.SATOSHI);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(minimumPegInTxValue, btcAddressReceivingFundsEqualToMin);
        btcTx.addOutput(aboveMinimumPegInTxValue, btcAddressReceivingFundsAboveMin);

        Assertions.assertEquals(
            FlyoverTxResponseCode.VALID_TX,
            BridgeUtils.validateFlyoverPeginValue(
                activations,
                bridgeConstantsRegtest,
                btcContext,
                btcTx,
                Arrays.asList(btcAddressReceivingFundsEqualToMin, btcAddressReceivingFundsAboveMin)
            )
        );
    }

    @Test
    void testGetUTXOsSentToAddresses_multiple_utxos_sent_to_random_address_and_one_utxo_sent_to_bech32_address_before_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());
        Address btcAddress = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        TransactionOutput bech32Output = PegTestUtils.createBech32Output(networkParameters, Coin.COIN);
        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(bech32Output);
        btcTx.addOutput(Coin.COIN, btcAddress);
        btcTx.addOutput(Coin.ZERO, btcAddress);
        btcTx.addOutput(Coin.COIN, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));

        List<Address> addresses = Collections.singletonList(btcAddress);
        Assertions.assertThrows(ScriptException.class, () -> BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            addresses
        ));
    }

    @Test
    void testGetUTXOsSentToAddresses_multiple_utxo_sent_to_multiple_addresses_before_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());
        Address btcAddress1 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress2 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress3 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress4 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(Coin.COIN, btcAddress1);
        btcTx.addOutput(Coin.ZERO, btcAddress1);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress3);
        btcTx.addOutput(Coin.COIN, btcAddress4);

        List<UTXO> expectedResult = new ArrayList<>();
        Sha256Hash transactionHash = btcTx.getHash();
        List<Coin> utxoValues = Arrays.asList(Coin.COIN, Coin.ZERO);
        for (int i = 0; i < utxoValues.size(); i++) {
            UTXO utxo = UTXOBuilder.builder()
                .withTransactionHash(transactionHash)
                .withOutpointIndex(i)
                .withValue(utxoValues.get(i))
                .build();
            expectedResult.add(utxo);
        }

        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            /* Only the first address in the list is used to pick the utxos sent.
            This is due the legacy logic before RSKIP293 */
            Arrays.asList(btcAddress1, btcAddress2, btcAddress3)
        );

        Assertions.assertArrayEquals(expectedResult.toArray(), foundUTXOs.toArray());

        Coin amount = foundUTXOs.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Coin expectedAmount = expectedResult.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Assertions.assertEquals(amount, expectedAmount);
    }

    @Test
    void testGetUTXOsSentToAddresses_no_utxo_sent_to_given_address_before_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Context btcContext = new Context(bridgeConstantsRegtest.getBtcParams());
        Address btcAddress1 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress3 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress4 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(bridgeConstantsRegtest.getBtcParams());
        btcTx.addOutput(Coin.COIN, btcAddress1);
        btcTx.addOutput(Coin.ZERO, btcAddress1);
        btcTx.addOutput(Coin.COIN, btcAddress3);
        btcTx.addOutput(Coin.COIN, btcAddress4);

        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            /* Even we are passing three address, only the first one in the list will be use to pick the utxos sent to
            it. This is due the legacy logic before RSKIP293 */
            Arrays.asList(PegTestUtils.createRandomP2PKHBtcAddress(networkParameters), btcAddress1, btcAddress3)
        );

        Assertions.assertTrue(foundUTXOs.isEmpty());
    }

    @Test
    void testGetUTXOsSentToAddresses_multiple_utxos_sent_to_random_address_and_one_utxo_sent_to_bech32_address_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);

        Context btcContext = new Context(networkParameters);
        Address btcAddress = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        TransactionOutput bech32Output = PegTestUtils.createBech32Output(networkParameters, Coin.COIN);
        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(bech32Output);
        btcTx.addOutput(Coin.COIN, btcAddress);
        btcTx.addOutput(Coin.ZERO, btcAddress);
        btcTx.addOutput(Coin.COIN, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));

        List<UTXO> expectedResult = new ArrayList<>();
        Sha256Hash transactionHash = btcTx.getHash();
        List<Coin> utxoValues = Arrays.asList(Coin.COIN, Coin.ZERO);
        for (int i = 0; i < utxoValues.size(); i++) {
            UTXO utxo = UTXOBuilder.builder()
                .withTransactionHash(transactionHash)
                .withOutpointIndex(i + 1)
                .withValue(utxoValues.get(i))
                .build();
            expectedResult.add(utxo);
        }

        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            Collections.singletonList(btcAddress)
        );

        Assertions.assertArrayEquals(expectedResult.toArray(), foundUTXOs.toArray());

        Coin amount = foundUTXOs.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Coin expectedAmount = expectedResult.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Assertions.assertEquals(amount, expectedAmount);
    }

    @Test
    void testGetUTXOsSentToAddresses_multiple_utxo_sent_to_multiple_addresses_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(true);

        Context btcContext = new Context(networkParameters);
        Address btcAddress1 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress2 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress3 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress4 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(Coin.COIN, btcAddress1);
        btcTx.addOutput(Coin.ZERO, btcAddress1);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress3);
        btcTx.addOutput(Coin.COIN, btcAddress4);

        List<UTXO> expectedResult = new ArrayList<>();
        Sha256Hash transactionHash = btcTx.getHash();
        List<Coin> utxoValues = Arrays.asList(Coin.COIN, Coin.ZERO, Coin.COIN, Coin.COIN, Coin.COIN);
        for (int i = 0; i < utxoValues.size(); i++) {
            UTXO utxo = UTXOBuilder.builder()
                .withTransactionHash(transactionHash)
                .withOutpointIndex(i)
                .withValue(utxoValues.get(i))
                .build();
            expectedResult.add(utxo);
        }

        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            Arrays.asList(
                btcAddress1,
                btcAddress2,
                btcAddress3,
                PegTestUtils.createRandomP2PKHBtcAddress(networkParameters),
                PegTestUtils.createRandomP2PKHBtcAddress(networkParameters)
            )
        );

        Assertions.assertArrayEquals(expectedResult.toArray(), foundUTXOs.toArray());

        Coin amount = foundUTXOs.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Coin expectedAmount = expectedResult.stream().map(UTXO::getValue).reduce(Coin.ZERO, Coin::add);
        Assertions.assertEquals(amount, expectedAmount);
    }

    @Test
    void testGetUTXOsSentToAddresses_no_utxo_sent_to_given_address_after_RSKIP293() {
        when(activations.isActive(ConsensusRule.RSKIP293)).thenReturn(false);

        Context btcContext = new Context(networkParameters);
        Address btcAddress1 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress2 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress3 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);
        Address btcAddress4 = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(Coin.COIN, btcAddress1);
        btcTx.addOutput(Coin.ZERO, btcAddress1);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress2);
        btcTx.addOutput(Coin.COIN, btcAddress3);
        btcTx.addOutput(Coin.COIN, btcAddress4);

        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            activations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            Arrays.asList(PegTestUtils.createRandomP2PKHBtcAddress(networkParameters))
        );

        Assertions.assertTrue(foundUTXOs.isEmpty());
    }

    @Test
    void getHeightForNewUtxos_forVetiver_shouldReturnZero() {
        // arrange
        ActivationConfig.ForBlock vetiverActivations = ActivationConfigsForTest.vetiver900().forBlock(0);

        // act
        int heightForNewUtxos = BridgeUtils.getHeightForNewUtxos(vetiverActivations, BTC_TX_HEIGHT);

        // assert
        assertEquals(UTXO_HEIGHT_BEFORE_CARDAMOM, heightForNewUtxos);
    }

    @Test
    void getHeightForNewUtxos_forCardamom_shouldReturnBtcTxHeight() {
        // arrange
        ActivationConfig.ForBlock cardamomActivations = ActivationConfigsForTest.cardamom1000().forBlock(0);

        // act
        int heightForNewUtxos = BridgeUtils.getHeightForNewUtxos(cardamomActivations, BTC_TX_HEIGHT);

        // assert
        assertEquals(BTC_TX_HEIGHT, heightForNewUtxos);
    }

    @Test
    void getUTXOsSentToAddresses_forVetiver_shouldReturnUtxosWithZeroHeight() {
        // arrange
        ActivationConfig.ForBlock vetiverActivations = ActivationConfigsForTest.vetiver900().forBlock(0);
        Context btcContext = new Context(networkParameters);
        Address btcAddress = BitcoinTestUtils.createP2PKHAddress(networkParameters, "btcAddress");
        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        TransactionOutput outputToAddress = btcTx.addOutput(Coin.COIN, btcAddress);
        List<UTXO> expectedUTXOs = List.of(
            UTXOBuilder.builder()
                .withTransactionHash(btcTx.getHash())
                .withOutpointIndex(outputToAddress.getIndex())
                .withValue(outputToAddress.getValue())
                .withBlockHeight(UTXO_HEIGHT_BEFORE_CARDAMOM)
                .withScriptPubKey(outputToAddress.getScriptPubKey())
                .build()
        );

        // act
        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            vetiverActivations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            List.of(btcAddress)
        );

        // assert
        assertUtxosAreEqual(expectedUTXOs, foundUTXOs);
    }

    @Test
    void getUTXOsSentToAddresses_shouldReturnUtxosWithBtcTxHeight() {
        // arrange
        ActivationConfig.ForBlock allActivations = ActivationConfigsForTest.all().forBlock(0);
        Context btcContext = new Context(networkParameters);
        Address btcAddress = BitcoinTestUtils.createP2PKHAddress(networkParameters, "btcAddress");
        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        TransactionOutput outputToAddress = btcTx.addOutput(Coin.COIN, btcAddress);
        List<UTXO> expectedUTXOs = List.of(
            UTXOBuilder.builder()
                .withTransactionHash(btcTx.getHash())
                .withOutpointIndex(outputToAddress.getIndex())
                .withValue(outputToAddress.getValue())
                .withBlockHeight(BTC_TX_HEIGHT)
                .withScriptPubKey(outputToAddress.getScriptPubKey())
                .build()
        );

        // act
        List<UTXO> foundUTXOs = BridgeUtils.getUTXOsSentToAddresses(
            allActivations,
            networkParameters,
            btcContext,
            btcTx,
            BTC_TX_HEIGHT,
            List.of(btcAddress)
        );

        // assert
        assertUtxosAreEqual(expectedUTXOs, foundUTXOs);
    }

    @Test
    void getUtxosSentToWallet_whenOutputsAreSentToTheWalletAndToOtherAddresses_shouldReturnOnlyTheWalletUtxos() {
        Federation federation = P2shP2wshErpFederationBuilder.builder().build();
        Wallet federationWallet = BridgeUtils.getFederationNoSpendWallet(new Context(networkParameters), federation, false, null);
        Address federationAddress = federation.getAddress();
        Address userAddress = PegTestUtils.createRandomP2PKHBtcAddress(networkParameters);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(Coin.COIN, userAddress);
        btcTx.addOutput(Coin.COIN, federationAddress);
        btcTx.addOutput(Coin.CENT, userAddress);
        btcTx.addOutput(Coin.FIFTY_COINS, federationAddress);

        int btcTxHeight = 10;
        List<UTXO> foundUtxos = BridgeUtils.getUtxosSentToWallet(btcTx, federationWallet, btcTxHeight);

        Script federationOutputScript = federation.getP2SHScript();
        List<UTXO> expectedUtxos = List.of(
            UTXOBuilder.builder()
                .withTransactionHash(btcTx.getHash())
                .withOutpointIndex(1)
                .withValue(Coin.COIN)
                .withBlockHeight(btcTxHeight)
                .withScriptPubKey(federationOutputScript)
                .build(),
            UTXOBuilder.builder()
                .withTransactionHash(btcTx.getHash())
                .withOutpointIndex(3)
                .withValue(Coin.FIFTY_COINS)
                .withBlockHeight(btcTxHeight)
                .withScriptPubKey(federationOutputScript)
                .build()
        );
        assertEquals(expectedUtxos, foundUtxos);
    }

    @Test
    void getUtxosSentToWallet_whenNoOutputIsSentToTheWallet_shouldReturnAnEmptyList() {
        Federation federation = P2shP2wshErpFederationBuilder.builder().build();
        Wallet federationWallet = BridgeUtils.getFederationNoSpendWallet(new Context(networkParameters), federation, false, null);

        BtcTransaction btcTx = new BtcTransaction(networkParameters);
        btcTx.addOutput(Coin.COIN, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));
        btcTx.addOutput(Coin.CENT, PegTestUtils.createRandomP2PKHBtcAddress(networkParameters));

        int btcTxHeight = 10;
        List<UTXO> foundUtxos = BridgeUtils.getUtxosSentToWallet(btcTx, federationWallet, btcTxHeight);

        assertTrue(foundUtxos.isEmpty());
    }

    @Nested
    class CalculateMigrationTransactionOutputsValuesTest {

        Coin migrationValuePerOutput;
        int maxOutputsPerMigrationTransaction;
        Coin largeMultipleOutputsThreshold;

        @BeforeEach
        void setUp() {
            migrationValuePerOutput = bridgeConstantsMainnet.getMigrationValueForMultipleOutputs();
            maxOutputsPerMigrationTransaction = bridgeConstantsMainnet.getMaxOutputsPerMigrationTransaction();
            largeMultipleOutputsThreshold = BridgeUtils.getLargeMultipleOutputsThresholdBtcValue(bridgeConstantsMainnet);
        }

        @Nested
        class WithValueBelowMTMUThreshold {

            @Test
            void withValueJustBelowMigrationValueForMultipleOutputs_shouldReturnOneOutputWithTheTotalValue() {
                // Arrange
                Coin value = migrationValuePerOutput.subtract(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    1,
                    value
                );
            }

            @Test
            void withValueAtMigrationValueForMultipleOutputs_shouldReturnOneOutputWithTheTotalValue() {
                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(migrationValuePerOutput, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    1,
                    migrationValuePerOutput
                );
            }

            @Test
            void withValueJustBelowTwoTimesMigrationValueForMultipleOutputs_shouldReturnOneOutputWithTheTotalValue() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(2).subtract(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    1,
                    value
                );
            }
        }

        @Nested
        class WithValueBetweenMTMUAndLargeMTMUThreshold {

            @Test
            void withValueAtTwoTimesMigrationValueForMultipleOutputs_shouldReturnTwoOutputsEachWithMigrationValuePerOutput() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(2);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    2,
                    migrationValuePerOutput
                );
            }

            @Test
            void withValueAtTwoTimesMigrationValueForMultipleOutputsPlusOneSatoshi_shouldReturnTwoOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(2).add(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    2,
                    migrationValuePerOutput,
                    migrationValuePerOutput.add(Coin.SATOSHI)
                );
            }

            @Test
            void withValueJustBelowThreeTimesMigrationValueForMultipleOutputs_shouldReturnTwoOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(3).subtract(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                Coin expectedLastOutputValue = migrationValuePerOutput.multiply(2).subtract(Coin.SATOSHI);
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    2,
                    migrationValuePerOutput,
                    expectedLastOutputValue
                );
            }

            @Test
            void withValueAtThreeTimesMigrationValueForMultipleOutputs_shouldReturnThreeOutputsEachWithMigrationValuePerOutput() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(3);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    3,
                    migrationValuePerOutput
                );
            }

            @Test
            void withValueAtThreeTimesMigrationValueForMultipleOutputsPlusOneSatoshi_shouldReturnThreeOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = migrationValuePerOutput.multiply(3).add(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    3,
                    migrationValuePerOutput,
                    migrationValuePerOutput.add(Coin.SATOSHI)
                );
            }

            @Test
            void withValueJustBelowLargeMultipleOutputsThreshold_shouldReturnMaxOutputsMinusOneOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = largeMultipleOutputsThreshold.subtract(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                Coin expectedLastOutputValue = migrationValuePerOutput.multiply(2).subtract(Coin.SATOSHI);
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    maxOutputsPerMigrationTransaction - 1,
                    migrationValuePerOutput,
                    expectedLastOutputValue
                );
            }
        }

        @Nested
        class WithValueAboveLargeMTMUThreshold {

            @Test
            void withValueAtLargeMultipleOutputsThreshold_shouldReturnValueSplitInFiftyOutputs() {
                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(largeMultipleOutputsThreshold, bridgeConstantsMainnet);

                // Assert
                assertOutputsValues(
                    outputs,
                    maxOutputsPerMigrationTransaction,
                    migrationValuePerOutput
                );
            }

            @Test
            void withValueAtLargeMultipleOutputsThresholdPlusOneSatoshi_shouldReturnValueSplitInFiftyOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = largeMultipleOutputsThreshold.add(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    maxOutputsPerMigrationTransaction,
                    migrationValuePerOutput,
                    migrationValuePerOutput.add(Coin.SATOSHI)
                );
            }

            @Test
            void withValueAtTwoTimesLargeMultipleOutputsThreshold_shouldReturnValueSplitInFiftyOutputs() {
                // Arrange
                Coin value = largeMultipleOutputsThreshold.multiply(2);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                Coin expectedValuePerOutput = migrationValuePerOutput.multiply(2);
                assertOutputsValues(
                    outputs,
                    maxOutputsPerMigrationTransaction,
                    expectedValuePerOutput
                );
            }

            @Test
            void withValueAtTwoTimesLargeMultipleOutputsThresholdPlusOneSatoshi_shouldReturnValueSplitInFiftyOutputsWithTheRemainderInTheLastOne() {
                // Arrange
                Coin value = largeMultipleOutputsThreshold.multiply(2).add(Coin.SATOSHI);

                // Act
                List<Coin> outputs = calculateMigrationTransactionOutputsValues(value, bridgeConstantsMainnet);

                // Assert
                Coin expectedValuePerOutput = migrationValuePerOutput.multiply(2);
                Coin expectedLastOutputValue = expectedValuePerOutput.add(Coin.SATOSHI);
                assertOutputsValuesWithTheRemainderInTheLastOne(
                    outputs,
                    maxOutputsPerMigrationTransaction,
                    expectedValuePerOutput,
                    expectedLastOutputValue
                );
            }
        }

        private void assertOutputsValues(
            List<Coin> outputs,
            int expectedOutputsCount,
            Coin expectedValuePerOutput
        ) {
            assertEquals(expectedOutputsCount, outputs.size());
            outputs.forEach(output -> assertEquals(expectedValuePerOutput, output));
        }

        private void assertOutputsValuesWithTheRemainderInTheLastOne(
            List<Coin> outputs,
            int expectedOutputsCount,
            Coin expectedValuePerOutput,
            Coin expectedLastOutputValue
        ) {
            assertEquals(expectedOutputsCount, outputs.size());
            for (int i = 0; i < expectedOutputsCount - 1; i++) {
                assertEquals(expectedValuePerOutput, outputs.get(i));
            }
            assertEquals(expectedLastOutputValue, outputs.get(expectedOutputsCount - 1));
        }
    }

    @Nested
    class SpendWalletCoinbaseMaturity {
        private static final int COINBASE_MATURITY_IN_BTC_BLOCKS = 100;
        private static final int UTXO_BTC_BLOCK_HEIGHT = 870_000;

        private final NetworkParameters btcMainnetParams = BridgeMainNetConstants.getInstance().getBtcParams();
        private final Context btcContext = new Context(btcMainnetParams);
        private final ActivationConfig.ForBlock allActivations = ActivationConfigsForTest.all().forBlock(0);
        private final Federation federation = P2shP2wshErpFederationBuilder.builder().build();
        private final BridgeStorageProvider bridgeStorageProvider = new BridgeStorageProvider(
            createRepository(),
            btcMainnetParams,
            allActivations
        );

        @Test
        void getFederationSpendWallet_withCoinbaseUtxoOneBlockBeforeMaturity_shouldNotCountItInBalance() {
            int btcChainHeadHeight = UTXO_BTC_BLOCK_HEIGHT + COINBASE_MATURITY_IN_BTC_BLOCKS - 2;
            Wallet wallet = buildSpendWallet(List.of(buildCoinbaseFederationUtxo(UTXO_BTC_BLOCK_HEIGHT)), btcChainHeadHeight);

            assertEquals(Coin.ZERO, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_withCoinbaseUtxoAtMaturity_shouldCountItInBalance() {
            int btcChainHeadHeight = UTXO_BTC_BLOCK_HEIGHT + COINBASE_MATURITY_IN_BTC_BLOCKS - 1;
            Wallet wallet = buildSpendWallet(List.of(buildCoinbaseFederationUtxo(UTXO_BTC_BLOCK_HEIGHT)), btcChainHeadHeight);

            assertEquals(Coin.COIN, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_withNonCoinbaseUtxoAtChainHead_shouldCountItInBalance() {
            Wallet wallet = buildSpendWallet(List.of(buildNonCoinbaseFederationUtxo(UTXO_BTC_BLOCK_HEIGHT)), UTXO_BTC_BLOCK_HEIGHT);

            assertEquals(Coin.COIN, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_withImmatureCoinbaseUtxoAndAnotherUtxo_shouldCountOnlyTheOtherUtxoInBalance() {
            List<UTXO> utxos = List.of(
                buildNonCoinbaseFederationUtxo(UTXO_BTC_BLOCK_HEIGHT),
                buildCoinbaseFederationUtxo(UTXO_BTC_BLOCK_HEIGHT)
            );
            Wallet wallet = buildSpendWallet(utxos, UTXO_BTC_BLOCK_HEIGHT);

            assertEquals(Coin.COIN, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_preRSKIP643_withCoinbaseUtxoWithHeightZero_shouldNotCountItInBalance() {
            Wallet wallet = buildSpendWallet(
                List.of(buildCoinbaseFederationUtxo(0)),
                RskUTXOProvider.BTC_CHAIN_HEAD_HEIGHT_BEFORE_CARDAMOM
            );

            assertEquals(Coin.ZERO, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_afterRSKIP643_withCoinbaseUtxoWithHeightZero_shouldCountItInBalance() {
            // UTXOs registered before RSKIP643 keep height 0, so they look as old as the BTC chain
            Wallet wallet = buildSpendWallet(List.of(buildCoinbaseFederationUtxo(0)), UTXO_BTC_BLOCK_HEIGHT);

            assertEquals(Coin.COIN, wallet.getBalance());
        }

        @Test
        void getFederationSpendWallet_preRSKIP643_withNonCoinbaseUtxo_shouldCountItInBalance() {
            Wallet wallet = buildSpendWallet(
                List.of(buildNonCoinbaseFederationUtxo(0)),
                RskUTXOProvider.BTC_CHAIN_HEAD_HEIGHT_BEFORE_CARDAMOM
            );

            assertEquals(Coin.COIN, wallet.getBalance());
        }

        private Wallet buildSpendWallet(List<UTXO> utxos, int btcChainHeadHeight) {
            return BridgeUtils.getFederationSpendWallet(
                btcContext,
                federation,
                new RskUTXOProvider(btcMainnetParams, utxos, btcChainHeadHeight),
                false,
                bridgeStorageProvider
            );
        }

        private UTXO buildCoinbaseFederationUtxo(int btcBlockHeight) {
            return UTXOBuilder.builder()
                .withTransactionHash(BitcoinTestUtils.createHash(1))
                .withValue(Coin.COIN)
                .withBlockHeight(btcBlockHeight)
                .isCoinbase(true)
                .withScriptPubKey(federation.getP2SHScript())
                .build();
        }

        private UTXO buildNonCoinbaseFederationUtxo(int btcBlockHeight) {
            return UTXOBuilder.builder()
                .withTransactionHash(BitcoinTestUtils.createHash(2))
                .withValue(Coin.COIN)
                .withBlockHeight(btcBlockHeight)
                .isCoinbase(false)
                .withScriptPubKey(federation.getP2SHScript())
                .build();
        }
    }
}
