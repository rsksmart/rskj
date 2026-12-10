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
import co.rsk.remasc.RemascTransaction;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.crypto.ECKey;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPList;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.MockedConstruction;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mockConstruction;

class BlockBodyCodecTest {

    private static final ECKey TEST_KEY = new ECKey();
    private static final RskAddress TEST_ADDRESS = new RskAddress("0x1234567890123456789012345678901234567890");

    @Test
    void decodeTransactions_legacyRemascAtLastPosition_succeeds() {
        RemascTransaction remascTx = new RemascTransaction(1);
        byte[] legacyEncoded = remascTx.getEncoded();

        byte[] rlpList = RLP.encodeList(legacyEncoded);
        RLPList txList = RLP.decodeList(rlpList);

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

        assertEquals(1, decoded.size());
        assertInstanceOf(RemascTransaction.class, decoded.get(0));
    }

    @Test
    void decodeTransactions_remascSlotIsNotParsedThroughTheTypedPath() {
        byte[] rlpList = RLP.encodeList(new RemascTransaction(1).getEncoded());
        RLPList txList = RLP.decodeList(rlpList);

        try (MockedConstruction<ImmutableTransaction> typedParses = mockConstruction(ImmutableTransaction.class)) {
            List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

            assertTrue(typedParses.constructed().isEmpty(), "The Remasc slot must be decoded as a legacy RemascTransaction, not through the generic parser");
            assertInstanceOf(RemascTransaction.class, decoded.get(0));
        }
    }

    @ParameterizedTest
    @CsvSource({"80,80,80", "80,80,00", "80,00,80", "80,00,00", "00,80,80", "00,80,00", "00,00,80", "00,00,00"})
    void decodeTransactions_remascWithGasLimitEncodedEmpty_isRejected(String gasPrice, String value, String rs) {
        byte[] control = remascShaped(gasPrice, "00", value, rs);
        byte[] emptyGasLimit = remascShaped(gasPrice, "80", value, rs);

        assertInstanceOf(RemascTransaction.class,
                BlockBodyCodec.decodeTransactions(RLP.decodeList(RLP.encodeList(control))).get(0));
        assertThrows(IllegalArgumentException.class,
                () -> BlockBodyCodec.decodeTransactions(RLP.decodeList(RLP.encodeList(emptyGasLimit))));
    }


    @Test
    void decodeTransactions_typedTxAtLastPosition_isNotTreatedAsRemasc() {
        byte[] encoded = BlockBodyCodec.encodeTransaction(buildSignedType1());
        RLPList txList = RLP.decodeList(RLP.encodeList(encoded));

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

        assertEquals(1, decoded.size());
        assertFalse(decoded.get(0) instanceof RemascTransaction, "A typed transaction at the last position must not be treated as a remasc transaction");
        assertTrue(decoded.get(0).getType().isTyped());
    }

    @Test
    void decodeTransactions_unsignedTypedEnvelopeInRemascSlot_isNotConvertedIntoRemasc() {
        Transaction typedRemasc = Transaction.fromRaw(Rskip546TestSupport.unsignedRemascShapedType1Bytes());
        RLPList txList = RLP.decodeList(RLP.encodeList(BlockBodyCodec.encodeTransaction(typedRemasc)));

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

        assertFalse(decoded.get(0) instanceof RemascTransaction,
                "A typed envelope must never become the Remasc transaction");
    }


    @Test
    void decodeTransactions_emptyList_returnsNoTransactions() {
        RLPList txList = RLP.decodeList(RLP.encodeList());

        assertEquals(0, BlockBodyCodec.decodeTransactions(txList).size());
    }


    @Test
    void decodeTransactions_remascShapedTxBeforeTheLastPosition_isNotConverted() {
        byte[] remascEncoded = new RemascTransaction(1).getEncoded();
        RLPList txList = RLP.decodeList(RLP.encodeList(remascEncoded, remascEncoded));

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

        assertEquals(2, decoded.size());
        assertFalse(decoded.get(0) instanceof RemascTransaction, "Only the last element of the body is the Remasc slot");
        assertInstanceOf(RemascTransaction.class, decoded.get(1));
    }

    @ParameterizedTest
    @MethodSource("malformedRemascSlots")
    void decodeTransactions_malformedBytesInRemascSlot_areStillReported(String label, byte[] rawData) {
        RLPList txList = RLP.decodeList(RLP.encodeList(rawData));

        assertThrows(IllegalArgumentException.class, () -> BlockBodyCodec.decodeTransactions(txList), label);
    }

    @Test
    void decodeTransactions_remascFramedWithTheReservedPrefix_isRejected() {
        byte[] fields = rlpListPayload(new RemascTransaction(1).getEncoded());

        // 0xff is 0xf7 + 8: RLP reads it as a list header with an eight-byte length, so these bytes
        // decode, but RSKIP-543 reserves the byte as a transaction type.
        byte[] reservedFrame = new byte[9 + fields.length];
        reservedFrame[0] = (byte) 0xff;
        reservedFrame[7] = (byte) (fields.length >> 8);
        reservedFrame[8] = (byte) fields.length;
        System.arraycopy(fields, 0, reservedFrame, 9, fields.length);

        RLPList txList = RLP.decodeList(RLP.encodeList(reservedFrame));

        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                () -> BlockBodyCodec.decodeTransactions(txList), "The Remasc slot must reject the reserved 0xff prefix, like every other slot");
        assertTrue(thrown.getMessage().contains("0xff is reserved"));
    }

    static Stream<Arguments> malformedRemascSlots() {
        byte[] remascAddress = RLP.encodeElement(PrecompiledContracts.REMASC_ADDR.getBytes());
        byte[] empty = Hex.decode("80");
        byte[] zero = Hex.decode("00");
        return Stream.of(
                Arguments.of("eight fields", RLP.encodeList(empty, zero, zero, remascAddress, zero, empty, empty, empty)),
                Arguments.of("ten fields", RLP.encodeList(empty, zero, zero, remascAddress, zero, empty, empty, empty, empty, empty)),
                Arguments.of("not an RLP list", Hex.decode("83616263")));
    }


    @Test
    void decodeTransactions_fullBodyWithRemascLast_roundTripsUnchanged() {
        List<Transaction> original = List.of(buildSignedLegacy(), buildSignedType1(), new RemascTransaction(1));

        byte[] encodedBody = BlockBodyCodec.encodeTransactions(original);
        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(RLP.decodeList(encodedBody));

        assertEquals(original.size(), decoded.size());
        for (int i = 0; i < original.size(); i++) {
            assertArrayEquals(original.get(i).getEncoded(), decoded.get(i).getEncoded());
            assertEquals(original.get(i).getHash(), decoded.get(i).getHash());
        }
        assertInstanceOf(RemascTransaction.class, decoded.get(2));
        assertArrayEquals(encodedBody, BlockBodyCodec.encodeTransactions(decoded));
    }

    @Test
    void decodeTransactions_remascWithNonCanonicalNonce_isAccepted() {
        byte[] nonMinimalNonce = RLP.encodeList(RLP.encodeElement(Hex.decode("0001")),
                Hex.decode("00"), Hex.decode("00"),
                RLP.encodeElement(PrecompiledContracts.REMASC_ADDR.getBytes()), Hex.decode("00"),
                Hex.decode("80"), Hex.decode("80"), Hex.decode("80"), Hex.decode("80"));

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(RLP.decodeList(RLP.encodeList(nonMinimalNonce)));

        assertInstanceOf(RemascTransaction.class, decoded.get(0));
        assertArrayEquals(Hex.decode("0001"), decoded.get(0).getNonce());
    }


    @Test
    void decodeTransactions_ordinaryLegacyTxAtLastPosition_isNotTreatedAsRemasc() {
        Transaction legacyTx = buildSignedLegacy();
        RLPList txList = RLP.decodeList(RLP.encodeList(BlockBodyCodec.encodeTransaction(legacyTx)));

        List<Transaction> decoded = BlockBodyCodec.decodeTransactions(txList);

        assertEquals(1, decoded.size());
        assertFalse(decoded.get(0) instanceof RemascTransaction);
        assertArrayEquals(legacyTx.getEncoded(), decoded.get(0).getEncoded());
    }

    static byte[] remascShaped(String gasPrice, String gasLimit, String value, String rs) {
        return RLP.encodeList(Hex.decode("80"), Hex.decode(gasPrice), Hex.decode(gasLimit),
                RLP.encodeElement(PrecompiledContracts.REMASC_ADDR.getBytes()), Hex.decode(value),
                Hex.decode("80"), Hex.decode("80"), Hex.decode(rs), Hex.decode(rs));
    }

    private static byte[] rlpListPayload(byte[] rlpList) {
        int firstByte = rlpList[0] & 0xFF;
        int headerLength = firstByte <= 0xF7 ? 1 : 1 + (firstByte - 0xF7);
        return Arrays.copyOfRange(rlpList, headerLength, rlpList.length);
    }

    private static Transaction buildSignedLegacy() {
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.ONE.toByteArray())
                .receiveAddress(TEST_ADDRESS)
                .value(Coin.valueOf(1_000))
                .gasPrice(BigInteger.valueOf(1_000_000_000).toByteArray())
                .gasLimit(BigInteger.valueOf(21_000).toByteArray())
                .build();
        tx.sign(TEST_KEY.getPrivKeyBytes());
        return tx;
    }

    private static Transaction buildSignedType1() {
        Transaction tx = Rskip546TestSupport.unsignedType1(
                (byte) 33,
                TEST_ADDRESS,
                Coin.valueOf(1_000_000_000),
                BigInteger.ONE.toByteArray(),
                new byte[0],
                Rskip546TestSupport.EMPTY_ACCESS_LIST);
        tx.sign(TEST_KEY.getPrivKeyBytes());
        return tx;
    }
}
