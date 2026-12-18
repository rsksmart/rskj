/*
 * This file is part of RskJ
 * Copyright (C) 2018 RSK Labs Ltd.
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
package co.rsk.rpc.modules.eth;

import co.rsk.core.RskAddress;
import co.rsk.test.World;
import co.rsk.test.dsl.DslParser;
import co.rsk.test.dsl.DslProcessorException;
import co.rsk.test.dsl.WorldDslProcessor;
import co.rsk.util.HexUtils;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.CallTransaction;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.util.EthModuleTestUtils;
import org.ethereum.util.TransactionFactoryHelper;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.PrecompiledContracts;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.FileNotFoundException;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Created by patogallaiovlabs on 28/10/2020.
 */
class EthModuleDSLTest {

    public static final String SIMPLE_CONTRACT_GET_METHOD = "0x6d4ce63c";
    public static final String GET_MY_BALANCE_FUNCTION = "0x4c738909";
    public static final int SIMPLE_CONTRACT_STORED_DATA = 10;
    // Runtime code: PUSH2 999 PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN
    private static final String RETURN_999_CODE = "0x6103e760005260206000f3";
    private static final String DELEGATION_INDICATOR_PREFIX = "0xef0100";

    @Test
    void testCall_getRevertReason() throws FileNotFoundException, DslProcessorException {
        DslParser parser = DslParser.fromResource("dsl/eth_module/revert_reason.txt");
        World world = new World();

        WorldDslProcessor processor = new WorldDslProcessor(world);
        processor.processCommands(parser);

        TransactionReceipt transactionReceipt = world.getTransactionReceiptByName("tx02");
        byte[] status = transactionReceipt.getStatus();

        Assertions.assertNotNull(status);
        Assertions.assertEquals(0, status.length);

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        final Transaction tx01 = world.getTransactionByName("tx01");
        final CallArguments args = new CallArguments();
        args.setTo("0x" + tx01.getContractAddress().toHexString()); //"6252703f5ba322ec64d3ac45e56241b7d9e481ad";
        args.setData("0xd96a094a0000000000000000000000000000000000000000000000000000000000000000"); // call to contract with param value = 0
        args.setValue("0");
        args.setNonce("1");
        args.setGas("10000000");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("0x2");
        try {
            eth.call(callArgumentsParam, blockIdentifierParam);
            fail();
        } catch (RskJsonRpcRequestException e) {
            MatcherAssert.assertThat(e.getMessage(), Matchers.containsString("Negative value."));
        }

        args.setData("0xd96a094a0000000000000000000000000000000000000000000000000000000000000001"); // call to contract with param value = 1
        final String call = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("0x2"));
        assertEquals("0x", call);
    }

    // RSKIP-692 test case 11
    @Test
    void testCall_directCallToBridgeWithUnknownMethod_returnsExecutionError() throws FileNotFoundException, DslProcessorException {
        World world = World.processedWorld("dsl/eth_module/estimateGas/basicTests.txt");
        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(failingBridgeCallArguments());
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class,
                () -> eth.call(callArgumentsParam, latest));
        assertEquals(-32015, exception.getCode());
        assertEquals("VM Exception while processing transaction: execution failed", exception.getMessage());
        assertNull(exception.getRevertData());
    }

    @Test
    void testCall_directCallToBridgeWithInsufficientGas_returnsExecutionError() throws FileNotFoundException, DslProcessorException {
        World world = World.processedWorld("dsl/eth_module/estimateGas/basicTests.txt");
        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);

        // Covers the intrinsic cost of 21,064 but not the 23,000 the Bridge declares for this data
        CallArguments args = failingBridgeCallArguments();
        args.setGas("0x7530"); // 30,000
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class,
                () -> eth.call(callArgumentsParam, latest));
        assertEquals(-32015, exception.getCode());
        assertEquals("VM Exception while processing transaction: execution failed", exception.getMessage());
        assertNull(exception.getRevertData());
    }

    @Test
    void testCall_directCallToLocalOnlyBridgeMethod_returnsValue() throws FileNotFoundException, DslProcessorException {
        World world = World.processedWorld("dsl/eth_module/estimateGas/basicTests.txt");
        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(localOnlyBridgeGetterCallArguments());
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        // The Bridge never processed the requested BTC tx hash, so it answers -1 as an ABI-encoded int64
        assertEquals("0x" + "ff".repeat(32), eth.call(callArgumentsParam, latest));
    }

    /**
     * A call from an arbitrary account to the Bridge with data that matches no Bridge method,
     * so the Bridge throws while executing.
     */
    static CallArguments failingBridgeCallArguments() {
        CallArguments args = new CallArguments();
        args.setFrom("0x" + "ab".repeat(20));
        args.setTo("0x" + PrecompiledContracts.BRIDGE_ADDR.toHexString());
        args.setValue("0x0");
        args.setGas("0x30d40"); // 200,000
        args.setData("0xdeadbeef");
        return args;
    }

    /**
     * A call from an arbitrary account to the Bridge method getBtcTxHashProcessedHeight, which only
     * allows local calls, asking for a BTC tx hash the Bridge has never processed.
     */
    static CallArguments localOnlyBridgeGetterCallArguments() {
        CallArguments args = new CallArguments();
        args.setFrom("0x" + "ab".repeat(20));
        args.setTo("0x" + PrecompiledContracts.BRIDGE_ADDR.toHexString());
        args.setValue("0x0");
        args.setGas("0x30d40"); // 200,000
        byte[] data = CallTransaction.Function.fromSignature(
                "getBtcTxHashProcessedHeight", new String[]{"string"}, new String[]{"int64"}
        ).encode("11".repeat(32));
        args.setData(HexUtils.toUnformattedJsonHex(data));
        return args;
    }

    @Test
    void testCall_StateOverride_stateIsOverridden() throws DslProcessorException, FileNotFoundException {
        // When
        World world = new World();
        // given a deployed contract with stored state = 10
        String contractAddress = deployContractAndGetAddressFromDsl("dsl/eth_module/simple_contract.txt",world);

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        final CallArguments args = new CallArguments();
        args.setTo("0x" + contractAddress);
        args.setData(SIMPLE_CONTRACT_GET_METHOD); //call  get() function
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        // Then
        // when calling get() on the contract without any override
        String result = eth.call(callArgumentsParam, blockIdentifierParam);

        assertEquals(SIMPLE_CONTRACT_STORED_DATA, HexUtils.jsonHexToInt(result));
        // then the result is the stored state value: 10

        AccountOverride accountOverride = new AccountOverride(new RskAddress(contractAddress));
        DataWord key = DataWord.valueFromHex("0000000000000000000000000000000000000000000000000000000000000000");
        DataWord value = DataWord.valueFromHex("0000000000000000000000000000000000000000000000000000000000000014");
        // given a call to the same contract with a state override setting storage[0] = 20
        accountOverride.setState(Map.of(key, value));
        // when calling get() on the contract with the override
        String result2 = eth.call(callArgumentsParam, blockIdentifierParam, List.of(accountOverride));
        // then the returned value is the overridden state value: 20
        assertEquals(20, HexUtils.jsonHexToInt(result2));
    }

    @Test
    void testCall_StateOverride_withType2AccessListCall_stateIsOverridden() throws DslProcessorException, FileNotFoundException {
        // Given
        World world = new World();
        // given a deployed contract with stored state = 10
        String contractAddress = deployContractAndGetAddressFromDsl("dsl/eth_module/simple_contract.txt", world);

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);

        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress("0x" + contractAddress);
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));

        final CallArguments args = new CallArguments();
        args.setTo("0x" + contractAddress);
        args.setData(SIMPLE_CONTRACT_GET_METHOD); //call get() function
        args.setMaxPriorityFeePerGas("0x1");
        args.setMaxFeePerGas("0x2");
        args.setAccessList(List.of(entry));
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);


        String result = eth.call(callArgumentsParam, blockIdentifierParam);
        // then the result is the stored state value: 10 — Type 2 resolution/encoding does not break a plain call
        assertEquals(SIMPLE_CONTRACT_STORED_DATA, HexUtils.jsonHexToInt(result));

        AccountOverride accountOverride = new AccountOverride(new RskAddress(contractAddress));
        DataWord key = DataWord.valueFromHex("0000000000000000000000000000000000000000000000000000000000000000");
        DataWord value = DataWord.valueFromHex("0000000000000000000000000000000000000000000000000000000000000014");
        // given the same Type 2 + access list call, now combined with a state override setting storage[0] = 20
        accountOverride.setState(Map.of(key, value));
        // when calling get() as a Type 2 call, with the override
        String result2 = eth.call(callArgumentsParam, blockIdentifierParam, List.of(accountOverride));
        // then the override still takes effect: the returned value is 20, not 10
        assertEquals(20, HexUtils.jsonHexToInt(result2));
    }

    /**
     * Runtime bytecode of the contract:
     * <p>
     * // SPDX-License-Identifier: MIT
     * pragma solidity ^0.8.0;
     * <p>
     * contract FakeContract {
     *     function get() public pure returns (uint) {
     *         return 999;
     *     }
     * }
     */
    @Test
    void testCall_StateOverride_codeIsOverridden() throws DslProcessorException, FileNotFoundException {
        // Given
        // This is the runtime bytecode of the contract above to override the original contract
        String runtimeByteCode = "0x6103e760005260206000f3";
        World world = new World();

        // given a deployed contract with original bytecode returning 10 from get()
        String contractAddress =deployContractAndGetAddressFromDsl("dsl/eth_module/simple_contract.txt",world);

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        final CallArguments args = new CallArguments();
        args.setTo("0x" + contractAddress);
        args.setData("0x6d4ce63c"); //call  get() function
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        // Then

        // when calling get() on the contract without code override
        String result = eth.call(callArgumentsParam, blockIdentifierParam);
        // then it returns the original stored value: 10
        assertEquals(SIMPLE_CONTRACT_STORED_DATA, HexUtils.jsonHexToInt(result));

        AccountOverride accountOverride = new AccountOverride(new RskAddress(contractAddress));
        byte[] newCode = HexUtils.stringHexToByteArray(runtimeByteCode);
        // given a call to the same contract with overridden bytecode that returns 999
        accountOverride.setCode(newCode);
        // when calling get() on the contract with the code override
        String result2 = eth.call(callArgumentsParam, blockIdentifierParam, List.of(accountOverride));
        // then it returns the overridden value: 999
        assertEquals(999, HexUtils.jsonHexToInt(result2));
    }

    @Test
    void testCall_StateOverride_balanceIsOverridden()throws DslProcessorException, FileNotFoundException {
        // Given
        long defaultBalance = 30000L;
        World world = new World();

        // given a deployed contract that returns msg.sender balance
        String contractAddress = deployContractAndGetAddressFromDsl("dsl/eth_module/check_balance.txt",world);
        // and an account with balance different from 30000
        Account acc = world.getAccountByName("acc1");

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        final CallArguments args = new CallArguments();
        args.setFrom(acc.getAddress().toHexString());
        args.setTo("0x" + contractAddress);
        args.setData(GET_MY_BALANCE_FUNCTION); //call  getMyBalance() function
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        // Then

        // when calling getMyBalance() without overrides
        String result = eth.call(callArgumentsParam, blockIdentifierParam);
        // then the returned balance is not equal to 30000
        assertNotEquals(defaultBalance, HexUtils.jsonHexToInt(result));

        AccountOverride accountOverride = new AccountOverride(acc.getAddress());
        accountOverride.setBalance(BigInteger.valueOf(defaultBalance));
        // given a call to the same contract with a balance override setting msg.sender balance to 30000
        // when calling getMyBalance() with the override
        String result2 = eth.call(callArgumentsParam, blockIdentifierParam, List.of(accountOverride));
        // then the returned balance is 30000
        assertEquals(defaultBalance, HexUtils.jsonHexToInt(result2));

        // when calling getMyBalance() again with no override at all
        String result3 = eth.call(callArgumentsParam, blockIdentifierParam);
        // then the override must not have leaked into the real state: the balance is back to the original, non-overridden value
        assertEquals(HexUtils.jsonHexToInt(result), HexUtils.jsonHexToInt(result3));
        assertNotEquals(defaultBalance, HexUtils.jsonHexToInt(result3));
    }

    @Test
    void testCall_StateOverride_precompiledContractIsMoved() throws DslProcessorException, FileNotFoundException {

        // Given

        String falseInHex = "0x0000000000000000000000000000000000000000000000000000000000000000";
        String trueInHex = "0x0000000000000000000000000000000000000000000000000000000000000001";

        // Test Setup

        DslParser parser = DslParser.fromResource("dsl/eth_module/test_state_override_move_precompiled.txt");
        World world = new World();
        WorldDslProcessor processor = new WorldDslProcessor(world);
        processor.processCommands(parser);

        Account acc = world.getAccountByName("acc1");
        RskAddress identityPrecompiledAddress = new RskAddress("0x0000000000000000000000000000000000000004");
        RskAddress movePrecompiledTo = new RskAddress("0x0000000000000000000000000000000000000001");

        // Test Steps

        // 0. Check that DatacopyCaller contract was deployed correctly
        Block block01 = world.getBlockByName("b01");
        Assertions.assertNotNull(block01);
        Assertions.assertEquals(1, block01.getTransactionsList().size());

        String contractAddress = world.getTransactionByName("tx01").getContractAddress().toHexString();

        // 1. Check that checkOriginalDatacopyWorksAsExpected (0xb7deb48b) is executed correctly

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);

        CallArguments args = new CallArguments();
        args.setFrom(acc.getAddress().toHexString());
        args.setTo("0x" + contractAddress);
        args.setData("0xb7deb48b"); // Call checkOriginalDatacopyWorksAsExpected() function
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        String result = eth.call(callArgumentsParam, blockIdentifierParam);
        assertEquals(trueInHex, result);

        // 2. Check that checkOverriddenDatacopyWorksAsExpected (0x1cf61a8b) returns "false" before overriding

        CallArguments args2 = new CallArguments();
        args2.setFrom(acc.getAddress().toHexString());
        args2.setTo("0x" + contractAddress);
        args2.setData("0x1cf61a8b"); // Call checkOverriddenDatacopyWorksAsExpected() function
        CallArgumentsParam callArgumentsParam2 = TransactionFactoryHelper.toCallArgumentsParam(args2);

        String result2 = eth.call(callArgumentsParam2, blockIdentifierParam);
        assertEquals(falseInHex, result2);

        // 3. Check that checkOverriddenDatacopyWorksAsExpected (0x1cf61a8b) returns "true" after overriding

        AccountOverride accountOverride = new AccountOverride(identityPrecompiledAddress);
        accountOverride.setMovePrecompileToAddress(movePrecompiledTo);

        String result3 = eth.call(callArgumentsParam2, blockIdentifierParam, List.of(accountOverride));
        assertEquals(trueInHex, result3);

        // 4. Do another call with state override to another address, and check on the same address
        // used in Step 3, it must return "false" as contract is not moved there anymore.

        AccountOverride newAccountOverride = new AccountOverride(identityPrecompiledAddress);
        newAccountOverride.setMovePrecompileToAddress(new RskAddress("0x0000000000000000000000000000000000000002"));

        String result4 = eth.call(callArgumentsParam2, blockIdentifierParam, List.of(newAccountOverride));
        assertEquals(falseInHex, result4);

    }

    // Runtime code: PUSH20 <target> EXTCODEHASH PUSH1 0 MSTORE PUSH1 32 PUSH1 0 RETURN
    private static byte[] extCodeHashProbe(String targetHex) {
        return HexUtils.stringHexToByteArray("0x73" + targetHex + "3f60005260206000f3");
    }

    private static String callWithOverrides(World world, String to, List<AccountOverride> overrides) {
        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        CallArguments args = new CallArguments();
        args.setTo("0x" + to);
        return eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"), overrides);
    }

    @Test
    void testCall_StateOverride_codeOverrideOnNewAccount_extCodeHashIsHashOfOverriddenCode() {
        World world = new World();
        String target = "1000000000000000000000000000000000000001";
        String probe = "2000000000000000000000000000000000000002";

        AccountOverride targetOverride = new AccountOverride(new RskAddress(target));
        targetOverride.setCode(new byte[] {0x00}); // STOP
        AccountOverride probeOverride = new AccountOverride(new RskAddress(probe));
        probeOverride.setCode(extCodeHashProbe(target));

        String result = callWithOverrides(world, probe, List.of(targetOverride, probeOverride));

        // keccak256(0x00)
        assertEquals("0xbc36789e7a1e281436464229828f817d6612f7b477d66591ff96a9e064bcc98a", result);
    }

    @Test
    void testCall_StateOverride_delegationIndicatorCode_runsDelegateCode() {
        World world = new World();
        String authority = "1000000000000000000000000000000000000001";
        String delegate = "3000000000000000000000000000000000000003";

        AccountOverride authorityOverride = new AccountOverride(new RskAddress(authority));
        authorityOverride.setCode(HexUtils.stringHexToByteArray(DELEGATION_INDICATOR_PREFIX + delegate));
        AccountOverride delegateOverride = new AccountOverride(new RskAddress(delegate));
        delegateOverride.setCode(HexUtils.stringHexToByteArray(RETURN_999_CODE));

        String result = callWithOverrides(world, authority, List.of(authorityOverride, delegateOverride));

        assertEquals(999, HexUtils.jsonHexToInt(result));
    }

    @Test
    void testCall_StateOverride_type4CallFromSenderWithDelegationIndicatorCode_isAccepted() {
        World world = new World();
        String sender = "1000000000000000000000000000000000000001";
        String delegate = "3000000000000000000000000000000000000003";

        AccountOverride senderOverride = new AccountOverride(new RskAddress(sender));
        senderOverride.setCode(HexUtils.stringHexToByteArray(DELEGATION_INDICATOR_PREFIX + delegate));
        AccountOverride delegateOverride = new AccountOverride(new RskAddress(delegate));
        delegateOverride.setCode(HexUtils.stringHexToByteArray(RETURN_999_CODE));

        EthModule eth = EthModuleTestUtils.buildBasicEthModule(world);
        CallArguments args = new CallArguments();
        args.setType("0x4");
        args.setAuthorizationList(List.of(Rskip545TestSupport.defaultType4AuthorizationEntry())); // eth_call is type 4 only with a non-empty list
        args.setFrom("0x" + sender);
        args.setTo("0x" + delegate);
        args.setGas("0x5B8D80");
        String result = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"),
                List.of(senderOverride, delegateOverride));

        assertEquals(999, HexUtils.jsonHexToInt(result));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0xef0101" + "3000000000000000000000000000000000000003",        // 23 bytes, wrong version byte
            DELEGATION_INDICATOR_PREFIX + "3000000000000000000000000000000000000003" + "00"  // indicator plus one byte
    })
    void testCall_StateOverride_delegationIndicatorLookalike_runsAsPlainCode(String lookalikeCode) {
        World world = new World();
        String account = "1000000000000000000000000000000000000001";
        String delegate = "3000000000000000000000000000000000000003";

        AccountOverride accountOverride = new AccountOverride(new RskAddress(account));
        accountOverride.setCode(HexUtils.stringHexToByteArray(lookalikeCode));
        AccountOverride delegateOverride = new AccountOverride(new RskAddress(delegate));
        delegateOverride.setCode(HexUtils.stringHexToByteArray(RETURN_999_CODE));

        // Run as plain code, the leading 0xEF is an invalid opcode, so the call fails instead of returning 999
        List<AccountOverride> overrides = List.of(accountOverride, delegateOverride);
        RskJsonRpcRequestException e = assertThrows(RskJsonRpcRequestException.class,
                () -> callWithOverrides(world, account, overrides));
        assertEquals("VM Exception while processing transaction: execution failed", e.getMessage());
    }

    @Test
    void testCall_StateOverride_delegationIndicatorToZeroAddress_followsDelegationToNoCode() {
        World world = new World();
        String authority = "1000000000000000000000000000000000000001";

        AccountOverride authorityOverride = new AccountOverride(new RskAddress(authority));
        authorityOverride.setCode(HexUtils.stringHexToByteArray(DELEGATION_INDICATOR_PREFIX + "0000000000000000000000000000000000000000"));

        String result = callWithOverrides(world, authority, List.of(authorityOverride));

        // The zero address has no code, so the delegated call returns nothing instead of halting on 0xEF
        assertEquals("0x", result);
    }

    @Test
    void testCall_StateOverride_codeAndStateOnNewAccount_slotIsReadableAndExtCodeHashIsHashOfCode() {
        World world = new World();
        String target = "1000000000000000000000000000000000000001";
        String probe = "2000000000000000000000000000000000000002";

        AccountOverride targetOverride = new AccountOverride(new RskAddress(target));
        targetOverride.setCode(HexUtils.stringHexToByteArray("0x60005460005260206000f3")); // return SLOAD(0)
        targetOverride.setState(Map.of(DataWord.ZERO, DataWord.valueOf(42)));
        AccountOverride probeOverride = new AccountOverride(new RskAddress(probe));
        probeOverride.setCode(extCodeHashProbe(target));

        String slot = callWithOverrides(world, target, List.of(targetOverride, probeOverride));
        String codeHash = callWithOverrides(world, probe, List.of(targetOverride, probeOverride));

        assertEquals(42, HexUtils.jsonHexToInt(slot));
        // keccak256(0x60005460005260206000f3)
        assertEquals("0xb652beaf2d74754067c0898af4667d2f629e241971dc0cdaab1069a9ac7da709", codeHash);
    }

    private String deployContractAndGetAddressFromDsl(String dslContractPath, World world) throws DslProcessorException, FileNotFoundException{
        DslParser parser = DslParser.fromResource(dslContractPath);
        WorldDslProcessor processor = new WorldDslProcessor(world);
        processor.processCommands(parser);
        final Transaction tx01 = world.getTransactionByName("tx01");
        return tx01.getContractAddress().toHexString();
    }
}
