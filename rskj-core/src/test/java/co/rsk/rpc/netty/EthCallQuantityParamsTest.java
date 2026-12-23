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
package co.rsk.rpc.netty;

import co.rsk.core.RskAddress;
import co.rsk.rpc.Web3EthModule;
import co.rsk.rpc.modules.eth.EthModule;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.googlecode.jsonrpc4j.AnnotationsErrorResolver;
import com.googlecode.jsonrpc4j.DefaultErrorResolver;
import com.googlecode.jsonrpc4j.MultipleErrorResolver;
import org.ethereum.rpc.exception.RskErrorResolver;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.util.ContractRunner;
import org.ethereum.util.RskTestFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Path;
import java.util.Collections;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * eth_call and eth_estimateGas answer a malformed quantity with -32602 Invalid params. Requests go
 * through the JSON-RPC server and its error resolver into a real {@link EthModule}.
 */
class EthCallQuantityParamsTest {

    private static final int INVALID_PARAMS = -32602;

    /** GAS PUSH1 0 MSTORE PUSH1 0x20 PUSH1 0 RETURN: returns the gas left after GAS as a 32-byte word. */
    private static final String GAS_LEFT_CONTRACT = "0x5a60005260206000f3";

    private static final String SENDER = "0x" + "00".repeat(19) + "01";

    private static final String MALFORMED_HEX = "0xzz";

    /**
     * Each quantity field, with the companion field a request needs to reach it. A fee cap is only
     * read when the other cap is present, so each one comes with a partner that stays valid when the
     * field is zero.
     */
    private static final String[][] QUANTITY_FIELDS = {
            {"gas", ""},
            {"gasPrice", ""},
            {"maxPriorityFeePerGas", "\"maxFeePerGas\": \"0x10\""},
            {"maxFeePerGas", "\"maxPriorityFeePerGas\": \"0x0\""},
            {"gasLimit", ""},
            {"nonce", ""},
            {"chainId", ""},
            {"value", ""},
            {"type", ""},
            {"rskSubtype", ""},
    };

    private static final String[] METHODS = {"eth_call", "eth_estimateGas"};

    @TempDir
    public Path tempDir;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private JsonRpcCustomServer jsonRpcServer;
    private RskAddress gasLeftContract;

    @BeforeEach
    void setUp() {
        RskTestFactory factory = new RskTestFactory(tempDir);
        gasLeftContract = new ContractRunner(factory).addContract(GAS_LEFT_CONTRACT);
        EthModule ethModule = factory.getEthModule();

        Web3EthModule handler = mock(Web3EthModule.class);
        when(handler.eth_call(any(), any())).thenAnswer(invocation ->
                ethModule.call(invocation.getArgument(0), new BlockIdentifierParam("latest")));
        when(handler.eth_estimateGas(any())).thenAnswer(invocation ->
                ethModule.estimateGas(invocation.getArgument(0), new BlockIdentifierParam("latest")));

        jsonRpcServer = new JsonRpcCustomServer(handler, handler.getClass(), Collections.emptyList(), objectMapper);
        jsonRpcServer.setErrorResolver(new MultipleErrorResolver(
                new RskErrorResolver(), AnnotationsErrorResolver.INSTANCE, DefaultErrorResolver.INSTANCE));
    }

    private static Stream<Arguments> eachQuantityFieldOnEachMethod() {
        return Stream.of(METHODS).flatMap(method -> Stream.of(QUANTITY_FIELDS)
                .map(field -> Arguments.of(method, field[0])));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("eachQuantityFieldOnEachMethod")
    void emptyHexQuantity_returnsInvalidParams(String method, String field) throws Exception {
        JsonNode error = errorOf(send(method, withField(field, "0x")));

        assertEquals(INVALID_PARAMS, error.get("code").asInt());
        assertEquals("Invalid param " + field + ": empty hex quantity 0x", error.get("message").asText());
    }

    private static Stream<Arguments> negativeDecimalInEachQuantityField() {
        return Stream.of(METHODS).flatMap(method -> Stream.of(QUANTITY_FIELDS)
                .flatMap(field -> Stream.of("-21000", "-1", "-0")
                        .map(value -> Arguments.of(method, field[0], value))));
    }

    @ParameterizedTest(name = "{0} {1}={2}")
    @MethodSource("negativeDecimalInEachQuantityField")
    void negativeDecimalQuantity_returnsInvalidParams(String method, String field, String value) throws Exception {
        JsonNode error = errorOf(send(method, withField(field, value)));

        assertEquals(INVALID_PARAMS, error.get("code").asInt());
        assertEquals("Invalid param " + field + ": negative quantity " + value, error.get("message").asText());
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("eachQuantityFieldOnEachMethod")
    void malformedHexQuantity_returnsInvalidParams(String method, String field) throws Exception {
        JsonNode error = errorOf(send(method, withField(field, MALFORMED_HEX)));

        assertEquals(INVALID_PARAMS, error.get("code").asInt());
        assertEquals("Invalid param 0xzz: value must be a valid hex or string number.", error.get("message").asText());
    }

    private static Stream<Arguments> zeroInEachFeeField() {
        return Stream.of(METHODS).flatMap(method -> Stream.of(
                "\"gasPrice\": \"0x0\"",
                "\"maxPriorityFeePerGas\": \"0x0\", \"maxFeePerGas\": \"0x10\"",
                "\"maxPriorityFeePerGas\": \"0x0\", \"maxFeePerGas\": \"0x0\""
        ).map(fields -> Arguments.of(method, fields)));
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("zeroInEachFeeField")
    void zeroFeeField_isAccepted(String method, String fields) throws Exception {
        JsonNode response = send(method, fields);

        assertFalse(response.has("error"), () -> response.toString());
    }

    private static Stream<Arguments> zeroInEachQuantityField() {
        return Stream.of(METHODS).flatMap(method -> Stream.of(QUANTITY_FIELDS)
                .flatMap(field -> Stream.of("0x0", "0")
                        .map(value -> Arguments.of(method, field[0], value))));
    }

    @ParameterizedTest(name = "{0} {1}={2}")
    @MethodSource("zeroInEachQuantityField")
    void zeroQuantity_isNotRejectedAsInvalidParams(String method, String field, String value) throws Exception {
        JsonNode response = send(method, withField(field, value));

        // Zero gas or gasLimit fails later, at execution, so only the invalid-params answer is ruled out.
        assertNotEquals(INVALID_PARAMS, response.path("error").path("code").asInt(), () -> response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"30000", "0x7530"})
    void nonNegativeGas_runsWithThatGas(String gas) throws Exception {
        JsonNode response = send("eth_call", withField("gas", gas));

        // 30,000 gas minus the 21,000 intrinsic cost, minus the 2 gas GAS costs: 8,998 = 0x2326.
        assertEquals("0x" + "0".repeat(60) + "2326", response.get("result").asText());
    }

    private static JsonNode errorOf(JsonNode response) {
        assertTrue(response.has("error"), () -> "expected an error, got " + response);
        return response.get("error");
    }

    /** Request fields setting {@code field} to {@code value}, plus the companion field it needs. */
    private static String withField(String field, String value) {
        String companion = Stream.of(QUANTITY_FIELDS)
                .filter(entry -> entry[0].equals(field))
                .map(entry -> entry[1])
                .findFirst()
                .orElseThrow();
        String assignment = "\"" + field + "\": \"" + value + "\"";
        return companion.isEmpty() ? assignment : assignment + ", " + companion;
    }

    private JsonNode send(String method, String fields) throws Exception {
        String blockParam = method.equals("eth_call") ? ", \"latest\"" : "";
        String requestBody = """
                {
                    "jsonrpc": "2.0",
                    "method": "%s",
                    "params": [{
                        "from": "%s",
                        "to": "%s",
                        %s
                    }%s],
                    "id": 1
                }
                """.formatted(method, SENDER, gasLeftContract.toJsonString(), fields, blockParam);

        return jsonRpcServer.handleJsonNodeRequest(objectMapper.readTree(requestBody)).getResponse();
    }
}
