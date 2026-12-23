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
import org.ethereum.core.TransactionTypePrefix;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;
import org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema;
import org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.ListField;
import org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.ValidatedEnvelope;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPList;

import java.math.BigInteger;

import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.address;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.bytes;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.chainId;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.coinScalar;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.list;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.scalar;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.signatureR;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.signatureS;
import static org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.yParity;

public class Type1RawTransactionParser implements RawTransactionTypeParser<ParsedType1Transaction> {

    private static final int NONCE_INDEX = 1;
    private static final int GAS_PRICE_INDEX = 2;
    private static final int GAS_LIMIT_INDEX = 3;
    private static final int TO_INDEX = 4;
    private static final int VALUE_INDEX = 5;
    private static final int DATA_INDEX = 6;

    private static final ListField<byte[]> ACCESS_LIST = list(AccessListCodec::requireRawAccessListBytes);

    private static final TypedEnvelopeSchema SCHEMA = TypedEnvelopeSchema.of(
            TransactionType.TYPE_1.getTypeName(),
            chainId(),
            scalar(0, "Nonce is not valid", "Nonce"),
            coinScalar(1, "Gas Price is not valid", "Gas Price"),
            scalar(2, "Gas Limit is not valid", "Gas Limit"),
            address(),
            coinScalar(3, "Value is not valid", "Value"),
            bytes(), // data
            ACCESS_LIST,
            yParity(),
            signatureR(),
            signatureS()
    );

    @Override
    public ParsedType1Transaction parse(TransactionTypePrefix typePrefix, RLPList txFields) {
        ValidatedEnvelope envelope = SCHEMA.validate(txFields);

        byte[] nonce = CommonParsingUtils.nullToEmpty(txFields.get(NONCE_INDEX).getRLPData());
        Coin gasPrice = CommonParsingUtils.defaultValue(RLP.parseCoinNonNullZero(txFields.get(GAS_PRICE_INDEX).getRLPData()));
        byte[] gasLimit = CommonParsingUtils.nullToEmpty(txFields.get(GAS_LIMIT_INDEX).getRLPData());
        RskAddress receiveAddress = CommonParsingUtils.defaultAddress(RLP.parseRskAddress(txFields.get(TO_INDEX).getRLPData()));
        Coin value = CommonParsingUtils.defaultValue(RLP.parseCoinNullZero(txFields.get(VALUE_INDEX).getRLPData()));
        byte[] data = CommonParsingUtils.nullToEmpty(txFields.get(DATA_INDEX).getRLPData());

        return new ParsedType1Transaction(
                typePrefix,
                nonce,
                gasPrice,
                gasLimit,
                receiveAddress,
                value,
                data,
                envelope.signature(),
                envelope.get(ACCESS_LIST)
        );
    }

    @Override
    public ParsedType1Transaction parse(TransactionTypePrefix typePrefix, TransactionInput input, byte defaultChainId) {
        byte[] nonce = TransactionInput.resolveNonceBytes(input.nonce());
        Coin gasPrice = CommonParsingUtils.defaultValue(input.gasPrice());
        BigInteger gasLimit = TransactionInput.resolveGasLimit(input.gasLimit());
        RskAddress receiveAddress = CommonParsingUtils.defaultAddress(input.receiveAddress());
        Coin value = CommonParsingUtils.defaultValue(input.value());
        byte[] data = CommonParsingUtils.nullToEmpty(input.data());
        byte chainId = TransactionInput.resolveTypedChainId(input.chainId(), defaultChainId);
        byte[] accessListBytes = AccessListCodec.defaultAccessListBytes(input.accessListBytes());
        byte[] gasLimitBytes = CommonParsingUtils.unsignedBytes(gasLimit);
        CommonParsingUtils.requireLegacyScalarFields(nonce, gasPrice, gasLimitBytes, value);

        return new ParsedType1Transaction(
                typePrefix,
                nonce,
                gasPrice,
                gasLimitBytes,
                receiveAddress,
                value,
                data,
                new UnsignedSignature(chainId),
                accessListBytes
        );
    }
}
