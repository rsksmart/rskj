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

import co.rsk.config.TestSystemProperties;
import co.rsk.core.RskAddress;
import co.rsk.db.MutableTrieImpl;
import co.rsk.trie.Trie;
import co.rsk.vm.BytecodeCompiler;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.db.MutableRepository;
import org.ethereum.vm.GasCost;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.VM;
import org.ethereum.vm.program.Program;
import org.ethereum.vm.program.invoke.ProgramInvokeMockImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.stream.Stream;

import static org.ethereum.TestUtils.generateAddress;
import static org.ethereum.core.DelegationCodeResolver.createDelegatedCode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Rskip545VMDelegationResolutionGasTest {

    private static final RskAddress PLAIN_CONTRACT = generateAddress("plainContract");
    private static final RskAddress PLAIN_EOA = generateAddress("plainEoa");
    private static final RskAddress DELEGATED_TO_CONTRACT = generateAddress("delegatedToContract");

    private static final long PLENTY_OF_GAS = 1_000_000;
    private static final long PLAIN_CALL_GAS = 7 * GasCost.FASTESTSTEP + GasCost.CALL;

    private MutableRepository repository;

    @BeforeEach
    void setUp() {
        repository = new MutableRepository(new MutableTrieImpl(null, new Trie()));
        repository.createAccount(PLAIN_EOA);
        createContract(PLAIN_CONTRACT, new byte[]{0x00}); //STOP
        delegate(DELEGATED_TO_CONTRACT, PLAIN_CONTRACT);

    }

    @Test
    void callToPlainAccountIsNotCharged() {
        ActivationConfig.ForBlock active = ActivationConfigsForTest.all().forBlock(0);

        assertEquals(PLAIN_CALL_GAS, call("CALL", PLAIN_CONTRACT, active, PLENTY_OF_GAS).getResult().getGasUsed());
        assertEquals(PLAIN_CALL_GAS, call("CALL", PLAIN_EOA, active, PLENTY_OF_GAS).getResult().getGasUsed());
    }

    @ParameterizedTest(name = "{0} into a delegated account pays for the extra account read")
    @ValueSource(strings = {"CALL", "CALLCODE", "DELEGATECALL", "STATICCALL"})
    void everyCallOpcodeIsCharged(String opcode) {
        ActivationConfig.ForBlock active = ActivationConfigsForTest.all().forBlock(0);

        long plain = call(opcode, PLAIN_CONTRACT, active, PLENTY_OF_GAS).getResult().getGasUsed();
        long delegated = call(opcode, DELEGATED_TO_CONTRACT, active, PLENTY_OF_GAS).getResult().getGasUsed();

        assertEquals(GasCost.DELEGATION_RESOLUTION_COST, delegated - plain, opcode + " resolves the delegation on its code address, like every call opcode");
    }

    @ParameterizedTest(name = "a delegate that is {0} is charged all the same")
    @MethodSource("delegatesResolvingToEmptyCode")
    void aDelegateWithNothingToRunIsStillCharged(String shape, RskAddress delegate) {
        ActivationConfig.ForBlock active = ActivationConfigsForTest.all().forBlock(0);

        RskAddress authority = generateAddress("delegatedTo:" + shape);
        delegate(authority, delegate);

        long plain = call("CALL", PLAIN_EOA, active, PLENTY_OF_GAS).getResult().getGasUsed();
        long delegated = call("CALL", authority, active, PLENTY_OF_GAS).getResult().getGasUsed();

        assertEquals(GasCost.DELEGATION_RESOLUTION_COST, delegated - plain, "a delegation resolving to empty code still read a second account");
    }

    static Stream<Arguments> delegatesResolvingToEmptyCode() {
        return Stream.of(
                Arguments.of("missing", generateAddress("missing")),
                Arguments.of("codeless", PLAIN_EOA),
                Arguments.of("a precompiled contract", PrecompiledContracts.REMASC_ADDR));
    }

    @Test
    void notChargedWhenTheDelegationWasCleared() {
        final RskAddress CLEARED_DELEGATION = generateAddress("clearedDelegation");
        delegate(CLEARED_DELEGATION, PLAIN_CONTRACT);
        repository.saveCode(CLEARED_DELEGATION, SetCodeAuthorizationTransactionExecutor.CODE_FOR_CLEANING_DELEGATED_ADDRESS);

        assertTrue(repository.isClearedDelegatedEOA(CLEARED_DELEGATION), "fixture must model an account that was delegated and then cleared");

        ActivationConfig.ForBlock active = ActivationConfigsForTest.all().forBlock(0);

        assertEquals(PLAIN_CALL_GAS, call("CALL", CLEARED_DELEGATION, active, PLENTY_OF_GAS).getResult().getGasUsed(), "the marker is gone, so there is no second account to read");
    }

    @Test
    void notChargedBeforeActivation() {
        ActivationConfig.ForBlock inactive = ActivationConfigsForTest.allBut(ConsensusRule.RSKIP545).forBlock(0);
        long plain = call("CALL", PLAIN_CONTRACT, inactive, PLENTY_OF_GAS).getResult().getGasUsed();
        long delegated = call("CALL", DELEGATED_TO_CONTRACT, inactive, PLENTY_OF_GAS).getResult().getGasUsed();

        assertEquals(plain, delegated, "without RSKIP-545 the marker is ordinary code");
    }

    @Test
    void theCallerIsTheOneThatRunsOutOfGas() {
        ActivationConfig.ForBlock active = ActivationConfigsForTest.all().forBlock(0);
        assertEquals(PLAIN_CALL_GAS, call("CALL", PLAIN_CONTRACT, active, PLAIN_CALL_GAS).getResult().getGasUsed(), "the very same gas is exactly enough when there is no delegation to follow");

        Program delegated = call("CALL", DELEGATED_TO_CONTRACT, active, PLAIN_CALL_GAS);

        assertInstanceOf(Program.OutOfGasException.class, delegated.getResult().getException(), "the caller halts before the callee frame exists, it does not starve the callee");
    }

    //these delegations resolve to empty code: the marker is paid for, not the outcome
    private Program call(String opcode, RskAddress target, ActivationConfig.ForBlock activations, long gas) {
        var OWNER = generateAddress("owner");
        var config = new TestSystemProperties();
        var vmConfig = config.getVmConfig();
        var compiler = new BytecodeCompiler();
        var blockFactory = new BlockFactory(config.getActivationConfig());
        var signatureCache =  new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        var precompiles = new PrecompiledContracts(config, null, signatureCache);

        ProgramInvokeMockImpl invoke = new ProgramInvokeMockImpl(true);
        invoke.setRepository(repository);
        invoke.setOwnerAddress(OWNER);
        invoke.setGas(gas);

        var tx = Transaction.builder().nonce(BigInteger.ZERO).gasPrice(BigInteger.ONE).gasLimit(BigInteger.valueOf(1_000_000)).receiveAddress(OWNER).value(BigInteger.ZERO).build();

        Program program = new Program(vmConfig, precompiles, blockFactory, activations, compiler.compile(bytecode(opcode, target)), invoke, tx, new HashSet<>(), signatureCache);
        new VM(vmConfig, precompiles).play(program);

        return program;
    }

    /**
     * {@code <opcode>} against {@code target} forwarding zero gas, with empty input and output
     * areas, so no memory is expanded and the callee cannot spend anything.
     */
    private static String bytecode(String opcode, RskAddress target) {
        boolean takesValue = "CALL".equals(opcode) || "CALLCODE".equals(opcode);

        return "PUSH1 0x00 PUSH1 0x00 PUSH1 0x00 PUSH1 0x00 "  // outSize outOffs inSize inOffs
                + (takesValue ? "PUSH1 0x00 " : "")             // value
                + "PUSH20 0X" + target.toHexString() + " "      // code address
                + "PUSH1 0x00 "                                 // gas forwarded to the callee
                + opcode + " STOP";
    }


    private void createContract(RskAddress address, byte[] code) {
        repository.createAccount(address);
        repository.initializeStorage(address);
        repository.saveCode(address, code);
    }


    private void delegate(RskAddress authority, RskAddress delegate) {
        createContract(authority, createDelegatedCode(delegate));
        repository.setDelegationAuthority(authority);
    }
}
