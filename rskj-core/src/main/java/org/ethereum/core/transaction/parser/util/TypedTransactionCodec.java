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
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.util.RLPList;

import java.math.BigInteger;

public final class TypedTransactionCodec {

    private static final byte LOWER_REAL_V = 27;

    private TypedTransactionCodec() {
    }

    /**
     * Checks yParity, r and s together and builds the signature state. {@code chainId} was parsed
     * earlier with {@link #parseTypedTxChainId}, at its own envelope position.
     */
    public static SignatureState parseTypedSignatureState(RLPList txFields,
                                                      byte chainId,
                                                      int yParityIndex,
                                                      int rIndex,
                                                      int sIndex) {
        byte[] r = txFields.get(rIndex).getRLPData();
        byte[] s = txFields.get(sIndex).getRLPData();
        // Validated before the unsigned early return so the field is checked on every path.
        // Callers run requireFieldCount first, so the index always exists.
        byte yParity = CommonParsingUtils.parseCanonicalYParity(
                txFields.get(yParityIndex).getRLPData(), "Typed transaction yParity");

        if (r == null && s == null) {
            // An unsigned envelope carries no parity to report, and the encoders emit zero for one,
            // so zero is the only spelling that survives a re-encode unchanged.
            if (yParity != 0) {
                throw new IllegalArgumentException(
                        "Typed transaction yParity must be 0 when the signature is absent");
            }
            return new UnsignedSignature(chainId);
        }

        if (r == null || s == null) {
            throw new IllegalArgumentException("Typed transaction signature is incomplete");
        }
        // Canonical, like the authorization tuple's r/s: the components are held as values, so a
        // non-minimal encoding would not survive a re-encode unchanged.
        CommonParsingUtils.requireCanonicalSignatureComponent(r, "Signature R");
        CommonParsingUtils.requireCanonicalSignatureComponent(s, "Signature S");
        byte v = (byte) (LOWER_REAL_V + yParity);
        return new SignedSignature(chainId, ECDSASignature.fromComponents(r, s, v));
    }

    /**
     * Parses the chain ID for typed transactions (Type 1 / Type 2).
     * Per EIP-2718, the chain ID must be a canonical integer that fits in a single unsigned byte
     * (values 1–255). A zero chain ID is rejected: typed transactions require a chain ID.
     * Values larger than 255 are rejected to prevent cross-chain replay via silent truncation.
     */
    static byte parseTypedTxChainId(byte[] chainIdData) {
        if (chainIdData == null || chainIdData.length == 0) {
            throw new IllegalArgumentException("Typed transaction chainId must not be zero or absent");
        }
        CommonParsingUtils.requireCanonicalScalar(chainIdData, "Typed transaction chainId");
        BigInteger chainIdValue = new BigInteger(1, chainIdData);
        CommonParsingUtils.requireValidTypedChainId(chainIdValue);
        return chainIdValue.byteValue();
    }
}
