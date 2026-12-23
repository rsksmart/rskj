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

import co.rsk.core.exception.InvalidRskAddressException;
import org.ethereum.core.transaction.parser.UnsignedSignature;
import org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.Field;
import org.ethereum.core.transaction.parser.util.TypedEnvelopeSchema.ListField;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPList;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TypedEnvelopeSchemaTest {

    private static final byte[] EMPTY_LIST = RLP.encodeList();
    private static final String LEADING_ZERO_SUFFIX = " must not have leading zero bytes; zero is encoded as the empty string";

    /** chainId at index 0, then the body, then yParity, r and s, as in every typed envelope. */
    private static TypedEnvelopeSchema schema(Field... body) {
        return TypedEnvelopeSchema.of("Type-9", Stream.of(
                        Stream.of(TypedEnvelopeSchema.chainId()),
                        Arrays.stream(body),
                        Stream.of(TypedEnvelopeSchema.yParity(), TypedEnvelopeSchema.signatureR(),
                                TypedEnvelopeSchema.signatureS()))
                .flatMap(s -> s)
                .toArray(Field[]::new));
    }

    /** chainId 0x01 at index 0, then the body, then an unsigned signature: empty yParity, r and s. */
    private static RLPList envelope(byte[]... body) {
        return fields(Stream.of(
                        Stream.of(item(1)), Arrays.stream(body), Stream.of(item(), item(), item()))
                .flatMap(s -> s)
                .toArray(byte[][]::new));
    }

    /** Exactly these framed items, in order. */
    private static RLPList fields(byte[]... items) {
        return (RLPList) RLP.decode2(RLP.encodeList(items)).get(0);
    }

    private static byte[] item(int... bytes) {
        byte[] data = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            data[i] = (byte) bytes[i];
        }
        return RLP.encodeElement(data);
    }

    private static ListField<String> failingList(String message) {
        return TypedEnvelopeSchema.list(element -> {
            throw new IllegalStateException(message);
        });
    }

    private static TypedEnvelopeSchema.Field nonce() {
        return TypedEnvelopeSchema.scalar("Nonce is not valid", "Nonce");
    }

    private static TypedEnvelopeSchema.Field gasLimit() {
        return TypedEnvelopeSchema.scalar("Gas Limit is not valid", "Gas Limit");
    }

    // ---------------------------------------------------------------------------------------------
    // Field count and framing
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_wrongFieldCount_isRejected() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(item(1));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Type-9 transaction must have exactly 6 elements", e.getMessage());
    }

    @Test
    void validate_listWhereBytesExpected_isRejectedWithFieldIndex() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(item(1), EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 2 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_listWhereSignatureFieldExpected_isRejectedWithFieldIndex() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(item(1), item(1), item(), EMPTY_LIST, item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 3 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_byteStringWhereListExpected_isLeftToTheListCodec() {
        ListField<String> list = TypedEnvelopeSchema.list(element -> element instanceof RLPList ? "list" : "byte string");
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), list);

        String decoded = schema.validate(envelope(item(1), item(2, 3))).get(list);

        assertEquals("byte string", decoded);
    }

    @Test
    void validate_listWhereListExpected_reachesTheListCodec() {
        ListField<String> list = TypedEnvelopeSchema.list(element -> element instanceof RLPList ? "list" : "byte string");
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), list);

        String decoded = schema.validate(envelope(item(1), EMPTY_LIST)).get(list);

        assertEquals("list", decoded);
    }

    // ---------------------------------------------------------------------------------------------
    // Envelope order: every check of one field before the next field
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_earlierFieldFraming_beatsLaterListCodec() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), failingList("list codec ran"));
        RLPList txFields = envelope(EMPTY_LIST, EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_earlierListCodec_beatsLaterFieldFraming() {
        TypedEnvelopeSchema schema = schema(failingList("list codec ran"), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(EMPTY_LIST, EMPTY_LIST);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> schema.validate(txFields));

        assertEquals("list codec ran", e.getMessage());
    }

    @Test
    void validate_earlierListCodec_beatsLaterScalar() {
        TypedEnvelopeSchema schema = schema(failingList("list codec ran"), nonce());
        RLPList txFields = envelope(EMPTY_LIST, RLP.encodeElement(nonZeroBytes(33)));

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> schema.validate(txFields));

        assertEquals("list codec ran", e.getMessage());
    }

    @Test
    void validate_earlierScalar_beatsLaterListCodec() {
        TypedEnvelopeSchema schema = schema(nonce(), failingList("list codec ran"));
        RLPList txFields = envelope(item(0, 5), EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce" + LEADING_ZERO_SUFFIX, e.getMessage());
    }

    @Test
    void validate_listCodecsRunInEnvelopeOrder() {
        TypedEnvelopeSchema schema = schema(failingList("first list"), failingList("second list"));
        RLPList txFields = envelope(EMPTY_LIST, EMPTY_LIST);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> schema.validate(txFields));

        assertEquals("first list", e.getMessage());
    }

    @Test
    void validate_earlierCanonicalCheck_beatsLaterDataWordCheck() {
        TypedEnvelopeSchema schema = schema(nonce(), gasLimit());
        RLPList txFields = envelope(item(0, 5), RLP.encodeElement(nonZeroBytes(33)));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce" + LEADING_ZERO_SUFFIX, e.getMessage());
    }

    @Test
    void validate_earlierDataWordCheck_beatsLaterCanonicalCheck() {
        TypedEnvelopeSchema schema = schema(nonce(), gasLimit());
        RLPList txFields = envelope(RLP.encodeElement(nonZeroBytes(33)), item(0, 5));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce is not valid", e.getMessage());
    }

    @Test
    void validate_earlierScalar_beatsLaterFieldFraming() {
        TypedEnvelopeSchema schema = schema(nonce(), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(item(0, 5), EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce" + LEADING_ZERO_SUFFIX, e.getMessage());
    }

    @Test
    void validate_earlierFieldFraming_beatsLaterScalar() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), nonce());
        RLPList txFields = envelope(EMPTY_LIST, item(0, 5));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    // ---------------------------------------------------------------------------------------------
    // Address
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_addressOfWrongLength_isRejected() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.address(), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(RLP.encodeElement(new byte[19]), item(1));

        InvalidRskAddressException e = assertThrows(InvalidRskAddressException.class, () -> schema.validate(txFields));

        assertEquals("An RSK address must be 20 bytes long", e.getMessage());
    }

    @Test
    void validate_earlierAddress_beatsLaterFieldFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.address(), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(RLP.encodeElement(new byte[19]), EMPTY_LIST);

        InvalidRskAddressException e = assertThrows(InvalidRskAddressException.class, () -> schema.validate(txFields));

        assertEquals("An RSK address must be 20 bytes long", e.getMessage());
    }

    @Test
    void validate_earlierFieldFraming_beatsLaterAddress() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes(), TypedEnvelopeSchema.address());
        RLPList txFields = envelope(EMPTY_LIST, RLP.encodeElement(new byte[19]));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    /** A list with a 19-byte payload is 20 bytes once its header is counted, so only framing can reject it. */
    @Test
    void validate_addressFramedAsAListOfTwentyEncodedBytes_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.address());
        byte[] listOfNineteenBytePayload = new byte[20];
        listOfNineteenBytePayload[0] = (byte) 0xd3;
        Arrays.fill(listOfNineteenBytePayload, 1, 20, (byte) 1);
        RLPList txFields = envelope(listOfNineteenBytePayload);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_addressFramedAsAnEmptyList_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.address());
        RLPList txFields = envelope(EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_nonNullAddressOnEmpty_isRejected() {
        TypedEnvelopeSchema schema = schema(
                TypedEnvelopeSchema.nonNullAddress("Type-9 needs a destination"), TypedEnvelopeSchema.bytes());
        RLPList txFields = envelope(item(), EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Type-9 needs a destination", e.getMessage());
    }

    @Test
    void validate_nonNullAddressFramedAsAnEmptyList_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.nonNullAddress("Type-9 needs a destination"));
        RLPList txFields = envelope(EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_plainAddressOnEmpty_isAccepted() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.address(), TypedEnvelopeSchema.bytes());

        TypedEnvelopeSchema.ValidatedEnvelope validated = schema.validate(envelope(item(), item(1)));

        assertEquals(new UnsignedSignature((byte) 1), validated.signature());
    }

    // ---------------------------------------------------------------------------------------------
    // Scalars
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_scalarFramedAsAList_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(nonce());
        RLPList txFields = envelope(EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_rawScalarWiderThanDataWord_isRejected() {
        TypedEnvelopeSchema schema = schema(nonce());
        RLPList txFields = envelope(RLP.encodeElement(nonZeroBytes(33)));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce is not valid", e.getMessage());
    }

    @Test
    void validate_rawScalarOfExactlyDataWord_isAccepted() {
        TypedEnvelopeSchema schema = schema(nonce());

        TypedEnvelopeSchema.ValidatedEnvelope validated = schema.validate(envelope(RLP.encodeElement(nonZeroBytes(32))));

        assertEquals(new UnsignedSignature((byte) 1), validated.signature());
    }

    @Test
    void validate_rawScalarOfThirtyThreeBytesWithLeadingZero_failsDataWord() {
        TypedEnvelopeSchema schema = schema(nonce());
        byte[] leadingZero = nonZeroBytes(33);
        leadingZero[0] = 0;
        RLPList txFields = envelope(RLP.encodeElement(leadingZero));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce is not valid", e.getMessage());
    }

    @Test
    void validate_coinScalarWiderThanDataWord_isRejected() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.coinScalar("Value is not valid", "Value"));
        RLPList txFields = envelope(RLP.encodeElement(nonZeroBytes(33)));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Value is not valid", e.getMessage());
    }

    @Test
    void validate_leadingZeroCoinScalarOfThirtyThreeBytes_passesDataWordAndFailsCanonical() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.coinScalar("Value is not valid", "Value"));
        byte[] leadingZero = nonZeroBytes(33);
        leadingZero[0] = 0;
        RLPList txFields = envelope(RLP.encodeElement(leadingZero));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Value" + LEADING_ZERO_SUFFIX, e.getMessage());
    }

    @Test
    void validate_rawScalarWithLeadingZero_isRejectedAsNonCanonical() {
        TypedEnvelopeSchema schema = schema(nonce());
        RLPList txFields = envelope(item(0, 5));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Nonce" + LEADING_ZERO_SUFFIX, e.getMessage());
    }

    // ---------------------------------------------------------------------------------------------
    // chainId and the signature step
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_chainIdIsCheckedAtItsPosition_beforeLaterFields() {
        TypedEnvelopeSchema schema = schema(nonce());
        RLPList txFields = fields(item(), RLP.encodeElement(nonZeroBytes(33)), item(), item(), item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Typed transaction chainId must not be zero or absent", e.getMessage());
    }

    @Test
    void validate_chainIdIsChecked_beforeTheSignatureStep() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(item(1, 0), item(1), item(2), item(), item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Typed transaction chainId must be between 1 and 255, got: 256", e.getMessage());
    }

    @Test
    void validate_chainIdFramedAsAList_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(EMPTY_LIST, item(1), item(), item(), item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 0 must be encoded as an RLP byte string", e.getMessage());
    }

    /** The list's encoded bytes, c2 01 02, would read as chainId 12714242, so only framing first gives this error. */
    @Test
    void validate_chainIdFramedAsAListOfOutOfRangeBytes_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(RLP.encodeList(item(1), item(2)), item(1), item(), item(), item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 0 must be encoded as an RLP byte string", e.getMessage());
    }

    /** A list of 33 encoded bytes is too wide for a data word, so only framing first gives this error. */
    @Test
    void validate_scalarFramedAsAListWiderThanADataWord_isRejectedByFraming() {
        TypedEnvelopeSchema schema = schema(nonce());
        byte[][] thirtyTwoItems = new byte[32][];
        Arrays.fill(thirtyTwoItems, item(1));
        RLPList txFields = envelope(RLP.encodeList(thirtyTwoItems));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 1 must be encoded as an RLP byte string", e.getMessage());
    }

    @Test
    void validate_signatureFieldsAreChecked() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(item(1), item(1), item(2), item(), item());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Typed transaction yParity must be 0 or 1, got: 2", e.getMessage());
    }

    @Test
    void validate_signatureFieldFraming_beatsTheSignatureStep() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.bytes());
        RLPList txFields = fields(item(1), item(1), item(2), item(), EMPTY_LIST);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> schema.validate(txFields));

        assertEquals("Transaction field at index 4 must be encoded as an RLP byte string", e.getMessage());
    }

    /** The signature step is the final step, even when a field is declared after the signature fields. */
    @Test
    void validate_signatureStepRunsAfterEveryField() {
        TypedEnvelopeSchema schema = TypedEnvelopeSchema.of("Type-9",
                TypedEnvelopeSchema.chainId(), TypedEnvelopeSchema.yParity(),
                TypedEnvelopeSchema.signatureR(), TypedEnvelopeSchema.signatureS(), failingList("list codec ran"));
        RLPList txFields = fields(item(1), item(2), item(), item(), EMPTY_LIST);

        IllegalStateException e = assertThrows(IllegalStateException.class, () -> schema.validate(txFields));

        assertEquals("list codec ran", e.getMessage());
    }

    @Test
    void validate_returnsTheSignatureStateOfTheDeclaredFields() {
        TypedEnvelopeSchema schema = TypedEnvelopeSchema.of("Type-9",
                TypedEnvelopeSchema.signatureS(), TypedEnvelopeSchema.signatureR(),
                TypedEnvelopeSchema.yParity(), TypedEnvelopeSchema.chainId());

        TypedEnvelopeSchema.ValidatedEnvelope validated = schema.validate(fields(item(), item(), item(), item(0x21)));

        assertEquals(new UnsignedSignature((byte) 0x21), validated.signature());
    }

    // ---------------------------------------------------------------------------------------------
    // Results and declaration
    // ---------------------------------------------------------------------------------------------

    @Test
    void validate_returnsWhatEachListCodecReturned() {
        ListField<String> first = TypedEnvelopeSchema.list(element -> "first");
        ListField<String> second = TypedEnvelopeSchema.list(element -> "second");
        TypedEnvelopeSchema schema = schema(first, second);

        TypedEnvelopeSchema.ValidatedEnvelope validated = schema.validate(envelope(EMPTY_LIST, EMPTY_LIST));

        assertEquals("first", validated.get(first));
        assertEquals("second", validated.get(second));
    }

    @Test
    void get_listFieldNotDeclaredInTheSchema_isRejected() {
        TypedEnvelopeSchema schema = schema(TypedEnvelopeSchema.list(element -> "declared"));
        TypedEnvelopeSchema.ValidatedEnvelope validated = schema.validate(envelope(EMPTY_LIST));
        ListField<String> undeclared = TypedEnvelopeSchema.list(element -> "undeclared");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> validated.get(undeclared));

        assertEquals("List field is not declared in this schema", e.getMessage());
    }

    @Test
    void of_withoutASignatureField_isRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TypedEnvelopeSchema.of("Type-9", TypedEnvelopeSchema.chainId(),
                        TypedEnvelopeSchema.yParity(), TypedEnvelopeSchema.signatureR()));

        assertEquals("A typed envelope schema must declare exactly one SIGNATURE_S field, got 0", e.getMessage());
    }

    @Test
    void of_withADuplicateSignatureField_isRejected() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> schema(TypedEnvelopeSchema.chainId()));

        assertEquals("A typed envelope schema must declare exactly one CHAIN_ID field, got 2", e.getMessage());
    }

    private static byte[] nonZeroBytes(int length) {
        byte[] data = new byte[length];
        Arrays.fill(data, (byte) 1);
        return data;
    }
}
