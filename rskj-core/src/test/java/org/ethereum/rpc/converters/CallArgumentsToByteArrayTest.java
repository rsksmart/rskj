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

package org.ethereum.rpc.converters;

import co.rsk.config.TestSystemProperties;
import co.rsk.util.HexUtils;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.util.ByteUtil;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

/**
 * Created by martin.medina on 3/7/17.
 */
class CallArgumentsToByteArrayTest {

    private static final long CALL_GAS_CAP = 10_000_000L;
    private static final String CALL_GAS_CAP_AS_8_BYTES = "0000000000989680";

    private TestSystemProperties config = new TestSystemProperties();

    @Test
    void getGasPriceWhenValueIsNull() throws Exception {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {0}, byteArrayArgs.getGasPrice());
    }

    @Test
    void getGasPriceWhenValueIsEmpty() throws Exception {
        CallArguments args = new CallArguments();
        args.setGasPrice("");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {0}, byteArrayArgs.getGasPrice());
    }

    @Test
    void getGasLimitWhenValueIsNull() throws Exception {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        String maxGasLimit = "0x5AF3107A4000";
        byte[] expectedGasLimit = HexUtils.stringHexToByteArray(maxGasLimit);
        Assertions.assertArrayEquals(expectedGasLimit, byteArrayArgs.getGasLimit());
    }

    @Test
    void getGasLimitWhenValueIsEmpty() throws Exception {
        CallArguments args = new CallArguments();
        args.setGas("");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        String maxGasLimit = "0x5AF3107A4000";
        byte[] expectedGasLimit = HexUtils.stringHexToByteArray(maxGasLimit);
        Assertions.assertArrayEquals(expectedGasLimit, byteArrayArgs.getGasLimit());
    }

    @Test
    void getToAddressWhenValueIsNull() throws Exception {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertNull(byteArrayArgs.getToAddress());
    }

    @Test
    void getValueWhenValueIsNull() throws Exception {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {0}, byteArrayArgs.getValue());
    }

    @Test
    void getValueWhenValueIsEmpty() throws Exception {
        CallArguments args = new CallArguments();
        args.setValue("");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {0}, byteArrayArgs.getValue());
    }

    @Test
    void getDataWhenValueIsNull() throws Exception {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertNull(byteArrayArgs.getData());
    }

    @Test
    void getDataWhenValueIsEmpty() throws Exception {
        CallArguments args = new CallArguments();
        args.setData("");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertNull(byteArrayArgs.getData());
    }

    @Test
    void gasLimitForGasExceedingGasCap() {
        long hugeAmountOfGas = 900000000000000L;
        long callGasCap = config.getCallGasCap();

        CallArguments callArguments = new CallArguments();
        callArguments.setGas(HexUtils.toQuantityJsonHex(hugeAmountOfGas));

        Assertions.assertEquals(hugeAmountOfGas, Long.decode(callArguments.getGas()).longValue());

        CallArgumentsToByteArray callArgumentsToByteArray = new CallArgumentsToByteArray(callArguments);

        Assertions.assertEquals(hugeAmountOfGas, ByteUtil.byteArrayToLong(callArgumentsToByteArray.getGasLimit()));
        Assertions.assertEquals(callGasCap, ByteUtil.byteArrayToLong(callArgumentsToByteArray.gasLimitForCall(callGasCap)));
    }

    @Test
    void gasLimitForGasBelowGasCap() {
        CallArguments callArguments = new CallArguments();
        callArguments.setGas(HexUtils.toQuantityJsonHex(1));

        CallArgumentsToByteArray callArgumentsToByteArray = new CallArgumentsToByteArray(callArguments);

        Assertions.assertEquals(1, ByteUtil.byteArrayToLong(
                callArgumentsToByteArray.gasLimitForCall(config.getCallGasCap())));
    }

    private static Stream<Arguments> gasAboveTheCallGasCap() {
        return Stream.of(
                Arguments.of("0x989681"),               // cap + 1
                Arguments.of("0x7fffffffffffffff"),     // 2^63 - 1
                Arguments.of("0x8000000000000000"),     // 2^63
                Arguments.of("0xffffffffffffffff"),     // 2^64 - 1
                Arguments.of("0x010000000000000000"),   // 2^64, nine bytes
                Arguments.of("0x" + "ff".repeat(32)),   // 2^256 - 1
                Arguments.of("-9223372036854775808")    // decimal, two's complement 0x8000000000000000
        );
    }

    @ParameterizedTest
    @MethodSource("gasAboveTheCallGasCap")
    void gasLimitForCall_gasAboveTheCap_returnsTheCap(String gas) {
        CallArguments callArguments = new CallArguments();
        callArguments.setGas(gas);

        byte[] gasLimit = new CallArgumentsToByteArray(callArguments).gasLimitForCall(CALL_GAS_CAP);

        Assertions.assertArrayEquals(Hex.decode(CALL_GAS_CAP_AS_8_BYTES), gasLimit);
    }

    private static Stream<Arguments> gasAtOrBelowTheCallGasCap() {
        return Stream.of(
                Arguments.of("0x989680", "989680"),                         // the cap itself
                Arguments.of("0x000000000000000001", "000000000000000001")  // 1, zero-padded to nine bytes
        );
    }

    @ParameterizedTest
    @MethodSource("gasAtOrBelowTheCallGasCap")
    void gasLimitForCall_gasAtOrBelowTheCap_isReturnedUnchanged(String gas, String expectedBytes) {
        CallArguments callArguments = new CallArguments();
        callArguments.setGas(gas);

        byte[] gasLimit = new CallArgumentsToByteArray(callArguments).gasLimitForCall(CALL_GAS_CAP);

        Assertions.assertArrayEquals(Hex.decode(expectedBytes), gasLimit);
    }

    private static Stream<Arguments> gasWithTheCapDisabled() {
        return Stream.of(
                Arguments.of("0xffffffffffffffff", "ffffffffffffffff"),
                Arguments.of("0x010000000000000000", "010000000000000000")
        );
    }

    @ParameterizedTest
    @MethodSource("gasWithTheCapDisabled")
    void gasLimitForCall_capDisabled_returnsTheGasUnchanged(String gas, String expectedBytes) {
        CallArguments callArguments = new CallArguments();
        callArguments.setGas(gas);

        byte[] gasLimit = new CallArgumentsToByteArray(callArguments).gasLimitForCall(0);

        Assertions.assertArrayEquals(Hex.decode(expectedBytes), gasLimit);
    }

    @Test
    void getGasPrice_whenMaxFeeHasHighBitSet_returnsUnsignedEncoding() {
        CallArguments args = new CallArguments();
        args.setMaxFeePerGas("0xff");
        args.setMaxPriorityFeePerGas("0x80"); // 128 — high bit set; valid tip <= fee cap

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {(byte) 0x80}, byteArrayArgs.getGasPrice(),
                "effective gas price must be encoded as unsigned bytes; no 0x00 sign byte prefix");
    }

    @Test
    void getGasPrice_whenPriorityIsLowerAndHasHighBitSet_returnsUnsignedEncoding() {
        CallArguments args = new CallArguments();
        args.setMaxFeePerGas("0xff");
        args.setMaxPriorityFeePerGas("0x81");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {(byte) 0x81}, byteArrayArgs.getGasPrice(),
                "priority fee selected and must be unsigned");
    }

    @Test
    void getGasPrice_whenOnlyMaxFeeIsSet_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setMaxFeePerGas("0x64");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("maxFeePerGas requires maxPriorityFeePerGas", ex.getMessage());
    }

    @Test
    void getGasPrice_whenOnlyMaxPriorityFeeIsSet_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setMaxPriorityFeePerGas("0x64");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("maxPriorityFeePerGas requires maxFeePerGas", ex.getMessage());
    }

    @Test
    void getGasPrice_whenMaxPriorityFeeSetAndMaxFeeEmpty_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setMaxPriorityFeePerGas("0x64");
        args.setMaxFeePerGas("");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("maxPriorityFeePerGas requires maxFeePerGas", ex.getMessage());
    }

    @Test
    void getGasPrice_whenMaxPriorityFeeExceedsMaxFee_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setMaxFeePerGas("0x1");
        args.setMaxPriorityFeePerGas("0x64");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals(
                "maxPriorityFeePerGas (100) must not exceed maxFeePerGas (1)",
                ex.getMessage());
    }

    @Test
    void getGasPrice_whenMaxPriorityFeeEqualsMaxFee_usesPriorityFee() {
        CallArguments args = new CallArguments();
        args.setMaxFeePerGas("0x64");
        args.setMaxPriorityFeePerGas("0x64");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertArrayEquals(new byte[] {0x64}, byteArrayArgs.getGasPrice());
    }

    @Test
    void getGasPrice_whenGasPriceAndMaxPriorityFeeBothSet_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setGasPrice("0x7");
        args.setMaxPriorityFeePerGas("0x64");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals(
                "both gasPrice and (maxFeePerGas or maxPriorityFeePerGas) specified",
                ex.getMessage());
    }

    @Test
    void getGasPrice_whenGasPriceAndBothMaxFeesSet_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setGasPrice("0x7");
        args.setMaxFeePerGas("0xff");
        args.setMaxPriorityFeePerGas("0xff");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals(
                "both gasPrice and (maxFeePerGas or maxPriorityFeePerGas) specified",
                ex.getMessage());
    }

    @Test
    void getGasPrice_whenGasPriceAndMaxFeeSet_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setGasPrice("0x7");
        args.setMaxFeePerGas("0x1");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getGasPrice);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals(
                "both gasPrice and (maxFeePerGas or maxPriorityFeePerGas) specified",
                ex.getMessage());
    }

    @Test
    void getAuthorizationListWhenValueIsNull_returnsEmptyList() {
        CallArguments args = new CallArguments();

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertTrue(byteArrayArgs.getAuthorizationList().isEmpty());
    }

    @Test
    void getAuthorizationListWhenValueIsEmpty_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setAuthorizationList(List.of());

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getAuthorizationList);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Set-code transaction authorization_list must not be empty", ex.getMessage());
    }

    @Test
    void getAuthorizationListWhenNonceIsTwoPow64_rejectsRequest() {
        CallArguments.AuthorizationListEntry entry = Rskip545TestSupport.defaultType4AuthorizationEntry();
        entry.setNonce("0x10000000000000000");
        CallArguments args = new CallArguments();
        args.setAuthorizationList(List.of(entry));

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getAuthorizationList);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Authorization nonce must be less than 2^64 at index 0", ex.getMessage());
    }

    @Test
    void getAuthorizationListWhenSignatureIsNotHex_rejectsRequest() {
        CallArguments.AuthorizationListEntry entry = Rskip545TestSupport.defaultType4AuthorizationEntry();
        entry.setR("0xzz");
        CallArguments args = new CallArguments();
        args.setAuthorizationList(List.of(entry));

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getAuthorizationList);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Authorization list entry r must be hex at index 0", ex.getMessage());
    }

    @Test
    void getAccessListBytesWhenAddressIsNotHex_rejectsRequest() {
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress("0xzz" + "00".repeat(19));
        entry.setStorageKeys(List.of());
        CallArguments args = new CallArguments();
        args.setAccessList(List.of(entry));

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                byteArrayArgs::getAccessListBytes);
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Access list entry address must be a 20-byte hex value at index 0", ex.getMessage());
    }

    @Test
    void getAuthorizationListParsesEntriesIntoSetCodeAuthorizations() {
        CallArguments.AuthorizationListEntry entry = Rskip545TestSupport.defaultType4AuthorizationEntry();
        CallArguments args = new CallArguments();
        args.setAuthorizationList(List.of(entry));

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        List<SetCodeAuthorization> authorizations = byteArrayArgs.getAuthorizationList();
        Assertions.assertEquals(1, authorizations.size());
        Assertions.assertEquals(entry.getAddress(), authorizations.get(0).getAddress().toJsonString());
    }

    @ParameterizedTest(name = "chainId=\"{0}\", node={1} -> {2}")
    @MethodSource("chainIdDefaultingCases")
    void getChainIdWhenValueIsAbsentOrAccepted_returnsExpected(String chainId, byte nodeChainId, byte expected) {
        CallArguments args = new CallArguments();
        if (chainId != null) {
            args.setChainId(chainId);
        }

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertEquals(expected, byteArrayArgs.getChainId(TransactionType.LEGACY, nodeChainId));
    }

    private static Stream<Arguments> chainIdDefaultingCases() {
        return Stream.of(
                Arguments.of(null, (byte) 33, (byte) 33),
                Arguments.of("", (byte) 33, (byte) 33),
                Arguments.of("0x21", (byte) 33, (byte) 33)
        );
    }

    @ParameterizedTest(name = "{0} chainId=\"{1}\", node=33")
    @MethodSource("foreignChainIdCases")
    void getChainIdWhenValueIsNotTheNodeChainId_rejectsRequest(TransactionType type, String chainId) {
        CallArguments args = new CallArguments();
        args.setChainId(chainId);

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> byteArrayArgs.getChainId(type, (byte) 33));
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Invalid chainId: " + chainId + ", the node's chain id is 33", ex.getMessage());
    }

    private static Stream<Arguments> foreignChainIdCases() {
        return Stream.of(
                Arguments.of(TransactionType.LEGACY, "0x22"),
                Arguments.of(TransactionType.TYPE_1, "0x22"),
                Arguments.of(TransactionType.TYPE_2, "0x22"),
                Arguments.of(TransactionType.TYPE_4, "0x22"),
                Arguments.of(TransactionType.TYPE_4, "0x1")
        );
    }

    @ParameterizedTest(name = "{0} chainId=\"0x21\", node=33")
    @MethodSource("nodeChainIdCases")
    void getChainIdWhenValueIsTheNodeChainId_returnsIt(TransactionType type) {
        CallArguments args = new CallArguments();
        args.setChainId("0x21");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertEquals((byte) 33, byteArrayArgs.getChainId(type, (byte) 33));
    }

    private static Stream<Arguments> nodeChainIdCases() {
        return Stream.of(
                Arguments.of(TransactionType.LEGACY),
                Arguments.of(TransactionType.TYPE_1),
                Arguments.of(TransactionType.TYPE_2),
                Arguments.of(TransactionType.TYPE_4)
        );
    }

    @Test
    void getChainIdWhenValueIsInvalid_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setChainId("0x1234");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> byteArrayArgs.getChainId(TransactionType.LEGACY, (byte) 1));
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Invalid chainId: 0x1234", ex.getMessage());
    }

    @Test
    void getChainIdWhenValueIsExplicitZeroForTypedTransaction_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setChainId("0x0");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(RskJsonRpcRequestException.class,
                () -> byteArrayArgs.getChainId(TransactionType.TYPE_2, (byte) 33));
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Typed transaction chainId must be between 1 and 255, got: 0", ex.getMessage());
    }

    @Test
    void getChainIdWhenValueIsNegativeForTypedTransaction_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setChainId("-56");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(RskJsonRpcRequestException.class,
                () -> byteArrayArgs.getChainId(TransactionType.TYPE_2, (byte) 33));
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Typed transaction chainId must be between 1 and 255, got: -56", ex.getMessage());
    }

    @Test
    void getChainIdWhenValueIsNegativeForLegacyTransaction_rejectsRequest() {
        CallArguments args = new CallArguments();
        args.setChainId("-56");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        // -56 still reads as the byte 0xc8, which is not the node's chain id.
        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> byteArrayArgs.getChainId(TransactionType.LEGACY, (byte) 33));
        Assertions.assertEquals(-32602, ex.getCode());
        Assertions.assertEquals("Invalid chainId: -56, the node's chain id is 33", ex.getMessage());
    }

    @Test
    void getChainIdWhenValueIsNegativeForLegacyTransaction_keepsItsByteReading() {
        CallArguments args = new CallArguments();
        args.setChainId("-56");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        Assertions.assertEquals((byte) 0xc8, byteArrayArgs.getChainId(TransactionType.LEGACY, (byte) 0xc8));
    }

    @Test
    void getChainIdWhenValueIsExplicitZeroForLegacyTransaction_returnsZero() {
        CallArguments args = new CallArguments();
        args.setChainId("0x0");

        CallArgumentsToByteArray byteArrayArgs = new CallArgumentsToByteArray(args);

        // An unprotected legacy transaction carries chain id 0, and the node accepts it.
        Assertions.assertEquals((byte) 0, byteArrayArgs.getChainId(TransactionType.LEGACY, (byte) 33));
    }

    @Test
    void resolveType_noAttributesPresent_returnsLegacy() {
        CallArguments args = new CallArguments();

        Assertions.assertEquals(TransactionType.LEGACY, new CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void resolveType_typeFieldAlone_isIgnored() {
        CallArguments args = new CallArguments();
        args.setType("0x2");
        Assertions.assertEquals(TransactionType.LEGACY, new CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void resolveType_accessListPresentButEmpty_returnsType1() {
        CallArguments args = new CallArguments();
        args.setAccessList(List.of());
        Assertions.assertEquals(TransactionType.TYPE_1, new CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void resolveType_accessListNonEmpty_returnsType1() {
        CallArguments args = new CallArguments();
        args.setAccessList(List.of(new CallArguments.AccessListEntry()));

        Assertions.assertEquals(TransactionType.TYPE_1, new CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void resolveType_feeCapsPresent_returnsType2_evenWithAccessListAlsoPresent() {
        CallArguments args = new CallArguments();
        args.setMaxPriorityFeePerGas("0x1");
        args.setMaxFeePerGas("0x2");
        args.setAccessList(List.of());

        Assertions.assertEquals(TransactionType.TYPE_2, new CallArgumentsToByteArray(args).resolveType());
    }

    @Test
    void resolveType_authorizationListPresentButEmpty_returnsType4_evenWithEverythingElsePresent() {
        CallArguments args = new CallArguments();
        args.setMaxPriorityFeePerGas("0x1");
        args.setMaxFeePerGas("0x2");
        args.setAccessList(List.of());
        args.setAuthorizationList(List.of());

        Assertions.assertEquals(TransactionType.TYPE_4, new CallArgumentsToByteArray(args).resolveType());
    }
}
