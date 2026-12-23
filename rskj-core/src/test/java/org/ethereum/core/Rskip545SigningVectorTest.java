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
import org.bouncycastle.util.BigIntegers;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.parser.util.AuthorizationListCodec;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.util.RLP;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;

import static co.rsk.RskTestUtils.createRepository;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Known-answer tests for the "Authorization signing" vectors of the RSKIP-545 spec.
 * Every expected value is a literal copied from the spec text.
 */
class Rskip545SigningVectorTest {

    private static final byte[] PRIVATE_KEY = Hex.decode("ac0974bec39a17e36ba4a6b4d238ff944bacb478cbed5efcae784d7bf4f2ff80");
    private static final RskAddress AUTHORITY = new RskAddress("f39Fd6e51aad88F6F4ce6aB8827279cffFb92266");
    private static final RskAddress DELEGATE = new RskAddress("1234567890123456789012345678901234567890");
    private static final BigInteger CHAIN_ID = BigInteger.valueOf(33);

    private static final byte[] SIGNING_PREIMAGE = Hex.decode("05d72194123456789012345678901234567890123456789080");
    private static final byte[] MESSAGE_HASH = Hex.decode("84697cf20ff2af42b3c4a186e0daab3adcb423ac8c0df0c21d5d48405fa2f23f");
    private static final byte[] SIGNED_TUPLE = Hex.decode(
            "f85a219412345678901234567890123456789012345678908001"
                    + "a01ee45ad498fc0c39f6abb56072a4a6fd35a21053ed245b4bafee8f67b2d3dab1"
                    + "a00c4caf636ce61912cb585918862a7d449fbb4c9daebb3c37c57021656f5a491b");
    private static final BigInteger R = new BigInteger("1ee45ad498fc0c39f6abb56072a4a6fd35a21053ed245b4bafee8f67b2d3dab1", 16);
    private static final BigInteger S = new BigInteger("0c4caf636ce61912cb585918862a7d449fbb4c9daebb3c37c57021656f5a491b", 16);
    private static final byte[] DELEGATION_INDICATOR = Hex.decode("ef01001234567890123456789012345678901234567890");

    @Test
    void specVectorsAreConsistentWithEachOther() {
        assertAll(
                () -> assertArrayEquals(MESSAGE_HASH, HashUtil.keccak256(SIGNING_PREIMAGE), "keccak256 of the spec preimage"),
                () -> assertEquals(AUTHORITY, new RskAddress(ECKey.fromPrivate(PRIVATE_KEY).getAddress()), "address of the spec key"));
    }

    @Test
    void specTuple_decodesToTheSpecFields() {
        SetCodeAuthorization authorization = decodeSpecTuple();

        assertAll(
                () -> assertEquals(CHAIN_ID, authorization.getChainId(), "chain_id"),
                () -> assertEquals(DELEGATE, authorization.getAddress(), "address"),
                () -> assertEquals(BigInteger.ZERO, authorization.getNonceAsInteger(), "nonce"),
                () -> assertEquals(28, authorization.getSignature().getV(), "y_parity 1 as v = 27 + 1"),
                () -> assertEquals(R, authorization.getSignature().getR(), "r"),
                () -> assertEquals(S, authorization.getSignature().getS(), "s"));
    }

    @Test
    void specFields_encodeToTheSpecTupleBytes() {
        assertArrayEquals(SIGNED_TUPLE, AuthorizationListCodec.encodeTuple(specAuthorization()));
    }

    @Test
    void specFields_signingHashIsTheSpecMessageHash() {
        assertArrayEquals(MESSAGE_HASH, specAuthorization().getSigningHash());
    }

    @Test
    void specTuple_recoversTheSpecAuthorityAndDelegatesIt() {
        Repository repository = createRepository();
        repository.createAccount(AUTHORITY);
        repository.addBalance(AUTHORITY, Coin.valueOf(1));

        new SetCodeAuthorizationTransactionExecutor().processAuthorizationTuple(repository, CHAIN_ID, specAuthorization());

        assertAll(
                () -> assertArrayEquals(DELEGATION_INDICATOR, repository.getCode(AUTHORITY), "code of the spec authority"),
                () -> assertEquals(BigInteger.ONE, repository.getNonce(AUTHORITY), "nonce of the spec authority"));
    }

    /** Built from the spec's field values, so codec defects cannot mask signing or recovery defects. */
    private static SetCodeAuthorization specAuthorization() {
        return new SetCodeAuthorization(CHAIN_ID, DELEGATE, new byte[0], ECDSASignature.fromComponents(
                BigIntegers.asUnsignedByteArray(R), BigIntegers.asUnsignedByteArray(S), (byte) 28));
    }

    private static SetCodeAuthorization decodeSpecTuple() {
        return AuthorizationListCodec.decodeTuple(RLP.decodeFirstElement(SIGNED_TUPLE, 0));
    }
}
