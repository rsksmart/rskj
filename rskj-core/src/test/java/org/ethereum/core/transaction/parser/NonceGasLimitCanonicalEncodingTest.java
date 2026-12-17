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
import co.rsk.crypto.Keccak256;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.CallTransaction;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionTypePrefix;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AuthorizationListCodec;
import org.ethereum.crypto.HashUtil;
import org.ethereum.rpc.CallArguments;
import org.ethereum.util.TransactionFactoryHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import javax.annotation.Nullable;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.ethereum.core.Rskip546TestSupport.DEFAULT_GAS_PRICE;
import static org.ethereum.core.Rskip546TestSupport.DEFAULT_MAX_FEE;
import static org.ethereum.core.Rskip546TestSupport.DEFAULT_MAX_PRIORITY;
import static org.ethereum.core.Rskip546TestSupport.DEFAULT_RECEIVER;
import static org.ethereum.core.Rskip546TestSupport.EMPTY_ACCESS_LIST;
import static org.ethereum.core.Rskip546TestSupport.REGTEST_CHAIN_ID;
import static org.ethereum.core.transaction.encoder.EncoderTestSupport.PRIVATE_KEY;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

class NonceGasLimitCanonicalEncodingTest {

    private static final BigInteger DEFAULT_NONCE = BigInteger.ONE;
    private static final BigInteger DEFAULT_GAS_LIMIT = BigInteger.valueOf(21_000);

    private static final List<BigInteger> BOUNDARIES = List.of(
            BigInteger.ZERO,
            BigInteger.valueOf(127),
            BigInteger.valueOf(128),
            BigInteger.valueOf(255),
            BigInteger.valueOf(256),
            BigInteger.valueOf(32767),
            BigInteger.valueOf(32768)
    );


    private static final Map<BigInteger, byte[]> PINNED_MINIMAL_BYTES = Map.of(
            BigInteger.ZERO, new byte[]{},
            BigInteger.ONE, new byte[]{0x01},
            BigInteger.valueOf(127), new byte[]{0x7f},
            BigInteger.valueOf(128), new byte[]{(byte) 0x80},
            BigInteger.valueOf(255), new byte[]{(byte) 0xff},
            BigInteger.valueOf(256), new byte[]{0x01, 0x00},
            BigInteger.valueOf(21_000), new byte[]{0x52, 0x08},
            BigInteger.valueOf(32767), new byte[]{0x7f, (byte) 0xff},
            BigInteger.valueOf(32768), new byte[]{(byte) 0x80, 0x00}
    );

    private static final List<TransactionType> SUPPORTED_TYPES = List.of(TransactionType.LEGACY, TransactionType.TYPE_1, TransactionType.TYPE_2, TransactionType.TYPE_4);

    @ParameterizedTest(name = "{0} nonce={1}")
    @MethodSource("typesAndBoundaries")
    void nonceIsCanonical(TransactionType type, BigInteger nonce) {
        assertCanonical(type, nonce, DEFAULT_GAS_LIMIT);
    }

    @ParameterizedTest(name = "{0} gasLimit={1}")
    @MethodSource("typesAndBoundaries")
    void gasLimitIsCanonical(TransactionType type, BigInteger gasLimit) {
        assertCanonical(type, DEFAULT_NONCE, gasLimit);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("defaultNonceTypes")
    void nonceOmittedDefaultsToCanonicalZero(TransactionType type) {
        Transaction builderTx = build(type, BigInteger.ZERO, DEFAULT_GAS_LIMIT);
        Transaction rpcTx = Transaction.fromCallArguments(callArguments(type, null, DEFAULT_GAS_LIMIT), null, REGTEST_CHAIN_ID);

        byte[] expectedNonce = pinnedMinimalBytes(BigInteger.ZERO);
        assertArrayEquals(expectedNonce, rpcTx.getNonce());
        assertArrayEquals(builderTx.getNonce(), rpcTx.getNonce());
        assertArrayEquals(builderTx.getEncodedRaw(), rpcTx.getEncodedRaw());

        builderTx.sign(PRIVATE_KEY);
        rpcTx.sign(PRIVATE_KEY);

        assertArrayEquals(builderTx.getEncoded(), rpcTx.getEncoded());
        assertEquals(builderTx.getRawHash(), rpcTx.getRawHash());
        assertEquals(builderTx.getHash(), rpcTx.getHash());
    }

    // TransactionInput.nonce() never surfaces a true null (ByteUtil.cloneBytes(null) -> empty
    // array), so an omitted nonce resolves to canonical empty bytes for LEGACY too, same as TYPE_1/2/4.
    @Test
    void legacyNonceOmittedAlsoResolvesToCanonicalZero() {
        Transaction rpcTx = Transaction.fromCallArguments(callArguments(TransactionType.LEGACY, null, DEFAULT_GAS_LIMIT), null, REGTEST_CHAIN_ID);
        assertArrayEquals(pinnedMinimalBytes(BigInteger.ZERO), rpcTx.getNonce());
    }

    // RLP spells nonce 0 as 0x80 or as the single byte 0x00. The encoder writes both as 0x80, so
    // they are one transaction with one hash; the parsed nonce bytes must be one form too, the
    // canonical empty array, or byte-level nonce comparisons treat the same nonce as two.
    @Test
    void legacyZeroNonceSpelledAsZeroByte_parsesToCanonicalZero() {
        Transaction signed = build(TransactionType.LEGACY, BigInteger.ZERO, DEFAULT_GAS_LIMIT);
        signed.sign(PRIVATE_KEY);
        byte[] canonicalRaw = signed.getEncoded();
        byte[] zeroByteRaw = TransactionFactoryHelper.withZeroNonceSpelledAsZeroByte(canonicalRaw);

        Transaction zeroByteTx = Transaction.fromRaw(zeroByteRaw);

        assertArrayEquals(new byte[0], zeroByteTx.getNonce());
        assertArrayEquals(canonicalRaw, zeroByteTx.getEncoded());
        assertEquals(new Keccak256(HashUtil.keccak256(canonicalRaw)), zeroByteTx.getHash());
        assertEquals(signed.getSender(), zeroByteTx.getSender());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0000", "0001"})
    void legacyNonceWithLeadingZeros_keepsItsBytesHashAndSender(String nonceHex) {
        byte[] paddedNonce = Hex.decode(nonceHex);
        Transaction signed = new Transaction(paddedNonce, Coin.valueOf(1), new byte[]{0x52, 0x08},
                DEFAULT_RECEIVER, Coin.ZERO, new byte[0], REGTEST_CHAIN_ID, false,
                TransactionTypePrefix.legacy(), null, null, null, null);
        signed.sign(PRIVATE_KEY);
        byte[] wire = signed.getEncoded();

        Transaction parsed = Transaction.fromRaw(wire);

        assertArrayEquals(paddedNonce, parsed.getNonce());
        assertArrayEquals(wire, parsed.getEncoded());
        assertEquals(new Keccak256(HashUtil.keccak256(wire)), parsed.getHash());
        assertEquals(signed.getSender(), parsed.getSender());
    }

    @Test
    void legacyZeroGasLimit_keepsTheCallersSpelling() {
        Transaction zeroByte = CallTransaction.createRawTransaction(1, 1, 0, DEFAULT_RECEIVER, 0, new byte[0], REGTEST_CHAIN_ID);
        Transaction empty = Transaction.builder()
                .nonce(DEFAULT_NONCE)
                .gasLimit(new byte[0])
                .gasPrice(DEFAULT_GAS_PRICE)
                .receiveAddress(DEFAULT_RECEIVER.getBytes())
                .chainId(REGTEST_CHAIN_ID)
                .build();

        assertArrayEquals(new byte[]{0}, zeroByte.getGasLimit());
        assertArrayEquals(new byte[0], empty.getGasLimit());

        zeroByte.sign(PRIVATE_KEY);
        Transaction rawTx = Transaction.fromRaw(zeroByte.getEncoded());

        assertArrayEquals(new byte[]{0}, rawTx.getGasLimit());
        assertDoesNotThrow(() -> rawTx.verify(new BlockTxSignatureCache(new ReceivedTxSignatureCache())));
    }

    private static void assertCanonical(TransactionType type, BigInteger nonce, BigInteger gasLimit) {
        Transaction builderTx = build(type, nonce, gasLimit);
        Transaction rpcTx = Transaction.fromCallArguments(callArguments(type, nonce, gasLimit), null, REGTEST_CHAIN_ID);

        byte[] expectedNonce = pinnedMinimalBytes(nonce);
        byte[] expectedGasLimit = pinnedMinimalBytes(gasLimit);

        assertArrayEquals(expectedNonce, builderTx.getNonce());
        assertArrayEquals(expectedNonce, rpcTx.getNonce());
        assertArrayEquals(expectedGasLimit, builderTx.getGasLimit());
        assertArrayEquals(expectedGasLimit, rpcTx.getGasLimit());
        assertArrayEquals(builderTx.getEncodedRaw(), rpcTx.getEncodedRaw());

        builderTx.sign(PRIVATE_KEY);
        rpcTx.sign(PRIVATE_KEY);

        Transaction rawTx = Transaction.fromRaw(builderTx.getEncoded());

        assertArrayEquals(builderTx.getEncoded(), rpcTx.getEncoded());
        assertArrayEquals(builderTx.getEncoded(), rawTx.getEncoded());
        assertEquals(builderTx.getRawHash(), rpcTx.getRawHash());
        assertEquals(builderTx.getRawHash(), rawTx.getRawHash());
        assertEquals(builderTx.getHash(), rpcTx.getHash());
        assertEquals(builderTx.getHash(), rawTx.getHash());
    }

    private static byte[] pinnedMinimalBytes(BigInteger value) {
        byte[] pinned = PINNED_MINIMAL_BYTES.get(value);
        if (pinned == null) {
            throw new IllegalArgumentException("no pinned minimal-bytes literal for " + value);
        }
        return pinned;
    }

    private static Transaction build(TransactionType type, BigInteger nonce, BigInteger gasLimit) {
        var builder = Transaction.builder()
                .nonce(nonce)
                .gasLimit(gasLimit)
                .receiveAddress(DEFAULT_RECEIVER.getBytes())
                .value(BigInteger.ZERO)
                .chainId(REGTEST_CHAIN_ID);

        return switch (type) {
            case LEGACY -> builder
                    .gasPrice(DEFAULT_GAS_PRICE)
                    .build();

            case TYPE_1 -> builder
                    .type(TransactionType.TYPE_1)
                    .gasPrice(DEFAULT_GAS_PRICE)
                    .accessList(EMPTY_ACCESS_LIST)
                    .build();

            case TYPE_2 -> builder
                    .type(TransactionType.TYPE_2)
                    .maxPriorityFeePerGas(DEFAULT_MAX_PRIORITY)
                    .maxFeePerGas(DEFAULT_MAX_FEE)
                    .accessList(EMPTY_ACCESS_LIST)
                    .build();

            case TYPE_4 -> builder
                    .type(TransactionType.TYPE_4)
                    .maxPriorityFeePerGas(DEFAULT_MAX_PRIORITY)
                    .maxFeePerGas(DEFAULT_MAX_FEE)
                    .accessList(EMPTY_ACCESS_LIST)
                    .authorizationList(fixedAuthorizationList())
                    .build();

            case TYPE_3 -> throw new IllegalArgumentException("Unsupported transaction type: " + type);
        };
    }

    private static CallArguments callArguments(TransactionType type, @Nullable BigInteger nonce, BigInteger gasLimit) {
        CallArguments args = new CallArguments();
        args.setFrom("0x0000000000000000000000000000000000000001");
        args.setTo(DEFAULT_RECEIVER.toHexString());
        if (nonce != null) {
            args.setNonce(hex(nonce));
        }
        args.setGas(hex(gasLimit));
        args.setValue("0x0");

        switch (type) {
            case LEGACY -> args.setGasPrice(hex(DEFAULT_GAS_PRICE.asBigInteger()));
            case TYPE_1 -> {
                setTypedFields(args, "0x1");
                args.setGasPrice(hex(DEFAULT_GAS_PRICE.asBigInteger()));
                args.setAccessList(List.of());
            }
            case TYPE_2 -> {
                setTypedFields(args, "0x2");
                setDynamicFeeFields(args);
            }
            case TYPE_4 -> {
                setTypedFields(args, "0x4");
                setDynamicFeeFields(args);
                args.setAuthorizationList(List.of(Rskip545TestSupport.defaultType4AuthorizationEntry()));
            }
            case TYPE_3 -> throw new IllegalArgumentException("Unsupported transaction type: " + type);
        }
        return args;
    }

    private static void setTypedFields(CallArguments args, String type) {
        args.setType(type);
        args.setChainId(hex(BigInteger.valueOf(REGTEST_CHAIN_ID)));
    }

    private static void setDynamicFeeFields(CallArguments args) {
        args.setMaxPriorityFeePerGas(hex(DEFAULT_MAX_PRIORITY.asBigInteger()));
        args.setMaxFeePerGas(hex(DEFAULT_MAX_FEE.asBigInteger()));
    }

    private static Stream<Arguments> typesAndBoundaries() {
        return SUPPORTED_TYPES.stream()
                .flatMap(type -> BOUNDARIES.stream().map(value -> Arguments.of(type, value)));
    }

    private static Stream<Arguments> defaultNonceTypes() {
        return Stream.of(TransactionType.TYPE_1, TransactionType.TYPE_2, TransactionType.TYPE_4)
                .map(Arguments::of);
    }

    private static String hex(BigInteger value) {
        return "0x" + value.toString(16);
    }

    private static List<SetCodeAuthorization> fixedAuthorizationList() {
        return AuthorizationListCodec.parseFromCallArguments(List.of(Rskip545TestSupport.defaultType4AuthorizationEntry()));
    }
}
