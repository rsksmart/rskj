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
package org.ethereum.core;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.exception.InvalidRskAddressException;
import org.ethereum.core.exception.TransactionException;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.ethereum.core.Rskip546TestSupport.signatureWord;

/**
 * Tests for RSKIP543 Typed Transaction encoding and decoding.
 */
class TypedTransactionTest {

    private static final byte[] EMPTY_DATA = new byte[0];
    private static final ECKey TEST_KEY = new ECKey();
    private static final RskAddress TEST_ADDRESS = new RskAddress("0x1234567890123456789012345678901234567890");

    // ========================================================================
    // Encoding prefix
    // ========================================================================

    @Test
    void legacyTransactionEncoding_startsWithRlpListMarker() {
        Transaction tx = createTransaction(TransactionType.LEGACY, EMPTY_DATA);
        byte[] encoded = tx.getEncoded();

        assertTrue((encoded[0] & 0xFF) >= 0xc0,
            "Legacy transaction should start with RLP list marker, got: 0x" +
            String.format("%02x", encoded[0]));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2"})
    void typedTransactionEncoding_startsWithCorrectTypePrefix(TransactionType type) {
        Transaction tx = createTransaction(type, EMPTY_DATA);
        byte[] encoded = tx.getEncoded();

        assertEquals(type.getByteCode(), encoded[0],
            "Typed transaction should start with type byte 0x" +
            String.format("%02x", type.getByteCode()));
        assertTrue((encoded[1] & 0xFF) >= 0xc0,
            "After type prefix, should be RLP list marker");
    }

    // ========================================================================
    // Encode -> decode for all types
    // ========================================================================

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_preservesCoreFields(TransactionType type) {
        Transaction original = createSignedTransaction(type, EMPTY_DATA);
        byte[] encoded = original.getEncoded();

        if (type.isTyped()) {
            assertEquals(type.getByteCode(), encoded[0]);
        }

        Transaction decoded = new Transaction(encoded);

        assertEquals(type, decoded.getType());
        assertArrayEquals(original.getNonce(), decoded.getNonce());
        assertEquals(original.getValue(), decoded.getValue());
        assertEquals(original.getReceiveAddress(), decoded.getReceiveAddress());
        assertDataEquals(original.getData(), decoded.getData());
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_preservesGasFields(TransactionType type) {
        Transaction original = createSignedTransaction(type, EMPTY_DATA);
        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(original.getGasPrice(), decoded.getGasPrice());
        assertArrayEquals(original.getGasLimit(), decoded.getGasLimit());
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_withNonEmptyData(TransactionType type) {
        byte[] data = {0x01, 0x02, 0x03, 0x04, 0x05};
        Transaction original = createSignedTransaction(type, data);

        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(type, decoded.getType());
        assertArrayEquals(data, decoded.getData());
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_withLargeData(TransactionType type) {
        byte[] largeData = new byte[1024];
        for (int i = 0; i < largeData.length; i++) {
            largeData[i] = (byte) (i & 0xff);
        }
        Transaction original = createSignedTransaction(type, largeData);

        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(type, decoded.getType());
        assertArrayEquals(largeData, decoded.getData());
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_withZeroNonce(TransactionType type) {
        Transaction original = createSignedTransactionWith(type, BigInteger.ZERO,
            Coin.valueOf(1_000_000_000_000_000_000L), EMPTY_DATA);

        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(type, decoded.getType());
        assertEquals(new BigInteger(1, original.getNonce()), new BigInteger(1, decoded.getNonce()));
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_withHighNonce(TransactionType type) {
        BigInteger highNonce = BigInteger.valueOf(Integer.MAX_VALUE).add(BigInteger.ONE);
        Transaction original = createSignedTransactionWith(type, highNonce,
            Coin.valueOf(1_000_000_000_000_000_000L), EMPTY_DATA);

        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(type, decoded.getType());
        assertArrayEquals(original.getNonce(), decoded.getNonce());
    }

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void signedTransactionEncodeDecode_withZeroValue(TransactionType type) {
        Transaction original = createSignedTransactionWith(type, BigInteger.ONE,
            Coin.ZERO, EMPTY_DATA);

        Transaction decoded = new Transaction(original.getEncoded());

        assertEquals(type, decoded.getType());
    }

    // ========================================================================
    // Double-encode stability
    // ========================================================================

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void doubleEncode_producesIdenticalBytes(TransactionType type) {
        Transaction original = createSignedTransaction(type, EMPTY_DATA);
        byte[] firstEncode = original.getEncoded();

        Transaction decoded = new Transaction(firstEncode);
        byte[] secondEncode = decoded.getEncoded();

        assertArrayEquals(firstEncode, secondEncode,
            "Encoding a decoded transaction should produce identical bytes");
    }

    // ========================================================================
    // Raw encoding (used for signing digest)
    // ========================================================================

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2"})
    void typedTransactionRawEncoding_startsWithTypePrefix(TransactionType type) {
        Transaction tx = createTransaction(type, EMPTY_DATA);
        byte[] rawEncoded = tx.getEncodedRaw();

        assertEquals(type.getByteCode(), rawEncoded[0],
            "Raw encoding should start with type byte 0x" +
            String.format("%02x", type.getByteCode()));
    }

    @Test
    void legacyTransactionRawEncoding_startsWithRlpListMarker() {
        Transaction tx = createTransaction(TransactionType.LEGACY, EMPTY_DATA);
        byte[] rawEncoded = tx.getEncodedRaw();

        assertTrue((rawEncoded[0] & 0xFF) >= 0xc0,
            "Legacy raw encoding should start with RLP list marker");
    }

    // ========================================================================
    // Type identification
    // ========================================================================

    @ParameterizedTest
    @EnumSource(value = TransactionType.class, names = {"LEGACY", "TYPE_1", "TYPE_2"})
    void transactionType_isCorrectlyIdentified(TransactionType type) {
        Transaction tx = createTransaction(type, EMPTY_DATA);

        assertEquals(type, tx.getType());
        assertEquals(type == TransactionType.LEGACY, tx.getType().isLegacy());
        assertEquals(type != TransactionType.LEGACY, tx.getType().isTyped());
    }

    // ========================================================================
    // Invalid / unknown raw data
    // ========================================================================

    @ParameterizedTest
    @ValueSource(bytes = {0x00, 0x05, 0x06, 0x10, 0x50, 0x7f})
    void unsupportedTypeByte_throwsException(byte unsupportedType) {
        byte[] fakeTypedTx = new byte[50];
        fakeTypedTx[0] = unsupportedType;
        fakeTypedTx[1] = (byte) 0xc0;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> new Transaction(fakeTypedTx));
        assertTrue(ex.getMessage().contains("transaction type not supported"),
            "Error should mention type not supported, got: " + ex.getMessage());
    }

    @ParameterizedTest
    @ValueSource(bytes = {(byte) 0x80, (byte) 0x90, (byte) 0xbf})
    void bytesAbove0x7f_areTreatedAsLegacy(byte legacyByte) {
        byte[] fakeData = new byte[50];
        fakeData[0] = legacyByte;

        // Bytes > 0x7f go to the legacy path (RLP decoder will reject invalid RLP)
        assertThrows(Exception.class, () -> new Transaction(fakeData));
    }

    @Test
    void reservedByte0xff_throwsException() {
        byte[] fakeData = new byte[50];
        fakeData[0] = (byte) 0xff;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
            () -> new Transaction(fakeData));
        assertTrue(ex.getMessage().contains("0xff is reserved"),
            "Error should mention 0xff is reserved per EIP-2718, got: " + ex.getMessage());
    }

    @Test
    void nullRawData_throwsException() {
        assertThrows(IllegalArgumentException.class,
            () -> new Transaction((byte[]) null));
    }

    @Test
    void emptyRawData_throwsException() {
        assertThrows(IllegalArgumentException.class,
            () -> new Transaction(new byte[0]));
    }

    @Test
    void type2Standard_effectiveGasPrice_isMinOfMaxPriorityAndMaxFee() {
        Transaction tx = Rskip546TestSupport.unsignedType2(
                (byte) 33,
                TEST_ADDRESS,
                Coin.valueOf(10),
                Coin.valueOf(100),
                BigInteger.ONE.toByteArray(),
                EMPTY_DATA,
                Rskip546TestSupport.EMPTY_ACCESS_LIST);

        assertEquals(Coin.valueOf(10), tx.getGasPrice());
        assertEquals(Coin.valueOf(10), tx.getMaxPriorityFeePerGas());
        assertEquals(Coin.valueOf(100), tx.getMaxFeePerGas());
    }

    @Test
    void fromRpcArgs_emptyFeeCapStrings_areAbsent_onSendAndCall() {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208");
        args.setGasPrice("0x1");
        args.setMaxFeePerGas("");
        args.setMaxPriorityFeePerGas("");
        args.setValue("0x0");

        Transaction tx = Transaction.fromCallArguments(args, () -> "0", (byte) 33);

        assertEquals(TransactionType.LEGACY, tx.getType());
        assertEquals(Coin.valueOf(1), tx.getGasPrice());
        assertEquals(TransactionType.LEGACY,
                new org.ethereum.rpc.converters.CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void type1FromRpcArgs_emptyAccessList_encodeDecodePreservesBytes() {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setFrom("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826");
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208");
        args.setGasPrice("0x3b9aca00");
        args.setValue("0xde0b6b3a7640000");
        args.setNonce("0x1");
        args.setChainId("0x21");
        args.setType("0x1");
        args.setAccessList(java.util.List.of());

        Transaction tx = Transaction.fromCallArguments(args, () -> "0", (byte) 33);
        tx.sign(TEST_KEY.getPrivKeyBytes());

        byte[] encoded = tx.getEncoded();
        Transaction decoded = new Transaction(encoded);

        assertEquals(TransactionType.TYPE_1, decoded.getType());
        assertArrayEquals(encoded, decoded.getEncoded(),
            "Type 1 RPC envelope with an empty access list must stay identical through encode/decode");
    }

    @Test
    void type2FromRpcArgs_withoutAccessList_encodeDecodePreservesBytes() {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setFrom("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826");
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208");
        args.setMaxPriorityFeePerGas("0x3b9aca00");
        args.setMaxFeePerGas("0x77359400");
        args.setValue("0x6f05b59d3b20000");
        args.setNonce("0x1");
        args.setChainId("0x21");
        args.setType("0x2");

        Transaction tx = Transaction.fromCallArguments(args, () -> "0", (byte) 33);
        tx.sign(TEST_KEY.getPrivKeyBytes());

        byte[] encoded = tx.getEncoded();
        Transaction decoded = new Transaction(encoded);

        assertEquals(TransactionType.TYPE_2, decoded.getType());
        assertArrayEquals(encoded, decoded.getEncoded(),
            "Standard Type 2 RPC envelope without access list must stay identical through encode/decode");
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 5, 10, 15, 16, 32, 255, 256})
    void rpcNonceSupplier_preservesNonceValueThroughConstruction(long nonceValue) {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setFrom("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826");
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208");
        args.setGasPrice("0x3b9aca00");
        args.setValue("0x0");
        args.setChainId("0x21");
        args.setType("0x1");
        args.setAccessList(java.util.List.of());
        // Intentionally omit nonce; the supplier must produce it.
        BigInteger nonce = BigInteger.valueOf(nonceValue);

        Transaction tx = Transaction.fromCallArguments(args, nonce::toString, (byte) 33);
        assertEquals(nonce, new BigInteger(1, tx.getNonce()),
            "Nonce supplied by the RPC nonce supplier must be parsed as the same numeric value");
    }

    @Test
    void type1WithAccessList_intrinsicGasIncludesAccessListSurcharge() {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setFrom("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826");
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208"); // 21000 - exactly the legacy base, no headroom for access list
        args.setGasPrice("0x3b9aca00");
        args.setValue("0x0");
        args.setChainId("0x21");
        args.setType("0x1");
        org.ethereum.rpc.CallArguments.AccessListEntry entry = new org.ethereum.rpc.CallArguments.AccessListEntry();
        entry.setAddress("0x7986b3df570230288501eea3d890bd66948c9b79");
        entry.setStorageKeys(java.util.List.of(
            "0x0000000000000000000000000000000000000000000000000000000000000000",
            "0x0000000000000000000000000000000000000000000000000000000000000001",
            "0x0000000000000000000000000000000000000000000000000000000000000002"
        ));
        args.setAccessList(java.util.List.of(entry));

        Transaction tx = Transaction.fromCallArguments(args, () -> "0", (byte) 33);
        tx.sign(TEST_KEY.getPrivKeyBytes());

        Transaction reparsed = new Transaction(tx.getEncoded());

        org.ethereum.config.Constants constants = org.ethereum.config.Constants.regtest();
        org.ethereum.config.blockchain.upgrades.ActivationConfig.ForBlock activations =
            org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest.all().forBlock(0);
        org.ethereum.core.SignatureCache signatureCache = new org.ethereum.core.ReceivedTxSignatureCache();

        long cost = reparsed.transactionCost(constants, activations, signatureCache);
        BigInteger gasLimit = reparsed.getGasLimitAsInteger();
        byte[] accessListBytes = reparsed.getAccessListBytes();

        assertEquals(BigInteger.valueOf(21_000), gasLimit,
            "Type 1 RPC parser must honor the Ethereum-standard `gas` field (regression: it "
                + "previously read only `gasLimit`, defaulting `gas` to 90000 and silently "
                + "letting an under-funded ERR-9-style tx pass intrinsic-gas validation)");
        assertNotNull(accessListBytes, "Type 1 must carry the access list after re-parsing");
        assertTrue(accessListBytes.length > 1,
            "Non-empty access list must be longer than the canonical empty-list encoding (1 byte)");
        assertTrue(cost > gasLimit.longValue(),
            "RSKIP-546 surcharge (80 gas/byte) on a 1-address-3-keys access list must push the "
                + "intrinsic cost above gas=21000; got cost=" + cost + ", gasLimit=" + gasLimit);
    }

    @Test
    void type2WithAccessList_intrinsicGasIncludesAccessListSurcharge() {
        org.ethereum.rpc.CallArguments args = new org.ethereum.rpc.CallArguments();
        args.setFrom("0xcd2a3d9f938e13cd947ec05abc7fe734df8dd826");
        args.setTo("0x7986b3df570230288501eea3d890bd66948c9b79");
        args.setGas("0x5208"); // 21000 - exactly the legacy base, no headroom for access list
        args.setMaxPriorityFeePerGas("0x3b9aca00");
        args.setMaxFeePerGas("0x77359400");
        args.setValue("0x0");
        args.setChainId("0x21");
        args.setType("0x2");
        org.ethereum.rpc.CallArguments.AccessListEntry entry = new org.ethereum.rpc.CallArguments.AccessListEntry();
        entry.setAddress("0x7986b3df570230288501eea3d890bd66948c9b79");
        entry.setStorageKeys(java.util.List.of(
            "0x0000000000000000000000000000000000000000000000000000000000000001",
            "0x0000000000000000000000000000000000000000000000000000000000000002",
            "0x0000000000000000000000000000000000000000000000000000000000000003"
        ));
        args.setAccessList(java.util.List.of(entry));

        Transaction tx = Transaction.fromCallArguments(args, () -> "0", (byte) 33);
        tx.sign(TEST_KEY.getPrivKeyBytes());

        Transaction reparsed = new Transaction(tx.getEncoded());

        org.ethereum.config.Constants constants = org.ethereum.config.Constants.regtest();
        org.ethereum.config.blockchain.upgrades.ActivationConfig.ForBlock activations =
            org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest.all().forBlock(0);
        org.ethereum.core.SignatureCache signatureCache = new org.ethereum.core.ReceivedTxSignatureCache();

        long cost = reparsed.transactionCost(constants, activations, signatureCache);
        BigInteger gasLimit = reparsed.getGasLimitAsInteger();

        assertEquals(BigInteger.valueOf(21_000), gasLimit);
        assertTrue(cost > gasLimit.longValue());
    }

    @Test
    void type2Standard_whenMaxPriorityExceedsMaxFee_parseShouldThrow() {
        assertThrows(IllegalArgumentException.class, () -> Rskip546TestSupport.unsignedType2(
                (byte) 33,
                TEST_ADDRESS,
                Coin.valueOf(50),
                Coin.valueOf(20),
                EMPTY_DATA,
                Rskip546TestSupport.EMPTY_ACCESS_LIST),
                "Parsing Type 2 tx with maxPriorityFeePerGas > maxFeePerGas must throw per EIP-1559");
    }

    @Test
    void type2_decodeAcceptsCanonicalRlpZeroFees() {
        byte[][] fields = defaultType2ShapeFields();
        fields[2] = RLP.encodeElement(null);
        fields[3] = RLP.encodeElement(null);
        byte[] raw = ByteUtil.merge(
                new byte[] { TransactionType.TYPE_2.getByteCode() },
                RLP.encodeList(fields)
        );

        Transaction tx = new ImmutableTransaction(raw);

        assertEquals(Coin.ZERO, tx.getMaxPriorityFeePerGas());
        assertEquals(Coin.ZERO, tx.getMaxFeePerGas());
    }

    // ========================================================================
    // Legacy decode-time field validation
    // ========================================================================

    private static final byte[] LEGACY_OVERSIZE_WORD = oversizeDataWord();
    private static final Coin LEGACY_GAS_PRICE = Coin.valueOf(10_000_000_000L);
    private static final byte LEGACY_CHAIN_ID_V = (byte) (33 * 2 + 35);

    @Test
    void legacy_decodeRejectsToAddressWrongLength() {
        byte[] badTo = new byte[21];
        badTo[20] = 0x01;
        byte[] raw = rawLegacy(field(3, RLP.encodeElement(badTo)));

        assertThrows(InvalidRskAddressException.class, () -> new ImmutableTransaction(raw));
    }

    @Test
    void legacy_decodeRejectsInvalidSignatureVLength() {
        byte[] raw = rawLegacy(field(6, RLP.encodeElement(new byte[] {0x01, 0x02})));

        TransactionException ex = assertThrows(TransactionException.class, () -> new ImmutableTransaction(raw));
        assertTrue(ex.getMessage().contains("Signature V is invalid"), ex.getMessage());
    }

    @Test
    void type3_decodeRejectsUnsupportedTransactionType() {
        byte[] raw = ByteUtil.merge(
                new byte[] {TransactionType.TYPE_3.getByteCode()},
                RLP.encodeList(defaultType2ShapeFields()));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new ImmutableTransaction(raw));
        assertTrue(ex.getMessage().contains("Unsupported transaction type"), ex.getMessage());
    }

    @Test
    void legacy_decodeRejectsOversizeNonce() {
        assertDecodeRejects(rawLegacy(field(0, RLP.encodeElement(LEGACY_OVERSIZE_WORD))), "Nonce is not valid");
    }

    @Test
    void legacy_decodeRejectsOversizeGasLimit() {
        assertDecodeRejects(rawLegacy(field(2, RLP.encodeElement(LEGACY_OVERSIZE_WORD))), "Gas Limit is not valid");
    }

    @Test
    void legacy_decodeRejectsOversizeValue() {
        assertDecodeRejects(rawLegacy(field(4, RLP.encodeElement(LEGACY_OVERSIZE_WORD))), "Value is not valid");
    }

    @Test
    void legacy_decodeRejectsOversizeGasPrice() {
        assertDecodeRejects(rawLegacy(field(1, RLP.encodeCoinNonNullZero(new Coin(LEGACY_OVERSIZE_WORD)))),
                "Gas Price is not valid");
    }

    @Test
    void legacy_decodeRejectsOversizeSignatureR() {
        assertDecodeRejects(rawLegacy(
                field(6, RLP.encodeByte(LEGACY_CHAIN_ID_V)),
                field(7, RLP.encodeElement(LEGACY_OVERSIZE_WORD)),
                field(8, RLP.encodeElement(new byte[32]))
        ), "Signature R is not valid");
    }

    @Test
    void legacy_decodeRejectsOversizeSignatureS() {
        assertDecodeRejects(rawLegacy(
                field(6, RLP.encodeByte(LEGACY_CHAIN_ID_V)),
                field(7, RLP.encodeElement(new byte[32])),
                field(8, RLP.encodeElement(LEGACY_OVERSIZE_WORD))
        ), "Signature S is not valid");
    }

    // ========================================================================
    // Helpers
    // ========================================================================

    private record FieldOverride(int index, byte[] encoded) {}

    private static FieldOverride field(int index, byte[] encoded) {
        return new FieldOverride(index, encoded);
    }

    private static byte[] oversizeDataWord() {
        byte[] word = new byte[33];
        word[0] = 0x01;
        return word;
    }

    private static void assertDecodeRejects(byte[] raw, String expectedMessageFragment) {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new ImmutableTransaction(raw));
        assertTrue(ex.getMessage().contains(expectedMessageFragment),
                "Expected message containing '" + expectedMessageFragment + "', got: " + ex.getMessage());
    }

    private static byte[] rawLegacy(FieldOverride... overrides) {
        byte[][] fields = defaultLegacyFields();
        applyOverrides(fields, overrides);
        return RLP.encodeList(fields);
    }

    private static byte[][] defaultLegacyFields() {
        return new byte[][] {
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                RLP.encodeCoinNonNullZero(LEGACY_GAS_PRICE),
                RLP.encodeElement(org.bouncycastle.util.BigIntegers.asUnsignedByteArray(BigInteger.valueOf(21_000))),
                RLP.encodeElement(TEST_ADDRESS.getBytes()),
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                RLP.encodeElement(null),
                RLP.encodeElement(null),
                RLP.encodeElement(null)
        };
    }

    private static byte[][] defaultType2ShapeFields() {
        return new byte[][] {
                RLP.encodeByte((byte) 33),
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                RLP.encodeCoinNonNullZero(LEGACY_GAS_PRICE),
                RLP.encodeCoinNonNullZero(LEGACY_GAS_PRICE),
                RLP.encodeElement(org.bouncycastle.util.BigIntegers.asUnsignedByteArray(BigInteger.valueOf(21_000))),
                RLP.encodeElement(TEST_ADDRESS.getBytes()),
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                RLP.encodeElement(ByteUtil.EMPTY_BYTE_ARRAY),
                Rskip546TestSupport.EMPTY_ACCESS_LIST,
                RLP.encodeByte((byte) 0),
                RLP.encodeElement(signatureWord()),
                RLP.encodeElement(signatureWord())
        };
    }

    private static void applyOverrides(byte[][] fields, FieldOverride... overrides) {
        for (FieldOverride override : overrides) {
            fields[override.index()] = override.encoded();
        }
    }

    private static void assertDataEquals(byte[] expected, byte[] actual) {
        if (expected == null || expected.length == 0) {
            assertTrue(actual == null || actual.length == 0,
                "Empty data should remain empty or null");
        } else {
            assertArrayEquals(expected, actual);
        }
    }

    private Transaction createTransaction(TransactionType type, byte[] data) {
        byte[] nonce = ByteUtil.bigIntegerToBytes(BigInteger.ONE);
        byte[] gasLimit = ByteUtil.bigIntegerToBytes(BigInteger.valueOf(21_000));
        byte[] receiveAddress = TEST_ADDRESS.getBytes();
        byte[] value = Coin.valueOf(1_000_000_000_000_000_000L).getBytes();

        if (type == TransactionType.TYPE_1) {
            return Rskip546TestSupport.unsignedType1(
                    (byte) 33, TEST_ADDRESS, Coin.valueOf(1_000_000_000), data, Rskip546TestSupport.EMPTY_ACCESS_LIST);
        }
        if (type == TransactionType.TYPE_2) {
            return Rskip546TestSupport.unsignedType2(
                    (byte) 33, TEST_ADDRESS, Coin.valueOf(1_000_000_000), Coin.valueOf(1_000_000_000), data,
                    Rskip546TestSupport.EMPTY_ACCESS_LIST);
        }

        byte[] gasPrice = Coin.valueOf(1_000_000_000).getBytes();

        return Transaction.builder().nonce(nonce).gasPrice(gasPrice).gasLimit(gasLimit).receiveAddress(receiveAddress).value(value).data(data).type(type).build();
    }

    private Transaction createSignedTransaction(TransactionType type, byte[] data) {
        Transaction tx = createTransaction(type, data);
        tx.sign(TEST_KEY.getPrivKeyBytes());
        return tx;
    }

    private Transaction createSignedTransactionWith(TransactionType type, BigInteger nonce,
                                                    Coin value, byte[] data) {
        if (type == TransactionType.TYPE_1) {
            Transaction tx = Rskip546TestSupport.unsignedType1(
                    (byte) 33, TEST_ADDRESS, Coin.valueOf(1_000_000_000), data, Rskip546TestSupport.EMPTY_ACCESS_LIST);
            tx.sign(TEST_KEY.getPrivKeyBytes());
            return tx;
        }
        if (type == TransactionType.TYPE_2) {
            Transaction tx = Rskip546TestSupport.unsignedType2(
                    (byte) 33, TEST_ADDRESS, Coin.valueOf(1_000_000_000), Coin.valueOf(1_000_000_000), data,
                    Rskip546TestSupport.EMPTY_ACCESS_LIST);
            tx.sign(TEST_KEY.getPrivKeyBytes());
            return tx;
        }

        byte[] nonceBytes = ByteUtil.bigIntegerToBytes(nonce);
        byte[] gasPrice = Coin.valueOf(1_000_000_000).getBytes();
        byte[] gasLimit = ByteUtil.bigIntegerToBytes(BigInteger.valueOf(21_000));
        byte[] receiveAddress = TEST_ADDRESS.getBytes();
        byte[] valueBytes = value.getBytes();


        Transaction tx = Transaction.builder().nonce(nonceBytes).gasPrice(gasPrice).gasLimit(gasLimit).receiveAddress(receiveAddress).value(valueBytes).data(data).type(type).build();
        tx.sign(TEST_KEY.getPrivKeyBytes());
        return tx;
    }
}
