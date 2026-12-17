/*
 * This file is part of RskJ
 * Copyright (C) 2025 RSK Labs Ltd.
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
package org.ethereum.rpc.parameters;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class CallArgumentsParamTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private static final String FROM = "0x7986b3df570230288501eea3d890bd66948c9b79";
    private static final String TO = "0xe7b8e91401bf4d1669f54dc5f98109d7efbc4eea";
    private static final String GAS = "0x76c0";
    private static final String GAS_PRICE = "0x9184e72a000";
    private static final String VALUE = "0x9184e72a";
    private static final String DATA = "0xd46e8dd67c5d32be8d46e8dd67c5d32be8058bb8eb970870f072445675058bb8eb970870f072445675";
    private static final String NONCE = "0x1";
    private static final String CHAIN_ID = "0x539";
    private static final String NULL = "null";

    @Test
    void testValidCallArgumentsParam() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"to\" : \"" + TO + "\"," +
                "            \"gas\": \"" + GAS + "\"," +
                "            \"gasPrice\":\"" + GAS_PRICE + "\"," +
                "            \"value\":\"" + VALUE + "\"," +
                "            \"data\": \"" + DATA + "\", " +
                "            \"nonce\": \"" + NONCE + "\", " +
                "            \"chainId\": \"" + CHAIN_ID + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam);

        assertEquals(FROM, callArgumentsParam.getFrom().getAddress().toJsonString());
        assertEquals(TO, callArgumentsParam.getTo().getAddress().toJsonString());
        assertEquals(GAS, callArgumentsParam.getGas().getHexNumber());
        assertEquals(GAS_PRICE, callArgumentsParam.getGasPrice().getHexNumber());
        assertEquals(VALUE, callArgumentsParam.getValue().getHexNumber());
        assertEquals(DATA, callArgumentsParam.getData().getAsHexString());
        assertEquals(NONCE, callArgumentsParam.getNonce().getHexNumber());
        assertEquals(CHAIN_ID, callArgumentsParam.getChainId().getHexNumber());
    }

    @Test
    void testInvalidFromInCallArgumentsParam() throws JsonProcessingException {
        String from = "0x7986b3df570230288501eea3d890bd66948c9b7s";

        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + from + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidToInCallArgumentsParam() throws JsonProcessingException {
        String to = "0xe7b8e91401bf4d1669f54dc5f98109d7efbc4esw";

        String callArgumentsInput = "{\n" +
                "            \"to\": \"" + to + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidGasInCallArgumentsParam() throws JsonProcessingException {
        String gas = "0x76cz";

        String callArgumentsInput = "{\n" +
                "            \"gas\": \"" + gas + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidGasPriceInCallArgumentsParam() throws JsonProcessingException {
        String gasPrice = "0x9184e72a0zq";

        String callArgumentsInput = "{\n" +
                "            \"gasPrice\": \"" + gasPrice + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidValueInCallArgumentsParam() throws JsonProcessingException {
        String value = "0x9184e7tq";

        String callArgumentsInput = "{\n" +
                "            \"value\": \"" + value + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidDataInCallArgumentsParam() throws JsonProcessingException {
        String data = "0xd46e8dd67c5d32be8d46e8dd67c5d32be8058bb8eb970870f072445675058bb8eb970870f0724456pl";

        String callArgumentsInput = "{\n" +
                "            \"data\": \"" + data + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidNonceInCallArgumentsParam() throws JsonProcessingException {
        String nonce = "0xj";

        String callArgumentsInput = "{\n" +
                "            \"nonce\": \"" + nonce + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testInvalidChainIdInCallArgumentsParam() throws JsonProcessingException {
        String chainId = "0xb2r";

        String callArgumentsInput = "{\n" +
                "            \"chainId\": \"" + chainId + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);

        assertThrows(RskJsonRpcRequestException.class, () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
    }

    @Test
    void testToCallArgumentsWithData() {
        CallArgumentsParam callArgumentsParam = new CallArgumentsParam(
                new HexAddressParam(FROM),
                new HexAddressParam(TO),
                new HexNumberParam(GAS),
                new HexNumberParam(GAS_PRICE),
                null,
                null,
                null,
                new HexNumberParam(NONCE),
                new HexNumberParam(CHAIN_ID),
                new HexNumberParam(VALUE),
                new HexDataParam(DATA),
                null,
                null,
                null,
                null,
                null
        );

        CallArguments callArguments = callArgumentsParam.toCallArguments();

        assertEquals(FROM, callArguments.getFrom());
        assertEquals(TO, callArguments.getTo());
        assertEquals(GAS, callArguments.getGas());
        assertEquals(GAS_PRICE, callArguments.getGasPrice());
        assertNull(callArguments.getMaxPriorityFeePerGas());
        assertNull(callArguments.getMaxFeePerGas());
        assertEquals(NONCE, callArguments.getNonce());
        assertEquals(CHAIN_ID, callArguments.getChainId());
        assertEquals(VALUE, callArguments.getValue());
        assertEquals(DATA, callArguments.getData());
        assertEquals(DATA, callArguments.getInput());
    }

    @Test
    void testToCallArgumentsWithInput() {
        CallArgumentsParam callArgumentsParam = new CallArgumentsParam(
                new HexAddressParam(FROM),
                new HexAddressParam(TO),
                new HexNumberParam(GAS),
                new HexNumberParam(GAS_PRICE),
                null,
                null,
                null,
                new HexNumberParam(NONCE),
                new HexNumberParam(CHAIN_ID),
                new HexNumberParam(VALUE),
                null,
                new HexDataParam(DATA),
                null,
                null,
                null,
                null
        );

        CallArguments callArguments = callArgumentsParam.toCallArguments();

        assertEquals(FROM, callArguments.getFrom());
        assertEquals(TO, callArguments.getTo());
        assertEquals(GAS, callArguments.getGas());
        assertEquals(GAS_PRICE, callArguments.getGasPrice());
        assertNull(callArguments.getMaxPriorityFeePerGas());
        assertNull(callArguments.getMaxFeePerGas());
        assertEquals(NONCE, callArguments.getNonce());
        assertEquals(CHAIN_ID, callArguments.getChainId());
        assertEquals(VALUE, callArguments.getValue());
        assertEquals(DATA, callArguments.getData());
        assertEquals(DATA, callArguments.getInput());
    }

    @Test
    void testNullCallArgumentsParams() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": " + NULL + ", " +
                "            \"to\" : " + NULL + ", " +
                "            \"gas\": " + NULL + ", " +
                "            \"gasPrice\": " + NULL + ", " +
                "            \"value\": " + NULL + ", " +
                "            \"data\": " + NULL + ", " +
                "            \"nonce\": " + NULL + ", " +
                "            \"chainId\": " + NULL + ", " +
                "            \"type\": " + NULL + ", " +
                "            \"rskSubtype\": " + NULL + "}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam);

        assertNull(callArgumentsParam.getFrom());
        assertNull(callArgumentsParam.getTo());
        assertNull(callArgumentsParam.getGas());
        assertNull(callArgumentsParam.getGasPrice());
        assertNull(callArgumentsParam.getMaxPriorityFeePerGas());
        assertNull(callArgumentsParam.getMaxFeePerGas());
        assertNull(callArgumentsParam.getValue());
        assertNull(callArgumentsParam.getData());
        assertNull(callArgumentsParam.getNonce());
        assertNull(callArgumentsParam.getChainId());
        assertNull(callArgumentsParam.getType());
        assertNull(callArgumentsParam.getRskSubtype());
    }

    @Test
    void testNoCallArgumentsParams() throws JsonProcessingException {
        String callArgumentsInput = "{ }";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam);

        assertNull(callArgumentsParam.getFrom());
        assertNull(callArgumentsParam.getTo());
        assertNull(callArgumentsParam.getGas());
        assertNull(callArgumentsParam.getGasPrice());
        assertNull(callArgumentsParam.getMaxPriorityFeePerGas());
        assertNull(callArgumentsParam.getMaxFeePerGas());
        assertNull(callArgumentsParam.getValue());
        assertNull(callArgumentsParam.getData());
        assertNull(callArgumentsParam.getNonce());
        assertNull(callArgumentsParam.getChainId());
        assertNull(callArgumentsParam.getType());
        assertNull(callArgumentsParam.getRskSubtype());
    }

    @Test
    void testToStringWithNoArgsParams() throws JsonProcessingException {
        String callArgumentsInput = "{ }";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        String result = callArgumentsParam.toString();

        String expected = "CallArguments{from='null', to='null', gas='null', gasLimit='null', gasPrice='null', maxPriorityFeePerGas='null', maxFeePerGas='null', value='null', data='null', nonce='null', chainId='null', type='null', rskSubtype='null'}";
        assertEquals(expected, result);
    }

    @Test
    void testToStringIncludesFields() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"to\" : \"" + TO + "\"," +
                "            \"gas\": \"" + GAS + "\"," +
                "            \"gasPrice\":\"" + GAS_PRICE + "\"," +
                "            \"nonce\": \"" + NONCE + "\", " +
                "            \"chainId\": \"" + CHAIN_ID + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        String result = callArgumentsParam.toString();

        String expected = "CallArguments{from='7986b3df570230288501eea3d890bd66948c9b79', to='e7b8e91401bf4d1669f54dc5f98109d7efbc4eea', gas='0x76c0', gasLimit='null', gasPrice='0x9184e72a000', maxPriorityFeePerGas='null', maxFeePerGas='null', value='null', data='null', nonce='0x1', chainId='0x539', type='null', rskSubtype='null'}";
        assertEquals(expected, result);
    }

    @Test
    void testMaxPriorityFeePerGasAndMaxFeePerGasAreDeserialized() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"to\" : \"" + TO + "\"," +
                "            \"maxPriorityFeePerGas\": \"0xa\"," +
                "            \"maxFeePerGas\": \"0x64\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam.getMaxPriorityFeePerGas());
        assertEquals("0xa", callArgumentsParam.getMaxPriorityFeePerGas().getHexNumber());
        assertNotNull(callArgumentsParam.getMaxFeePerGas());
        assertEquals("0x64", callArgumentsParam.getMaxFeePerGas().getHexNumber());

        CallArguments callArguments = callArgumentsParam.toCallArguments();
        assertEquals("0xa", callArguments.getMaxPriorityFeePerGas());
        assertEquals("0x64", callArguments.getMaxFeePerGas());
    }

    @Test
    void testTypeIsDeserialized() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"to\" : \"" + TO + "\"," +
                "            \"type\": \"0x1\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam.getType());
        assertEquals("0x1", callArgumentsParam.getType().getHexNumber());

        CallArguments callArguments = callArgumentsParam.toCallArguments();
        assertEquals("0x1", callArguments.getType());
    }

    @Test
    void testRskSubtypeIsDeserialized() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"to\" : \"" + TO + "\"," +
                "            \"type\": \"0x2\"," +
                "            \"rskSubtype\": \"0x3\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(callArgumentsParam.getType());
        assertEquals("0x2", callArgumentsParam.getType().getHexNumber());
        assertNotNull(callArgumentsParam.getRskSubtype());
        assertEquals("0x3", callArgumentsParam.getRskSubtype().getHexNumber());

        CallArguments callArguments = callArgumentsParam.toCallArguments();
        assertEquals("0x2", callArguments.getType());
        assertEquals("0x3", callArguments.getRskSubtype());
    }

    @Test
    void testTypeAndRskSubtypeAreNullWhenOmitted() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNull(callArgumentsParam.getType());
        assertNull(callArgumentsParam.getRskSubtype());

        CallArguments callArguments = callArgumentsParam.toCallArguments();
        assertNull(callArguments.getType());
        assertNull(callArguments.getRskSubtype());
    }

    @Test
    void testNullTypeAndRskSubtypeAreHandled() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"type\": " + NULL + "," +
                "            \"rskSubtype\": " + NULL + "}";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam callArgumentsParam = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNull(callArgumentsParam.getType());
        assertNull(callArgumentsParam.getRskSubtype());
    }

    @Test
    void testAccessListIsDeserialized() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"accessList\": [{" +
                "              \"address\": \"0x" + "aa".repeat(20) + "\"," +
                "              \"storageKeys\": [\"0x" + "bb".repeat(32) + "\"]" +
                "            }]" +
                "          }";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam param = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(param.getAccessList());
        assertEquals(1, param.getAccessList().size());
        assertEquals("0x" + "aa".repeat(20), param.getAccessList().get(0).getAddress());
        assertEquals(1, param.getAccessList().get(0).getStorageKeys().size());

        CallArguments args = param.toCallArguments();
        assertEquals(param.getAccessList(), args.getAccessList());
    }

    @Test
    void testAuthorizationListIsDeserialized() throws JsonProcessingException {
        String callArgumentsInput = "{\n" +
                "            \"from\": \"" + FROM + "\"," +
                "            \"type\": \"0x4\"," +
                "            \"authorizationList\": [{" +
                "              \"chainId\": \"0x21\"," +
                "              \"address\": \"0x0000000000000000000000000000000000000003\"," +
                "              \"nonce\": \"0x0\"," +
                "              \"yParity\": \"0x0\"," +
                "              \"r\": \"0x01\"," +
                "              \"s\": \"0x01\"" +
                "            }]" +
                "          }";

        JsonNode jsonNode = objectMapper.readTree(callArgumentsInput);
        CallArgumentsParam param = objectMapper.convertValue(jsonNode, CallArgumentsParam.class);

        assertNotNull(param.getAuthorizationList());
        assertEquals(1, param.getAuthorizationList().size());
        assertEquals("0x21", param.getAuthorizationList().get(0).getChainId());
        assertEquals("0x0000000000000000000000000000000000000003",
                param.getAuthorizationList().get(0).getAddress());

        CallArguments args = param.toCallArguments();
        assertEquals(param.getAuthorizationList(), args.getAuthorizationList());
    }

    @ParameterizedTest(name = "accessList {0}")
    @ValueSource(strings = {"\"0x00\"", "{}", "1", "true"})
    void testNonArrayAccessListIsInvalidParams(String value) throws JsonProcessingException {
        assertInvalidParams("{\"accessList\": " + value + "}", "accessList must be an array");
    }

    @ParameterizedTest(name = "authorizationList {0}")
    @ValueSource(strings = {"\"0x00\"", "{}", "1", "true"})
    void testNonArrayAuthorizationListIsInvalidParams(String value) throws JsonProcessingException {
        assertInvalidParams("{\"authorizationList\": " + value + "}", "authorizationList must be an array");
    }

    @ParameterizedTest(name = "storageKeys {0}")
    @ValueSource(strings = {"\"0x0000000000000000000000000000000000000000000000000000000000000007\"", "{}", "1", "true"})
    void testNonArrayStorageKeysIsInvalidParams(String value) throws JsonProcessingException {
        assertInvalidParams("{\"accessList\": [{\"address\": \"0x" + "aa".repeat(20) + "\", \"storageKeys\": " + value + "}]}",
                "Access list entry storageKeys must be an array at index 0");
    }

    @Test
    void testNonArrayStorageKeysInSecondEntryNamesItsIndex() throws JsonProcessingException {
        String address = "\"address\": \"0x" + "aa".repeat(20) + "\"";
        assertInvalidParams("{\"accessList\": [{" + address + ", \"storageKeys\": []}, {" + address + ", \"storageKeys\": \"0x00\"}]}",
                "Access list entry storageKeys must be an array at index 1");
    }

    @ParameterizedTest(name = "accessList entry {0}")
    @ValueSource(strings = {"[\"0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\", [\"0x0000000000000000000000000000000000000000000000000000000000000007\"]]",
            "\"0x00\"", "1", "true", "null"})
    void testNonObjectAccessListEntryIsInvalidParams(String entry) throws JsonProcessingException {
        assertInvalidParams("{\"accessList\": [" + entry + "]}", "Access list entry must be an object at index 0");
    }

    @ParameterizedTest(name = "authorizationList entry {0}")
    @ValueSource(strings = {"[\"0x21\", \"0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\", \"0x0\", \"0x1\", \"0x01\", \"0x02\"]",
            "\"0x00\"", "1", "true", "null"})
    void testNonObjectAuthorizationListEntryIsInvalidParams(String entry) throws JsonProcessingException {
        assertInvalidParams("{\"authorizationList\": [" + entry + "]}", "Authorization list entry must be an object at index 0");
    }

    @Test
    void testNonObjectEntryInSecondPositionNamesItsIndex() throws JsonProcessingException {
        String address = "\"address\": \"0x" + "aa".repeat(20) + "\"";
        assertInvalidParams("{\"accessList\": [{" + address + "}, \"0x00\"]}",
                "Access list entry must be an object at index 1");
        assertInvalidParams("{\"authorizationList\": [{" + address + "}, 1]}",
                "Authorization list entry must be an object at index 1");
    }

    @Test
    void testOmittedOrNullListsAreNoList() throws JsonProcessingException {
        CallArgumentsParam omitted = objectMapper.convertValue(objectMapper.readTree("{}"), CallArgumentsParam.class);
        CallArgumentsParam nulls = objectMapper.convertValue(
                objectMapper.readTree("{\"accessList\": null, \"authorizationList\": null}"), CallArgumentsParam.class);

        assertNull(omitted.getAccessList());
        assertNull(omitted.getAuthorizationList());
        assertNull(nulls.getAccessList());
        assertNull(nulls.getAuthorizationList());
    }

    @Test
    void testEmptyListsAreKept() throws JsonProcessingException {
        CallArgumentsParam param = objectMapper.convertValue(
                objectMapper.readTree("{\"accessList\": [], \"authorizationList\": []}"), CallArgumentsParam.class);

        assertEquals(0, param.getAccessList().size());
        assertEquals(0, param.getAuthorizationList().size());
    }

    @ParameterizedTest(name = "storageKeys suffix [{0}]")
    @ValueSource(strings = {"", ", \"storageKeys\": null"})
    void testOmittedOrNullStorageKeysAreNoKeys(String storageKeys) throws JsonProcessingException {
        CallArgumentsParam param = objectMapper.convertValue(objectMapper.readTree(
                "{\"accessList\": [{\"address\": \"0x" + "aa".repeat(20) + "\"" + storageKeys + "}]}"), CallArgumentsParam.class);

        assertEquals(1, param.getAccessList().size());
        assertNull(param.getAccessList().get(0).getStorageKeys());
    }

    private void assertInvalidParams(String json, String message) throws JsonProcessingException {
        JsonNode jsonNode = objectMapper.readTree(json);
        RskJsonRpcRequestException e = assertThrows(RskJsonRpcRequestException.class,
                () -> objectMapper.convertValue(jsonNode, CallArgumentsParam.class));
        assertEquals(-32602, e.getCode());
        assertEquals(message, e.getMessage());
    }

    @Test
    void testGasLimitGetterIsExposed() {
        CallArgumentsParam param = new CallArgumentsParam(
                null, null, null, null, null, null,
                new HexNumberParam("0x5208"),
                null, null, null, null, null, null, null, null, null);

        assertEquals("0x5208", param.getGasLimit().getHexNumber());
    }

    @Test
    void testInputGetterIsExposed() {
        CallArgumentsParam param = new CallArgumentsParam(
                null, null, null, null, null, null, null, null, null, null,
                null, new HexDataParam("0x1234"), null, null, null, null);

        assertEquals("0x1234", param.getInput().getAsHexString());
    }
}
