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
package org.ethereum.core.transaction.parser;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.Wallet;
import org.ethereum.config.Constants;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Rskip546TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionBuilder;
import org.ethereum.core.TransactionTypePrefix;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.encoder.Type4TransactionEncoder;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.util.TransactionFactoryHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.ethereum.core.Rskip545TestSupport.DEFAULT_MAX_FEE;
import static org.ethereum.core.Rskip545TestSupport.DEFAULT_MAX_PRIORITY;
import static org.ethereum.core.Rskip545TestSupport.EMPTY_ACCESS_LIST;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Unit tests for {@link RawTransactionEnvelopeParser}.
 * Covers parsing of {@link CallArguments} into typed {@link ParsedRawTransaction} objects,
 * including legacy, Type 1, Type 2 (RSKIP-546 / EIP-1559), and Type 4 (RSKIP-545 / EIP-7702) transactions.
 */
class RawTransactionEnvelopeParserTest {

    private static final byte REGTEST_CHAIN_ID = Constants.regtest().getChainId();

    // -------------------------------------------------------------------------
    // Legacy (Type 0)
    // -------------------------------------------------------------------------

    @Test
    void parse_legacyArgs_buildsCorrectTransaction() {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        Transaction tx = Transaction.fromCallArguments(args, null, (byte) 33);

        assertEquals(BigInteger.valueOf(100000L), tx.getValue().asBigInteger());
        assertEquals(BigInteger.valueOf(10000000000000L), tx.getGasPrice().asBigInteger());
        assertEquals(BigInteger.valueOf(30400L), new BigInteger(1, tx.getGasLimit()));
        assertEquals(33, tx.getChainId());
        assertArrayEquals(new byte[]{0x01}, tx.getNonce());
        assertArrayEquals(new byte[]{}, tx.getData());
        assertArrayEquals(receiver.getBytes(), tx.getReceiveAddress().getBytes());
    }

    @Test
    void parse_withExplicitType0x00_throws() {
        CallArguments args = legacyArgs();
        args.setType("0");

        assertThrows(RskJsonRpcRequestException.class,
                () -> RawTransactionEnvelopeParser.parse(args, null, REGTEST_CHAIN_ID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0x0", "0x00"})
    void parse_withExplicitHexType0x00_throws(String type) {
        CallArguments args = legacyArgs();
        args.setType(type);

        assertThrows(RskJsonRpcRequestException.class,
                () -> RawTransactionEnvelopeParser.parse(args, null, REGTEST_CHAIN_ID));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0x0", "0x00", "0"})
    void parse_chainIdZero_usesDefaultChainId(String chainIdHex) {
        CallArguments args = legacyArgs();
        args.setChainId(chainIdHex);

        Transaction tx = Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID);

        assertEquals(REGTEST_CHAIN_ID, tx.getChainId());
    }

    // -------------------------------------------------------------------------
    // Type 1 (EIP-2930)
    // -------------------------------------------------------------------------

    @Test
    void parse_type1_buildsType1Transaction() {
        CallArguments args = legacyArgs();
        args.setType("0x1");
        args.setChainId("0x21");
        args.setAccessList(List.of());

        Transaction tx = Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID);

        assertEquals(TransactionType.TYPE_1, tx.getTypePrefix().type());
        assertFalse(tx.getTypePrefix().isRskNamespace());
    }

    // -------------------------------------------------------------------------
    // Type 2 — reserved RSK namespace
    // -------------------------------------------------------------------------

    @Test
    void parse_type2WithRskSubtype_rejectsInvalidParams() {
        CallArguments args = legacyArgs();
        args.setType("0x2");
        args.setRskSubtype("0x3");
        args.setNonce("0x1");

        RskJsonRpcRequestException ex = assertThrows(
                RskJsonRpcRequestException.class,
                () -> Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID));
        assertEquals(TransactionTypePrefix.RSK_NAMESPACE_UNSUPPORTED_MESSAGE, ex.getMessage());
    }

    @Test
    void parse_type2RskNamespace_rejectsEvenWithoutMaxFees() {
        CallArguments args = baseType2Args();
        args.setGasPrice("0x1");
        args.setRskSubtype("0x3");

        assertThrows(
                RskJsonRpcRequestException.class,
                () -> Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID));
    }

    @Test
    void builder_rskNamespaceType2_isRejected() {
        TransactionBuilder builder = Transaction.builder()
                .nonce(new byte[]{0x01})
                .gasPrice(Coin.valueOf(1000))
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new RskAddress("0x0000000000000000000000000000000000000002").getBytes())
                .value(BigInteger.ZERO)
                .chainId(REGTEST_CHAIN_ID)
                .typePrefix(TransactionTypePrefix.rskNamespace((byte) 0x03));

        assertThrows(IllegalArgumentException.class, builder::build);
    }

    // -------------------------------------------------------------------------
    // Type 2 — standard EIP-1559
    // -------------------------------------------------------------------------

    @Test
    void parse_type2Standard_propagatesMaxFees() {
        CallArguments args = baseType2Args();
        args.setMaxPriorityFeePerGas("0xa");
        args.setMaxFeePerGas("0x64");

        Transaction tx = Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID);

        assertEquals(TransactionType.TYPE_2, tx.getTypePrefix().type());
        assertFalse(tx.getTypePrefix().isRskNamespace());
        assertEquals(Coin.valueOf(10), tx.getMaxPriorityFeePerGas());
        assertEquals(Coin.valueOf(100), tx.getMaxFeePerGas());
        assertEquals(Coin.valueOf(100), tx.getGasPrice());
    }

    @Test
    void parse_type2Standard_missingBothMaxFees_throws() {
        CallArguments args = baseType2Args();
        args.setGasPrice("0x7d0");

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class,
                () -> RawTransactionEnvelopeParser.parse(args, null, REGTEST_CHAIN_ID));
        assertEquals("Transaction type 0x2 does not match the fields given, which imply legacy (omit type)", ex.getMessage());
    }

    @Test
    void parse_type2Standard_missingMaxPriorityFee_throws() {
        CallArguments args = baseType2Args();
        args.setMaxFeePerGas("0x64");

        assertThrows(RskJsonRpcRequestException.class,
                () -> RawTransactionEnvelopeParser.parse(args, null, REGTEST_CHAIN_ID));
    }

    @Test
    void parse_type2Standard_missingMaxFee_throws() {
        CallArguments args = baseType2Args();
        args.setMaxPriorityFeePerGas("0x5");

        assertThrows(RskJsonRpcRequestException.class,
                () -> RawTransactionEnvelopeParser.parse(args, null, REGTEST_CHAIN_ID));
    }

    // -------------------------------------------------------------------------
    // parse(CallArguments) — typed field bounds on the structured path
    // -------------------------------------------------------------------------

    /** 2^256: one more than the largest value a 32-byte field can hold. */
    private static final String OVER_DATA_WORD = "0x1" + "0".repeat(64);

    @Test
    void parse_type1_valueWiderThanDataWord_throws() {
        CallArguments args = typedArgs("0x1");
        args.setValue(OVER_DATA_WORD);

        assertRpcRejects(args, IllegalArgumentException.class, "Value is not valid");
    }

    @Test
    void parse_type1_gasPriceWiderThanDataWord_throws() {
        CallArguments args = typedArgs("0x1");
        args.setGasPrice(OVER_DATA_WORD);

        assertRpcRejects(args, IllegalArgumentException.class, "Gas Price is not valid");
    }

    @Test
    void parse_type2_valueWiderThanDataWord_throws() {
        CallArguments args = typedArgs("0x2");
        args.setValue(OVER_DATA_WORD);

        assertRpcRejects(args, IllegalArgumentException.class, "Value is not valid");
    }

    @Test
    void parse_type2_maxFeeWiderThanDataWord_throws() {
        CallArguments args = typedArgs("0x2");
        args.setMaxFeePerGas(OVER_DATA_WORD);

        assertRpcRejects(args, IllegalArgumentException.class, "Gas Price is not valid");
    }

    @Test
    void parse_type2_maxPriorityFeeAboveMaxFee_throws() {
        CallArguments args = typedArgs("0x2");
        args.setMaxPriorityFeePerGas("0x3");
        args.setMaxFeePerGas("0x2");

        assertRpcRejects(args, IllegalArgumentException.class, "must not exceed maxFeePerGas");
    }

    @Test
    void parse_type4_valueWiderThanDataWord_throws() {
        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(null);
        args.setValue(OVER_DATA_WORD);

        assertRpcRejects(args, IllegalArgumentException.class, "Value is not valid");
    }

    @Test
    void parse_type4_missingMaxFee_throws() {
        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(null);
        args.setMaxFeePerGas(null);

        assertRpcRejects(args, RskJsonRpcRequestException.class, "Type 4 transaction requires maxFeePerGas");
    }

    @Test
    void parse_typedWithoutChainId_usesTheDefault() {
        CallArguments args = typedArgs("0x2");
        args.setChainId(null);

        Transaction tx = Transaction.fromCallArguments(args, null, (byte) 200);

        assertEquals((byte) 200, tx.getChainId());
    }

    private static CallArguments typedArgs(String type) {
        CallArguments args = new CallArguments();
        args.setType(type);
        args.setTo(Rskip545TestSupport.DEFAULT_RECEIVER.toHexString());
        args.setGas("0x5208");
        args.setValue("0x0");
        args.setNonce("0x1");
        args.setChainId("0x21");
        if ("0x1".equals(type)) {
            args.setGasPrice("0x1");
            args.setAccessList(List.of());
        } else {
            args.setMaxPriorityFeePerGas("0x1");
            args.setMaxFeePerGas("0x2");
        }
        return args;
    }

    private static void assertRpcRejects(CallArguments args, Class<? extends RuntimeException> expected,
                                         String expectedMessageFragment) {
        RuntimeException ex = assertThrows(expected,
                () -> Transaction.fromCallArguments(args, () -> "0x1", REGTEST_CHAIN_ID));
        assertTrue(ex.getMessage().contains(expectedMessageFragment),
                "Expected message containing '" + expectedMessageFragment + "', got: " + ex.getMessage());
    }

    // -------------------------------------------------------------------------
    // parse(byte[]) — RLP path
    // -------------------------------------------------------------------------

    @Test
    void parse_nullRawData_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> RawTransactionEnvelopeParser.parse((byte[]) null));
    }

    @Test
    void parse_emptyRawData_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> RawTransactionEnvelopeParser.parse(new byte[0]));
    }

    @Test
    void parse_signedLegacyEncoded_buildsCorrectTransaction() {
        Transaction original = buildSignedLegacyTx();
        byte[] encoded = original.getEncoded();

        Transaction rebuilt = Transaction.fromRaw(encoded);

        assertEquals(TransactionType.LEGACY, rebuilt.getType());
        assertArrayEquals(original.getNonce(), rebuilt.getNonce());
        assertEquals(original.getGasPrice(), rebuilt.getGasPrice());
        assertArrayEquals(original.getGasLimit(), rebuilt.getGasLimit());
        assertEquals(original.getReceiveAddress(), rebuilt.getReceiveAddress());
        assertEquals(original.getValue(), rebuilt.getValue());
    }

    // -------------------------------------------------------------------------
    // parseLegacy(byte[]) — legacy framing
    // -------------------------------------------------------------------------

    @Test
    void parseLegacy_legacyEncoded_parses() {
        byte[] encoded = buildSignedLegacyTx().getEncoded();

        assertDoesNotThrow(() -> RawTransactionEnvelopeParser.parseLegacy(encoded));
    }

    @Test
    void parseLegacy_typedEnvelope_isRefused() {
        byte[] typedEnvelope = Rskip546TestSupport.unsignedRemascShapedType1Bytes();

        assertThrows(IllegalArgumentException.class, () -> RawTransactionEnvelopeParser.parseLegacy(typedEnvelope), "A typed envelope must never be read as a legacy one");
    }

    @Test
    void parseLegacy_framedWithTheReservedByte_isRefused() {
        byte[] fields = rlpListPayload(buildSignedLegacyTx().getEncoded());

        // 0xff is 0xf7 + 8: a list header with an eight-byte length, so the frame is valid RLP and
        // only the reserved-byte rule keeps it from framing a legacy envelope.
        byte[] reservedFrame = new byte[9 + fields.length];
        reservedFrame[0] = TransactionType.RESERVED_BYTE;
        reservedFrame[7] = (byte) (fields.length >> 8);
        reservedFrame[8] = (byte) fields.length;
        System.arraycopy(fields, 0, reservedFrame, 9, fields.length);

        assertDoesNotThrow(() -> RLP.decodeList(reservedFrame), "the frame itself must be valid RLP");

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> RawTransactionEnvelopeParser.parseLegacy(reservedFrame));
        assertTrue(thrown.getMessage().contains("0xff is reserved"));
    }

    @Test
    void parse_signedType1Encoded_buildsType1Transaction() {
        Transaction original = buildSignedType1Tx();
        byte[] encoded = original.getEncoded();

        Transaction rebuilt = Transaction.fromRaw(encoded);

        assertEquals(TransactionType.TYPE_1, rebuilt.getType());
        assertFalse(rebuilt.getTypePrefix().isRskNamespace());
        assertArrayEquals(original.getNonce(), rebuilt.getNonce());
        assertEquals(original.getGasPrice(), rebuilt.getGasPrice());
    }

    @Test
    void parse_signedType2StandardEncoded_buildsType2Transaction() {
        Transaction original = buildSignedType2Tx();
        byte[] encoded = original.getEncoded();

        Transaction rebuilt = Transaction.fromRaw(encoded);

        assertEquals(TransactionType.TYPE_2, rebuilt.getType());
        assertFalse(rebuilt.getTypePrefix().isRskNamespace());
        assertEquals(original.getMaxFeePerGas(), rebuilt.getMaxFeePerGas());
        assertEquals(original.getMaxPriorityFeePerGas(), rebuilt.getMaxPriorityFeePerGas());
    }

    // -------------------------------------------------------------------------
    // parse(CallArguments) — nonce supplier
    // -------------------------------------------------------------------------

    @Test
    void parse_nonceAbsentAndSupplierProvided_supplierIsCalledAndNonceIsSet() {
        AtomicBoolean supplierCalled = new AtomicBoolean(false);
        CallArguments args = legacyArgs();
        args.setNonce(null);

        RawTransactionEnvelopeParser.parse(args, () -> {
            supplierCalled.set(true);
            return "0x5";
        }, REGTEST_CHAIN_ID);

        assertTrue(supplierCalled.get(), "Nonce supplier must be called when nonce is absent");
        assertEquals("0x5", args.getNonce());
    }

    @Test
    void parse_noncePresent_supplierIsNotCalled() {
        AtomicBoolean supplierCalled = new AtomicBoolean(false);
        CallArguments args = legacyArgs();
        args.setNonce("0x3");

        RawTransactionEnvelopeParser.parse(args, () -> {
            supplierCalled.set(true);
            return "0x99";
        }, REGTEST_CHAIN_ID);

        assertFalse(supplierCalled.get(), "Nonce supplier must not be called when nonce is already set");
        assertEquals("0x3", args.getNonce());
    }

    @Test
    void parse_nullCallArguments_throws() {
        assertThrows(IllegalArgumentException.class,
                () -> RawTransactionEnvelopeParser.parse(null, null, REGTEST_CHAIN_ID));
    }

    // -------------------------------------------------------------------------
    // Type 4 (EIP-7702 / RSKIP-545)
    // -------------------------------------------------------------------------

    @Test
    void parse_type4_buildsType4Transaction() {
        CallArguments args = baseType4Args();

        Transaction tx = Transaction.fromCallArguments(args, null, REGTEST_CHAIN_ID);

        assertEquals(TransactionType.TYPE_4, tx.getTypePrefix().type());
        assertEquals(1, Objects.requireNonNull(tx.getAuthorizationList()).size());
        assertEquals(Coin.valueOf(10), tx.getMaxPriorityFeePerGas());
        assertEquals(Coin.valueOf(100), tx.getMaxFeePerGas());
    }

    @Test
    void parse_signedType4Encoded_buildsType4Transaction() {
        Transaction original = buildSignedType4Tx();
        byte[] encoded = original.getEncoded();

        Transaction rebuilt = Transaction.fromRaw(encoded);

        assertEquals(TransactionType.TYPE_4, rebuilt.getType());
        assertEquals(original.getMaxFeePerGas(), rebuilt.getMaxFeePerGas());
        assertEquals(1, Objects.requireNonNull(rebuilt.getAuthorizationList()).size());
    }

    @Test
    void parse_type3Unsupported_throws() {
        byte[] raw = ByteUtil.merge(new byte[]{TransactionType.TYPE_3.getByteCode()}, RLP.encodeList(
                RLP.encodeByte(REGTEST_CHAIN_ID),
                RLP.encodeElement(new byte[0]),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_PRIORITY),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_FEE),
                RLP.encodeElement(java.math.BigInteger.valueOf(21_000).toByteArray()),
                RLP.encodeElement(Rskip545TestSupport.DEFAULT_RECEIVER.getBytes()),
                RLP.encodeElement(new byte[0]),
                RLP.encodeElement(new byte[0]),
                EMPTY_ACCESS_LIST,
                RLP.encodeList(),
                RLP.encodeByte((byte) 0),
                RLP.encodeElement(new byte[32]),
                RLP.encodeElement(new byte[32])
        ));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> RawTransactionEnvelopeParser.parse(raw));

        assertTrue(ex.getMessage().contains("Unsupported transaction type"));
    }

    @Test
    void fromRaw_type4WithOverlongTuplePrefix_throws() {
        byte[] authList = Rskip545TestSupport.authListWithModifiedTupleField(
                0, new byte[]{(byte) 0x81, 0x21});
        byte[] raw = signedType4RawWithAuthList(authList);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> Transaction.fromRaw(raw));

        assertTrue(ex.getMessage().contains("canonically encoded"), ex.getMessage());
    }

    @Test
    void fromRaw_type4WithCanonicalTuple_parses() {
        byte[] raw = signedType4RawWithAuthList(Rskip545TestSupport.defaultAuthListBytes());

        Transaction tx = Transaction.fromRaw(raw);

        assertEquals(1, tx.getAuthorizationList().size());
    }

    private static byte[] signedType4RawWithAuthList(byte[] authListBytes) {
        byte[][] fields = Rskip545TestSupport.defaultSignedType4Fields(
                Rskip545TestSupport.DEFAULT_RECEIVER, authListBytes);
        fields[11] = RLP.encodeElement(new byte[]{0x01});
        fields[12] = RLP.encodeElement(new byte[]{0x01});
        return Rskip545TestSupport.buildRawType4Bytes(fields);
    }

    @Test
    void parse_type4PlaceholderSignatureFields_parses() {
        Transaction tx = buildSignedType4Tx();
        byte[] raw = new Type4TransactionEncoder().encodeSigned(tx);

        assertDoesNotThrow(() -> RawTransactionEnvelopeParser.parse(raw));
        assertEquals(13, RLP.decodeList(java.util.Arrays.copyOfRange(raw, 1, raw.length)).size());
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static final byte[] PRIVATE_KEY = new byte[32];
    static {
        for (int i = 0; i < 32; i++) PRIVATE_KEY[i] = (byte) (i + 1);
    }

    private static byte[] rlpListPayload(byte[] rlpList) {
        int firstByte = rlpList[0] & 0xFF;
        int headerLength = firstByte <= 0xF7 ? 1 : 1 + (firstByte - 0xF7);
        return Arrays.copyOfRange(rlpList, headerLength, rlpList.length);
    }

    private static Transaction buildSignedLegacyTx() {
        Transaction tx = Transaction.builder()
                .nonce(new byte[]{0x01})
                .gasPrice(Coin.valueOf(1000))
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new RskAddress("0x0000000000000000000000000000000000000002").getBytes())
                .value(BigInteger.ZERO)
                .chainId(REGTEST_CHAIN_ID)
                .build();
        tx.sign(PRIVATE_KEY);
        return tx;
    }

    private static Transaction buildSignedType1Tx() {
        Transaction tx = Rskip546TestSupport.unsignedType1(
                REGTEST_CHAIN_ID,
                new RskAddress("0x0000000000000000000000000000000000000002"),
                Coin.valueOf(1000),
                new byte[0],
                Rskip546TestSupport.EMPTY_ACCESS_LIST);
        tx.sign(PRIVATE_KEY);
        return tx;
    }

    private static Transaction buildSignedType2Tx() {
        Coin fee = Coin.valueOf(500);
        Transaction tx = Rskip546TestSupport.unsignedType2(
                REGTEST_CHAIN_ID,
                new RskAddress("0x0000000000000000000000000000000000000002"),
                fee,
                fee,
                new byte[0],
                Rskip546TestSupport.EMPTY_ACCESS_LIST);
        tx.sign(PRIVATE_KEY);
        return tx;
    }

    private static CallArguments legacyArgs() {
        CallArguments args = new CallArguments();
        args.setFrom("0x0000000000000000000000000000000000000001");
        args.setTo("0x0000000000000000000000000000000000000002");
        args.setGas("0x5208");
        args.setGasPrice("0x1");
        args.setValue("0x0");
        args.setNonce("0x1");
        return args;
    }

    private static CallArguments baseType2Args() {
        CallArguments args = new CallArguments();
        args.setFrom("0x0000000000000000000000000000000000000001");
        args.setTo("0x0000000000000000000000000000000000000002");
        args.setGas("0x5208");
        args.setValue("0x0");
        args.setNonce("0x1");
        args.setType("0x2");
        args.setChainId("0x21");
        return args;
    }

    private static Transaction buildSignedType4Tx() {
        Transaction tx = Rskip545TestSupport.unsignedType4();
        tx.sign(PRIVATE_KEY);
        return tx;
    }

    private static CallArguments baseType4Args() {
        CallArguments args = new CallArguments();
        args.setFrom("0x0000000000000000000000000000000000000001");
        args.setTo("0x0000000000000000000000000000000000000002");
        args.setGas("0x5208");
        args.setValue("0x0");
        args.setNonce("0x1");
        args.setType("0x4");
        args.setChainId("0x21");
        args.setMaxPriorityFeePerGas("0xa");
        args.setMaxFeePerGas("0x64");

        CallArguments.AuthorizationListEntry entry = new CallArguments.AuthorizationListEntry();
        entry.setChainId("0x21");
        entry.setAddress("0x0000000000000000000000000000000000000003");
        entry.setNonce("0x0");
        entry.setYParity("0x0");
        entry.setR("0x01");
        entry.setS("0x01");
        args.setAuthorizationList(List.of(entry));
        return args;
    }
}
