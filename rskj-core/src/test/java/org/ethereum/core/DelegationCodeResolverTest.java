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

import co.rsk.core.RskAddress;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.util.ByteUtil;

import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static co.rsk.RskTestUtils.createRepository;
import static org.ethereum.core.DelegationCodeResolver.createDelegatedCode;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DelegationCodeResolverTest {

    ActivationConfig.ForBlock activationConfig;
    Repository repository;

    @BeforeEach
    void setUp() {
        activationConfig = mock(ActivationConfig.ForBlock.class);
        repository = mock(Repository.class);
    }

    @Test
    void createDelegatedCode_nullAddress_throws() {
        assertThrows(IllegalStateException.class,
                () -> createDelegatedCode(RskAddress.nullAddress()));
    }

    @Test
    void createDelegatedCode_zeroAddress_throws() {
        assertThrows(IllegalStateException.class,
                () -> createDelegatedCode(RskAddress.ZERO_ADDRESS));
    }

    @Test
    void createDelegatedCode_roundTripsThroughExtract() {
        RskAddress delegate = new RskAddress("0x00000000000000000000000000000000000000ab");
        byte[] code = createDelegatedCode(delegate);

        assertTrue(DelegationCodeResolver.isDelegatedCode(code));
        assertArrayEquals(delegate.getBytes(), DelegationCodeResolver.extractDelegatedAddress(code).getBytes());
    }

    @Test
    void isDelegatedCode_wrongPrefix_returnsFalse() {
        byte[] code = createDelegatedCode(
                new RskAddress("0x0000000000000000000000000000000000000001"));
        code[0] = 0x00;

        assertFalse(DelegationCodeResolver.isDelegatedCode(code));
    }

    @Test
    void getExecutionCode_returnsEmptyWhenTargetAccountDoesNotExist() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);
        when(repository.isExist(target)).thenReturn(false);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsEmptyWhenTargetHasNoCode() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(ByteUtil.EMPTY_BYTE_ARRAY);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsEmptyWhenDelegatedAddressIsPrecompile() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(createDelegatedCode(delegated));
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                delegated::equals,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsDelegatedCodeWhenDelegatedAccountExists() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] delegatedRuntimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(createDelegatedCode(delegated));
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegatedRuntimeCode, code);
    }

    @Test
    void getExecutionCode_returnsDelegatedCodeWithoutResolvingDelegationChain() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new  RskAddress("0000000000000000000000000000000000000002");
        RskAddress secondDelegation = new RskAddress("0000000000000000000000000000000000000003");

        byte[] delegatedCode = createDelegatedCode(secondDelegation);

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(createDelegatedCode(delegated));
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedCode);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegatedCode, code);
    }

    @Test
    void getExecutionCode_returnsEmptyWhenTargetCodeIsNull() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(null);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsEmptyWhenDelegatedAccountCodeIsLength0() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(new byte[0]);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsDelegatedCodeWhenDelegatedAddressIsNotPrecompileAndExists() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] targetDelegatedCode = createDelegatedCode(delegated);
        byte[] delegatedRuntimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(targetDelegatedCode);
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegatedRuntimeCode, code);
    }

    @Test
    void getExecutionCode_returnsEmptyWhenDelegatedAddressIsNotPrecompileAndDoesNotExist() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] targetDelegatedCode = createDelegatedCode(delegated);
        byte[] delegatedRuntimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(targetDelegatedCode);
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(repository.isExist(delegated)).thenReturn(false);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(ByteUtil.EMPTY_BYTE_ARRAY, code);
    }

    @Test
    void getExecutionCode_returnsTargetCodeWhenCodeIsNotDelegated() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        byte[] runtimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(runtimeCode);
        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(runtimeCode, code);
    }

    @Test
    void getExecutionCode_beforeRskip545Activation_returnsLiteralDelegationCode() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] delegationCode = createDelegatedCode(delegated);
        byte[] delegatedRuntimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(delegationCode);
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);
        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(false);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegationCode, code);
    }

    @Test
    void getExecutionCode_atRskip545Activation_resolvesDelegatedCode() {
        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] delegationCode = createDelegatedCode(delegated);
        byte[] delegatedRuntimeCode = new byte[] { 0x01, 0x02, 0x03 };

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(delegationCode);
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegatedRuntimeCode, code);
    }

    @Test
    void getExecutionCode_beforeRskip545Activation_doesNotResolveDelegatedAddress() {
        ActivationConfig.ForBlock activationConfig = mock(ActivationConfig.ForBlock.class);

        RskAddress target = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000002");

        byte[] delegationCode = createDelegatedCode(delegated);

        when(repository.isExist(target)).thenReturn(true);
        when(repository.getCode(target)).thenReturn(delegationCode);
        when(repository.isActiveDelegatedEOA(target)).thenReturn(true);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(false);

        byte[] code = executionCode(
                repository,
                target,
                address -> false,
                activationConfig
        );

        assertArrayEquals(delegationCode, code);

        verify(repository, never()).isExist(delegated);
        verify(repository, never()).getCode(delegated);
    }

    @Test
    void getExecutionCode_indicatorCodeWithoutDelegationAuthority_returnsOwnCode() {
        Repository realRepository = createRepository();
        RskAddress lookalike = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress pointedTo = new RskAddress("0000000000000000000000000000000000000002");

        byte[] lookalikeCode = createDelegatedCode(pointedTo);

        realRepository.createAccount(lookalike);
        realRepository.initializeStorage(lookalike);
        realRepository.saveCode(lookalike, lookalikeCode);

        realRepository.createAccount(pointedTo);
        realRepository.initializeStorage(pointedTo);
        realRepository.saveCode(pointedTo, new byte[] { 0x01, 0x02, 0x03 });

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        byte[] code = executionCode(
                realRepository,
                lookalike,
                address -> false,
                activationConfig
        );

        assertArrayEquals(lookalikeCode, code);
    }

    private static byte[] executionCode(Repository repository, RskAddress address,
                                       Predicate<RskAddress> isPrecompile,
                                       ActivationConfig.ForBlock activations) {
        return DelegationCodeResolver.resolveExecutionCode(repository, address, isPrecompile, activations).getCode();
    }


    @Test
    void resolveExecutionCode_readsTheAuthoritysCodeTwice() {
        var realRepository = spy(createRepository());
        var authority = new RskAddress("0x1111111111111111111111111111111111111111");
        var delegate = new RskAddress("0x2222222222222222222222222222222222222222");
        byte[] delegateCode = new byte[] { 0x01, 0x02, 0x03 };

        //delegated EOA
        realRepository.createAccount(authority);
        realRepository.initializeStorage(authority);
        realRepository.saveCode(authority, createDelegatedCode(delegate));
        realRepository.setDelegationAuthority(authority);

        //contract
        realRepository.createAccount(delegate);
        realRepository.initializeStorage(delegate);
        realRepository.saveCode(delegate, delegateCode);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        var resolved = DelegationCodeResolver.resolveExecutionCode(realRepository, authority, address -> false, activationConfig);

        assertArrayEquals(delegateCode, resolved.getCode());
        assertTrue(resolved.isDelegationFollowed(), "the caller learns the delegation was followed without asking again");


        verify(realRepository, times(2)).getCode(authority);
        verify(realRepository, times(1)).getCode(delegate);
    }


    @Test
    void resolveExecutionCode_asksTheAuthorityFlagForOrdinaryCodeButDoesNotRereadIt() {
        var realRepository = spy(createRepository());
        var contract = new RskAddress("0x3333333333333333333333333333333333333333");
        byte[] runtime = new byte[] { 0x60, 0x00, 0x00 };

        realRepository.createAccount(contract);
        realRepository.initializeStorage(contract);
        realRepository.saveCode(contract, runtime);

        when(activationConfig.isActive(ConsensusRule.RSKIP545)).thenReturn(true);

        var resolved = DelegationCodeResolver.resolveExecutionCode(
                realRepository, contract, address -> false, activationConfig);

        assertArrayEquals(runtime, resolved.getCode());
        assertFalse(resolved.isDelegationFollowed());

        verify(realRepository, times(1)).getCode(contract);
        verify(realRepository, times(1)).hasDelegationAuthority(contract);
    }
}
