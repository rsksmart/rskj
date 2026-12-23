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
package org.ethereum.core.transaction.parser.util;

import org.ethereum.core.transaction.parser.SignatureState;
import org.ethereum.core.transaction.parser.SignedSignature;
import org.ethereum.core.transaction.parser.UnsignedSignature;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.ethereum.core.Rskip546TestSupport.signatureWord;

/**
 * Unit tests for {@link TypedTransactionCodec}.
 *
 * <p>Typed transactions (EIP-2718 Type 1 / Type 2) use yParity instead of EIP-155 V,
 * and carry an explicit chainId that must be 1–255.
 */
class TypedTransactionCodecTest {

    @Test
    void parseTypedSignatureState_bothRsAbsent_returnsUnsignedWithChainId() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),  // chainId = 33
                RLP.encodeElement(null),              // yParity absent
                RLP.encodeElement(null),              // r absent
                RLP.encodeElement(null)               // s absent
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        SignatureState state = TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3);

        assertInstanceOf(UnsignedSignature.class, state);
        assertEquals(33, ((UnsignedSignature) state).chainId() & 0xFF);
    }

    /** yParity is validated on the unsigned path too, not only when r and s are present. */
    @Test
    void parseTypedSignatureState_unsignedWithMultiByteYParity_throws() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),      // chainId = 33
                RLP.encodeElement(new byte[]{0, 1}),    // yParity spans two bytes
                RLP.encodeElement(null),                // r absent
                RLP.encodeElement(null)                 // s absent
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    @Test
    void parseTypedSignatureState_unsignedWithYParityOutOfRange_throws() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeElement(new byte[]{2}),   // invalid yParity
                RLP.encodeElement(null),
                RLP.encodeElement(null)
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    @Test
    void parseTypedSignatureState_rPresentSAbsent_throws() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeByte((byte) 0),
                RLP.encodeElement(signatureWord()),  // r present
                RLP.encodeElement(null)              // s absent
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    @Test
    void parseTypedSignatureState_rAbsentSPresent_throws() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeByte((byte) 0),
                RLP.encodeElement(null),             // r absent
                RLP.encodeElement(signatureWord())   // s present
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    @ParameterizedTest
    @ValueSource(bytes = {0, 1})
    void parseTypedSignatureState_validYParity_returnsSignedSignature(byte yParity) {
        byte[] dummyRS = signatureWord();
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),       // chainId = 33
                RLP.encodeByte(yParity),                 // yParity, as the encoder spells it
                RLP.encodeElement(dummyRS),              // r
                RLP.encodeElement(dummyRS)               // s
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        SignatureState state = TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3);

        assertInstanceOf(SignedSignature.class, state);
        assertEquals(33, ((SignedSignature) state).chainId() & 0xFF);
    }

    /**
     * RLP encodes the integer 0 as an empty item, so an absent yParity field is the canonical
     * encoding of yParity 0 — not a missing field. It must decode to {@code v = 27}.
     */
    @Test
    void parseTypedSignatureState_emptyYParity_decodesAsZero() {
        byte[] dummyRS = signatureWord();
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),  // chainId = 33
                RLP.encodeByte((byte) 0),           // yParity = 0, canonically encoded as empty
                RLP.encodeElement(dummyRS),         // r
                RLP.encodeElement(dummyRS)          // s
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);
        assertNull(list.get(1).getRLPData(), "yParity 0 must be encoded as an empty RLP item");

        SignatureState state = TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3);

        assertInstanceOf(SignedSignature.class, state);
        assertEquals((byte) 27, ((SignedSignature) state).signature().getV());
    }

    @Test
    void parseTypedSignatureState_yParityOutOfRange_throws() {
        byte[] dummyRS = signatureWord();
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeElement(new byte[]{2}),   // invalid yParity
                RLP.encodeElement(dummyRS),
                RLP.encodeElement(dummyRS)
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    /** The shared parse rejects 0x00 on the envelope, as it already did on the authorization tuple. */
    @Test
    void parseTypedSignatureState_yParityLeadingZero_throws() {
        byte[] dummyRS = signatureWord();
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeElement(new byte[]{0}),
                RLP.encodeElement(dummyRS),
                RLP.encodeElement(dummyRS)
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
        assertTrue(ex.getMessage().contains("must not have leading zero bytes"), ex.getMessage());
    }

    @Test
    void parseTypedSignatureState_unsignedYParityLeadingZero_throws() {
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeElement(new byte[]{0}),
                RLP.encodeElement(null),
                RLP.encodeElement(null)
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }

    @Test
    void parseTypedSignatureState_yParityMultiByte_throws() {
        byte[] dummyRS = signatureWord();
        byte[] encoded = RLP.encodeList(
                RLP.encodeElement(new byte[]{33}),
                RLP.encodeElement(new byte[]{0, 1}),
                RLP.encodeElement(dummyRS),
                RLP.encodeElement(dummyRS)
        );
        RLPList list = (RLPList) RLP.decode2(encoded).get(0);

        assertThrows(IllegalArgumentException.class,
                () -> TypedTransactionCodec.parseTypedSignatureState(list, (byte) 33, 1, 2, 3));
    }
}
