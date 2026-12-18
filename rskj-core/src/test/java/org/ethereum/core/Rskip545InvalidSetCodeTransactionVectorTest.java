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

import co.rsk.core.RskAddress;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.util.RLP;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Known-answer tests for the RSKIP-545 vectors that make a whole set-code transaction invalid. Each
 * case changes one field of a raw transaction whose authorization list holds the spec's signed tuple,
 * and decoding the raw transaction must fail.
 */
class Rskip545InvalidSetCodeTransactionVectorTest {

    private static final RskAddress DESTINATION = new RskAddress("00000000000000000000000000000000000000bb");

    // RLP items of the spec's signed tuple: chain_id 33, address 0x1234...7890, nonce 0, y_parity 1, r, s.
    private static final String CHAIN_ID = "21";
    private static final String ADDRESS = "94" + "1234567890123456789012345678901234567890";
    private static final String NONCE = "80";
    private static final String Y_PARITY = "01";
    private static final String R = "a0" + "1ee45ad498fc0c39f6abb56072a4a6fd35a21053ed245b4bafee8f67b2d3dab1";
    private static final String S = "a0" + "0c4caf636ce61912cb585918862a7d449fbb4c9daebb3c37c57021656f5a491b";

    private static final String ZERO_32_BYTES = "00".repeat(32);

    @Test
    void specTuple_decodesInsideARawSetCodeTransaction() {
        Transaction tx = Transaction.fromRaw(rawSetCodeTransaction(DESTINATION, list(tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, R, S))));

        assertEquals(1, tx.getAuthorizationList().size());
    }

    @Test
    void emptyDestination_isInvalid() {
        byte[] raw = rawSetCodeTransaction(RskAddress.nullAddress(), list(tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, R, S)));

        assertThrows(IllegalArgumentException.class, () -> Transaction.fromRaw(raw));
    }

    @Test
    void emptyAuthorizationList_isInvalid() {
        byte[] raw = rawSetCodeTransaction(DESTINATION, list());

        assertThrows(IllegalArgumentException.class, () -> Transaction.fromRaw(raw));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidTuples")
    void tupleOutsideTheSpecShape_makesTheTransactionInvalid(String name, byte[] tuple) {
        byte[] raw = rawSetCodeTransaction(DESTINATION, list(tuple));

        assertThrows(IllegalArgumentException.class, () -> Transaction.fromRaw(raw));
    }

    static Stream<Arguments> invalidTuples() {
        return Stream.of(
                Arguments.of("5 elements", tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, R)),
                Arguments.of("7 elements", tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, R, S, "80")),
                Arguments.of("19-byte address", tuple(CHAIN_ID, "93" + "12345678901234567890123456789012345678", NONCE, Y_PARITY, R, S)),
                Arguments.of("21-byte address", tuple(CHAIN_ID, "95" + "123456789012345678901234567890123456789000", NONCE, Y_PARITY, R, S)),
                Arguments.of("chain_id with a leading zero", tuple("820021", ADDRESS, NONCE, Y_PARITY, R, S)),
                Arguments.of("nonce 0 as byte 0x00", tuple(CHAIN_ID, ADDRESS, "00", Y_PARITY, R, S)),
                Arguments.of("r with a leading zero", tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, "a0" + "00" + R.substring(2, 64), S)),
                Arguments.of("chain_id of 2^256", tuple("a1" + "01" + ZERO_32_BYTES, ADDRESS, NONCE, Y_PARITY, R, S)),
                Arguments.of("nonce of 2^64", tuple(CHAIN_ID, ADDRESS, "89" + "01" + "00".repeat(8), Y_PARITY, R, S)),
                Arguments.of("y_parity of 256", tuple(CHAIN_ID, ADDRESS, NONCE, "820100", R, S)),
                Arguments.of("r of 2^256", tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, "a1" + "01" + ZERO_32_BYTES, S)),
                Arguments.of("s of 2^256", tuple(CHAIN_ID, ADDRESS, NONCE, Y_PARITY, R, "a1" + "01" + ZERO_32_BYTES)));
    }

    private static byte[] tuple(String... encodedFields) {
        byte[][] fields = new byte[encodedFields.length][];
        for (int i = 0; i < encodedFields.length; i++) {
            fields[i] = Hex.decode(encodedFields[i]);
        }
        return RLP.encodeList(fields);
    }

    private static byte[] list(byte[]... tuples) {
        return RLP.encodeList(tuples);
    }

    private static byte[] rawSetCodeTransaction(RskAddress destination, byte[] authorizationList) {
        return Rskip545TestSupport.buildRawType4Bytes(Rskip545TestSupport.defaultSignedType4Fields(destination, authorizationList));
    }
}
