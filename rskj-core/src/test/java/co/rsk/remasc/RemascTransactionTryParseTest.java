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
package co.rsk.remasc;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.Rskip546TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.crypto.HashUtil;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RemascTransactionTryParseTest {

    private static final byte[] ZERO = Hex.decode("00");

    private static Transaction buildTx(RskAddress receiver, byte[] data, Coin value, byte[] gasPrice, byte[] gasLimit) {
        return Transaction.builder()
                .receiveAddress(receiver)
                .data(data)
                .value(value)
                .gasPrice(gasPrice)
                .gasLimit(gasLimit)
                .build();
    }

    private static Transaction remascShapedTx() {
        return buildTx(PrecompiledContracts.REMASC_ADDR, null, Coin.ZERO, ZERO, ZERO);
    }

    private static Optional<RemascTransaction> tryParse(Transaction tx) {
        return RemascTransaction.tryParse(tx.getEncoded());
    }

    @Test
    void remascTransaction_roundTripsThroughItsOwnEncoding() {
        RemascTransaction remascTx = new RemascTransaction(1);

        Optional<RemascTransaction> parsed = RemascTransaction.tryParse(remascTx.getEncoded());

        assertTrue(parsed.isPresent());
        assertEquals(remascTx.getHash(), parsed.get().getHash());
    }

    @Test
    void remascShapedWithNullData_isTheRemascTransaction() {
        assertTrue(tryParse(remascShapedTx()).isPresent());
    }

    @Test
    void remascShapedWithEmptyData_isTheRemascTransaction() {
        Transaction tx = buildTx(PrecompiledContracts.REMASC_ADDR, new byte[]{}, Coin.ZERO, ZERO, ZERO);

        assertTrue(tryParse(tx).isPresent());
    }

    @Test
    void withData_isNotTheRemascTransaction() {
        Transaction tx = buildTx(PrecompiledContracts.REMASC_ADDR, new byte[]{1, 2, 3, 4}, Coin.ZERO, ZERO, ZERO);

        assertTrue(tryParse(tx).isEmpty());
    }

    @Test
    void signed_isNotTheRemascTransaction() {
        Transaction tx = remascShapedTx();
        tx.sign(HashUtil.keccak256("cow".getBytes()));

        assertTrue(tryParse(tx).isEmpty());
    }

    @Test
    void addressedElsewhere_isNotTheRemascTransaction() {
        ECKey ecKey = ECKey.fromPrivate(HashUtil.keccak256("cat".getBytes()));
        RskAddress other = RLP.parseRskAddress(ByteUtil.cloneBytes(ecKey.getAddress()));

        assertTrue(tryParse(buildTx(other, null, Coin.ZERO, ZERO, ZERO)).isEmpty());
    }

    @Test
    void withValue_isNotTheRemascTransaction() {
        Transaction tx = buildTx(PrecompiledContracts.REMASC_ADDR, null, Coin.valueOf(10), ZERO, ZERO);

        assertTrue(tryParse(tx).isEmpty());
    }

    @Test
    void withGasPrice_isNotTheRemascTransaction() {
        Transaction tx = buildTx(PrecompiledContracts.REMASC_ADDR, null, Coin.ZERO, new byte[]{10}, ZERO);

        assertTrue(tryParse(tx).isEmpty());
    }

    @Test
    void withGasLimit_isNotTheRemascTransaction() {
        Transaction tx = buildTx(PrecompiledContracts.REMASC_ADDR, null, Coin.ZERO, ZERO, new byte[]{10});

        assertTrue(tryParse(tx).isEmpty());
    }

    @Test
    void typedEnvelopeShapedLikeRemasc_returnsEmpty() {
        byte[] typedRemascShaped = Rskip546TestSupport.unsignedRemascShapedType1Bytes();

        assertTrue(RemascTransaction.tryParse(typedRemascShaped).isEmpty());
    }

    @Test
    void remascWithGasLimitEncodedEmpty_isRejected() {
        byte[] emptyGasLimit = RLP.encodeList(Hex.decode("80"), ZERO, Hex.decode("80"),
                RLP.encodeElement(PrecompiledContracts.REMASC_ADDR.getBytes()), ZERO,
                Hex.decode("80"), Hex.decode("80"), Hex.decode("80"), Hex.decode("80"));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> RemascTransaction.tryParse(emptyGasLimit));
        assertTrue(ex.getMessage().contains("gasLimit must not be empty"));
    }


    @Test
    void validatedRemasc_cannotBeSignedWithAPrivateKey() {
        RemascTransaction remascTx = RemascTransaction.tryParse(new RemascTransaction(1).getEncoded()).orElseThrow();

        assertThrows(UnsupportedOperationException.class, () -> remascTx.sign(HashUtil.keccak256("cow".getBytes())));
        assertNull(remascTx.getSignature());
    }

    @Test
    void validatedRemasc_cannotHaveASignatureSet() {
        RemascTransaction remascTx = RemascTransaction.tryParse(new RemascTransaction(1).getEncoded()).orElseThrow();
        ECDSASignature signature = ECDSASignature.fromSignature(ECKey.fromPrivate(HashUtil.keccak256("cow".getBytes())).sign(remascTx.getRawHash().getBytes()));

        assertThrows(UnsupportedOperationException.class, () -> remascTx.setSignature(signature));
        assertNull(remascTx.getSignature());
    }

    @Test
    void validatedRemasc_cannotHaveALegacySignatureSet() {
        RemascTransaction remascTx = RemascTransaction.tryParse(new RemascTransaction(1).getEncoded()).orElseThrow();
        ECKey.ECDSASignature signature = ECKey.fromPrivate(HashUtil.keccak256("cow".getBytes())).sign(remascTx.getRawHash().getBytes());

        assertThrows(UnsupportedOperationException.class, () -> remascTx.setSignature(signature));
        assertNull(remascTx.getSignature());
    }

    @Test
    void minedRemasc_cannotBeSigned() {
        RemascTransaction remascTx = new RemascTransaction(1);

        assertThrows(UnsupportedOperationException.class, () -> remascTx.sign(HashUtil.keccak256("cow".getBytes())));
        assertNull(remascTx.getSignature());
    }

    @Test
    void validatedRemasc_staysDecodableAsRemascAfterARefusedSigning() {
        RemascTransaction remascTx = RemascTransaction.tryParse(new RemascTransaction(1).getEncoded()).orElseThrow();

        assertThrows(UnsupportedOperationException.class, () -> remascTx.sign(HashUtil.keccak256("cow".getBytes())));

        assertTrue(RemascTransaction.tryParse(remascTx.getEncoded()).isPresent());
    }
}
