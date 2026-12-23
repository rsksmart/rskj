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
package co.rsk.remasc;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.util.HexUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.SignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.parser.ParsedType0Transaction;
import org.ethereum.core.transaction.parser.RawTransactionEnvelopeParser;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.PrecompiledContracts;

import java.math.BigInteger;
import java.util.Optional;

/**
 * Tx that invokes Remasc's processMinersFees method: the last transaction of every block, unsigned
 * and paying no fees.
 *
 * <p>Use {@code instanceof} to recognise one. There are two ways to obtain an instance:
 * {@link #tryParse(byte[])}, which decodes the Remasc slot of an incoming block and enforces every
 * Remasc rule, and {@link #RemascTransaction(long)}, which the miner uses to build the one for the
 * block it is mining.
 */
public class RemascTransaction extends Transaction {
    private static final byte[] ZERO_BYTE_ARRAY = new byte[]{0};
    private static final String NOT_SIGNABLE = "The Remasc transaction is not signed";

    /**
     * The Remasc transaction is not signed so it has no sender.
     * Due to a bug in the implementation before mainnet release, this address has a special encoding.
     * Instead of the empty array, it is encoded as the array with just one zero.
     * This instance should not be used for any other reason.
     */
    public static final RskAddress REMASC_ADDRESS = new RskAddress(new byte[20]) {
        @Override
        public String toJsonString() {
            return HexUtils.toUnformattedJsonHex(new byte[20]);
        }

        @Override
        public byte[] getBytes() {
            return new byte[]{0};
        }
    };

    /**
     * Returns the Remasc transaction encoded by {@code rawData}, or empty when those bytes are not
     * a legacy envelope with the Remasc shape. A typed envelope and a malformed one also return
     * empty, so the caller decodes them through the ordinary parser, which reports the error.
     *
     * A gas limit encoded as the empty string is the one failure not left to that parser:
     * construction does not validate, so the ordinary parser would accept those bytes and the
     * error would be lost. It is reported here instead.
     *
     * @throws IllegalArgumentException when the bytes have the Remasc shape but encode gasLimit as an empty string
     */
    public static Optional<RemascTransaction> tryParse(byte[] rawData) {
        ParsedType0Transaction parsed;
        try {
            parsed = RawTransactionEnvelopeParser.parseLegacy(rawData);
        } catch (RuntimeException notALegacyEnvelope) {
            return Optional.empty();
        }

        RemascTransaction candidate = new RemascTransaction(parsed);

        if (!hasRemascShape(candidate)) {
            return Optional.empty();
        }
        if (candidate.isLegacyGasLimitEncodedEmpty()) {
            throw new IllegalArgumentException("Remasc transaction gasLimit must not be empty");
        }

        return Optional.of(candidate);
    }

    private RemascTransaction(ParsedType0Transaction parsed) {
        super(parsed);
    }

    private static boolean hasRemascShape(Transaction tx) {
        byte[] data = tx.getData();

        if ((null != data && data.length != 0) || null != tx.getSignature()) {
            return false;
        }

        return PrecompiledContracts.REMASC_ADDR.equals(tx.getReceiveAddress())
                && Coin.ZERO.equals(tx.getValue())
                && BigInteger.ZERO.equals(new BigInteger(1, tx.getGasLimit()))
                && Coin.ZERO.equals(tx.getGasPrice());
    }

    public RemascTransaction(long blockNumber) {
        super(ByteUtil.longToBytesNoLeadZeroes(blockNumber - 1),
                ZERO_BYTE_ARRAY,
                ZERO_BYTE_ARRAY,
                PrecompiledContracts.REMASC_ADDR.getBytes(),
                ZERO_BYTE_ARRAY,
                null);
    }

    @Override
    public long transactionCost(
            Constants constants,
            ActivationConfig.ForBlock activations,
            SignatureCache signatureCache) {
        // RemascTransaction does not pay any fees
        return 0;
    }

    @Override
    public RskAddress getSender() { // lgtm [java/non-sync-override]
        return REMASC_ADDRESS;
    }

    @Override
    public void sign(byte[] privKeyBytes) {
        throw new UnsupportedOperationException(NOT_SIGNABLE);
    }

    @Override
    public void setSignature(ECDSASignature signature) {
        throw new UnsupportedOperationException(NOT_SIGNABLE);
    }

    @Override
    public void setSignature(ECKey.ECDSASignature signature) {
        throw new UnsupportedOperationException(NOT_SIGNABLE);
    }

    @Override
    public boolean acceptTransactionSignature(byte chainId) {
        // RemascTransaction is not signed and not signature validation should be done
        return true;
    }

    @Override
    public boolean hasAcceptableSignatureComponents() {
        // RemascTransaction is not signed, so it has no signature components to check
        return true;
    }

}
