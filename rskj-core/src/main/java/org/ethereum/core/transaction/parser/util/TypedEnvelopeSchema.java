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

import co.rsk.core.RskAddress;
import org.ethereum.core.transaction.parser.SignatureState;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPElement;
import org.ethereum.util.RLPList;

import java.util.function.Function;
import java.util.stream.IntStream;

/**
 * Declarative description of a typed transaction envelope, validated in one call.
 *
 * <p>{@link #validate} checks the field count, then every field in envelope order, running all of
 * one field's checks before the next field's, then yParity, r and s together. The first failing
 * check decides the error. Per field:
 * <ul>
 *   <li>{@link #chainId()}: byte-string framing, then non-empty, canonical and at most 255</li>
 *   <li>{@link #scalar} and {@link #coinScalar}: framing, data-word size, then canonical encoding</li>
 *   <li>{@link #address()} and {@link #nonNullAddress}: framing, the 20-byte address, then the empty
 *       address when it is not allowed</li>
 *   <li>{@link #bytes()}, {@link #yParity()}, {@link #signatureR()} and {@link #signatureS()}: framing</li>
 *   <li>{@link #list}: its codec, which checks its own framing</li>
 * </ul>
 * The signature step (yParity, the unsigned rule, the r/s pair) runs after the last field, because
 * whether r and s are present decides which yParity is valid. Typed envelopes declare yParity, r and
 * s last, so the step also sits in envelope order. Checks that relate two fields, such as the fee cap,
 * belong to the caller and run after {@code validate}.
 *
 * <p>Every schema declares exactly one each of {@link #chainId()}, {@link #yParity()},
 * {@link #signatureR()} and {@link #signatureS()}, and every {@link #list} field carries the codec
 * that checks it, so no field can be declared without its checks. A list field is excluded from
 * byte-string framing; its codec checks its framing. Nonce and gas limit are measured on their raw
 * length, while value and fee fields are measured on {@link co.rsk.core.Coin#getBytes()}, which is
 * signed two's complement, so the sign byte counts. A leading-zero 33-byte coin therefore passes the
 * size check and fails the canonical one, and a canonical 32-byte coin with the top bit set fails
 * the size check.
 */
public final class TypedEnvelopeSchema {

    private final String typeName;
    private final Field[] fields;
    private final int chainIdIndex;
    private final int yParityIndex;
    private final int rIndex;
    private final int sIndex;

    private TypedEnvelopeSchema(String typeName, Field[] fields) {
        this.typeName = typeName;
        this.fields = fields;
        this.chainIdIndex = soleIndexOf(fields, Kind.CHAIN_ID);
        this.yParityIndex = soleIndexOf(fields, Kind.Y_PARITY);
        this.rIndex = soleIndexOf(fields, Kind.SIGNATURE_R);
        this.sIndex = soleIndexOf(fields, Kind.SIGNATURE_S);
    }

    private static void requireExactlyOne(Field[] fields, Kind kind) {
        long count = IntStream.range(0, fields.length).filter(i -> fields[i].kind == kind).count();
        if (count != 1) {
            throw new IllegalArgumentException(
                    "A typed envelope schema must declare exactly one " + kind + " field, got " + count);
        }
    }

    private static int soleIndexOf(Field[] fields, Kind kind) {
        requireExactlyOne(fields, kind);
        return IntStream.range(0, fields.length).filter(i -> fields[i].kind == kind).findFirst().getAsInt();
    }

    /** Expected field count is {@code fields.length}; fields are listed in envelope index order. */
    public static TypedEnvelopeSchema of(String typeName, Field... fields) {
        return new TypedEnvelopeSchema(typeName, fields.clone());
    }

    /** A byte-string field with no further checks. */
    public static Field bytes() {
        return new Field(Kind.BYTES, null, null, null);
    }

    /**
     * A list-valued field, excluded from byte-string framing and checked by {@code codec}, which
     * receives the raw element and returns the decoded value; read it back with
     * {@link ValidatedEnvelope#get}.
     */
    public static <V> ListField<V> list(Function<RLPElement, V> codec) {
        return new ListField<>(codec);
    }

    /** The {@code to} field: a non-empty payload must be a valid address, empty means contract creation. */
    public static Field address() {
        return new Field(Kind.ADDRESS, null, null, null);
    }

    /** Like {@link #address()}, but an empty address is rejected with {@code emptyMessage}. */
    public static Field nonNullAddress(String emptyMessage) {
        return new Field(Kind.ADDRESS, emptyMessage, null, null);
    }

    /** A scalar measured on its raw byte length (nonce, gas limit). */
    public static Field scalar(String dataWordMessage, String canonicalLabel) {
        return new Field(Kind.SCALAR, null, dataWordMessage, canonicalLabel);
    }

    /** A scalar measured on {@link co.rsk.core.Coin#getBytes()}, signed two's complement so the sign byte counts (value, fees). */
    public static Field coinScalar(String dataWordMessage, String canonicalLabel) {
        return new Field(Kind.COIN_SCALAR, null, dataWordMessage, canonicalLabel);
    }

    /** The chainId field, checked at its own position by {@link TypedTransactionCodec#parseTypedTxChainId}. */
    public static Field chainId() {
        return new Field(Kind.CHAIN_ID, null, null, null);
    }

    /** The yParity field, checked with the other signature fields by {@link TypedTransactionCodec}. */
    public static Field yParity() {
        return new Field(Kind.Y_PARITY, null, null, null);
    }

    /** The signature r field, checked with the other signature fields by {@link TypedTransactionCodec}. */
    public static Field signatureR() {
        return new Field(Kind.SIGNATURE_R, null, null, null);
    }

    /** The signature s field, checked with the other signature fields by {@link TypedTransactionCodec}. */
    public static Field signatureS() {
        return new Field(Kind.SIGNATURE_S, null, null, null);
    }

    /** Runs every check of the envelope and returns the list values and the signature state. */
    public ValidatedEnvelope validate(RLPList txFields) {
        CommonParsingUtils.requireFieldCount(txFields, fields.length, typeName);
        Object[] values = new Object[fields.length];
        for (int i = 0; i < fields.length; i++) {
            values[i] = checkField(fields[i], txFields.get(i), i);
        }
        SignatureState signature = TypedTransactionCodec.parseTypedSignatureState(
                txFields, (byte) values[chainIdIndex], yParityIndex, rIndex, sIndex);
        return new ValidatedEnvelope(fields, values, signature);
    }

    /**
     * Runs all of one field's checks and returns its decoded value: the codec's result for a list
     * field, the chainId for the chainId field, and null for every other field. The switch is an
     * expression, so the compiler rejects it unless every {@link Kind} has an arm.
     */
    private static Object checkField(Field field, RLPElement element, int index) {
        byte[] data = null;
        if (field.kind != Kind.LIST) {
            CommonParsingUtils.requireByteStringFramed(element, "Transaction field at index " + index);
            data = element.getRLPData();
        }
        return switch (field.kind) {
            case LIST -> ((ListField<?>) field).codec.apply(element);
            case CHAIN_ID -> TypedTransactionCodec.parseTypedTxChainId(data);
            case ADDRESS -> {
                requireAddress(data, field.emptyAddressMessage);
                yield null;
            }
            case SCALAR -> {
                CommonParsingUtils.requireDataWordBytes(CommonParsingUtils.nullToEmpty(data), field.dataWordMessage);
                CommonParsingUtils.requireCanonicalScalar(data, field.canonicalLabel);
                yield null;
            }
            case COIN_SCALAR -> {
                CommonParsingUtils.requireDataWordCoin(RLP.parseCoinNullZero(data), field.dataWordMessage);
                CommonParsingUtils.requireCanonicalScalar(data, field.canonicalLabel);
                yield null;
            }
            // Framing only. yParity, r and s are checked together after the last field.
            case BYTES, Y_PARITY, SIGNATURE_R, SIGNATURE_S -> null;
        };
    }

    private static void requireAddress(byte[] data, String emptyAddressMessage) {
        RskAddress address = RLP.parseRskAddress(data);
        if (emptyAddressMessage != null && address.equals(RskAddress.nullAddress())) {
            throw new IllegalArgumentException(emptyAddressMessage);
        }
    }

    private enum Kind { BYTES, LIST, ADDRESS, SCALAR, COIN_SCALAR, CHAIN_ID, Y_PARITY, SIGNATURE_R, SIGNATURE_S }

    /** One envelope slot; build with the static factories of {@link TypedEnvelopeSchema}. */
    public static class Field {
        private final Kind kind;
        private final String emptyAddressMessage;
        private final String dataWordMessage;
        private final String canonicalLabel;

        private Field(Kind kind, String emptyAddressMessage, String dataWordMessage, String canonicalLabel) {
            this.kind = kind;
            this.emptyAddressMessage = emptyAddressMessage;
            this.dataWordMessage = dataWordMessage;
            this.canonicalLabel = canonicalLabel;
        }
    }

    /** A list-valued slot and the codec that checks and decodes it; build with {@link #list}. */
    public static final class ListField<V> extends Field {
        private final Function<RLPElement, V> codec;

        private ListField(Function<RLPElement, V> codec) {
            super(Kind.LIST, null, null, null);
            this.codec = codec;
        }
    }

    /** The outcome of a successful {@link #validate}: the decoded list values and the signature state. */
    public static final class ValidatedEnvelope {
        private final Field[] fields;
        private final Object[] values;
        private final SignatureState signature;

        private ValidatedEnvelope(Field[] fields, Object[] values, SignatureState signature) {
            this.fields = fields;
            this.values = values;
            this.signature = signature;
        }

        /** The value {@code field}'s codec returned; {@code field} must be declared in this schema. */
        @SuppressWarnings("unchecked")
        public <V> V get(ListField<V> field) {
            for (int i = 0; i < fields.length; i++) {
                if (fields[i] == field) {
                    return (V) values[i];
                }
            }
            throw new IllegalArgumentException("List field is not declared in this schema");
        }

        public SignatureState signature() {
            return signature;
        }
    }
}
