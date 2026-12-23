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

import co.rsk.config.RskSystemProperties;
import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.ReversibleTransactionExecutor;
import co.rsk.core.RskAddress;
import co.rsk.core.Wallet;
import co.rsk.core.bc.TransactionPoolImpl;
import co.rsk.core.bc.PendingState;
import co.rsk.crypto.Keccak256;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import co.rsk.db.StateRootHandler;
import co.rsk.db.StateRootsStoreImpl;
import co.rsk.net.TransactionGateway;
import co.rsk.net.handler.quota.TxQuotaChecker;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.peg.constants.BridgeConstants;
import co.rsk.rpc.ExecutionBlockRetriever;
import co.rsk.trie.Trie;
import co.rsk.trie.TrieStoreImpl;
import co.rsk.util.HexUtils;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.TestUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.*;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.crypto.signature.Secp256k1;
import org.ethereum.crypto.signature.Secp256k1Service;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.db.MutableRepository;
import org.ethereum.listener.GasPriceTracker;
import org.ethereum.net.server.ChannelManager;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.rpc.parameters.HexDataParam;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.util.RskTestContext;
import org.ethereum.util.TransactionFactoryHelper;
import org.ethereum.util.TransactionTypeRequestCases;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.OverrideablePrecompiledContracts;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.ProgramResult;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import java.math.BigInteger;
import java.nio.file.Path;
import java.security.SignatureException;
import java.util.function.Function;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class EthModuleTest {

    public static final String TEST_DATA = "0x603d80600c6000396000f3007c01000000000000000000000000000000000000000000000000000000006000350463c6888fa18114602d57005b6007600435028060005260206000f3";

    // secp256k1 curve order n, as published in SEC 2 (Recommended Elliptic Curve Domain Parameters)
    private static final BigInteger SECP256K1N =
            new BigInteger("fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141", 16);

    private final TestSystemProperties config = new TestSystemProperties();
    private final SignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());

    @Test
    void callSmokeTest() {
        // Given
        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        StateOverrideApplier stateOverrideApplierMock = mock(DefaultStateOverrideApplier.class);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                stateOverrideApplierMock);

        String expectedResult = HexUtils.toUnformattedJsonHex(hReturn);

        // When
        String actualResult = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"));

        // Then
        assertEquals(expectedResult, actualResult);
    }

    @Test
    void callSmokeTestWithAccountOverride() {
        // Given
        AccountOverride accountOverride = new AccountOverride(TestUtils.generateAddress("test"));
        accountOverride.setBalance(BigInteger.valueOf(100000));

        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);
        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        RepositorySnapshot snapshot = new MutableRepository(new TrieStoreImpl(new HashMapDB()), new Trie());
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionOnSnapshot(any(), eq(block), any(), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                repositoryLocator,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(config.getActivationConfig()));

        String expectedResult = HexUtils.toUnformattedJsonHex(hReturn);

        // When
        String actualResult = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"),List.of(accountOverride));

        // Then
        assertEquals(expectedResult, actualResult);
    }

    @Test
    void testCall_whenCalledWithAccountOverrideListButAccountOverrideIsNotAllowed_throwsExceptionAsExpected() {
        // Given
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(new CallArguments());
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");
        List<AccountOverride> accountOverrideList = List.of(new AccountOverride(TestUtils.generateAddress("test")));

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                null,
                null,
                null,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                new DefaultStateOverrideApplier(config.getActivationConfig()));

        // When
        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class, () -> {
            eth.call(callArgumentsParam, blockIdentifierParam, accountOverrideList);
        });

        // Then
        assertEquals(-32602, exception.getCode());
        assertEquals("State override is not allowed", exception.getMessage());
    }

    @Test
    void testCall_accountOverrideOnPrecompiledUpdatingState_throwsExceptionAsExpected() {

        // Given

        RskAddress address = TestUtils.generateAddress("This PC will have a state change and must fail");
        DataWord addressInDataWordForm = DataWord.valueFromHex(address.toHexString());
        String blockIdentifierString = "latest";
        long blockNumber = 1L;

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(new CallArguments());
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam(blockIdentifierString);

        AccountOverride accountOverride = new AccountOverride(address);
        accountOverride.setBalance(BigInteger.ONE);
        List<AccountOverride> accountOverrideList = List.of(accountOverride);

        ExecutionBlockRetriever.Result blockResultMock = mock(ExecutionBlockRetriever.Result.class);

        Block blockMock = mock(Block.class);
        when(blockMock.getNumber()).thenReturn(blockNumber);

        ExecutionBlockRetriever executionBlockRetrieverMock = mock(ExecutionBlockRetriever.class);
        when(executionBlockRetrieverMock.retrieveExecutionBlock(blockIdentifierString))
                .thenReturn(blockResultMock);
        when(blockResultMock.getBlock()).thenReturn(blockMock);
        when(blockResultMock.getFinalState()).thenReturn(new Trie());

        ActivationConfig.ForBlock forBlockMock = mock(ActivationConfig.ForBlock.class);

        ActivationConfig activationConfigMock = mock(ActivationConfig.class);
        when(activationConfigMock.forBlock(blockNumber)).thenReturn(forBlockMock);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                null, null, null, signatureCache);

        PrecompiledContracts.PrecompiledContract precompiledContractMock = mock(PrecompiledContracts.PrecompiledContract.class);

        OverrideablePrecompiledContracts overrideablePrecompiledContractsMock = mock(OverrideablePrecompiledContracts.class);
        when(overrideablePrecompiledContractsMock.getContractForAddress(forBlockMock, addressInDataWordForm)).thenReturn(precompiledContractMock);

        EthModule eth = spy(new EthModule(
                null,
                (byte) 1,
                null,
                null,
                executionBlockRetrieverMock,
                null,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                activationConfigMock,
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(activationConfigMock)));

        doReturn(overrideablePrecompiledContractsMock).when(eth).getOverridablePrecompiledContracts();

        // When

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class, () -> {
            eth.call(callArgumentsParam, blockIdentifierParam, accountOverrideList);
        });

        // Then

        assertEquals(-32602, exception.getCode());
        assertEquals("Precompiled contracts can not be overridden", exception.getMessage());
        verify(activationConfigMock, times(1)).forBlock(blockNumber);
        verify(overrideablePrecompiledContractsMock, times(1)).getContractForAddress(forBlockMock, addressInDataWordForm);

    }

    @Test
    void testCall_movePrecompileToDirtyAddress_throwsExceptionAsExpected() {

        // Given

        RskAddress address1 = TestUtils.generateAddress("This will have a state change (It'll get dirty)");
        RskAddress address2 = TestUtils.generateAddress("This PC will be moved to address1 and must fail");
        DataWord addressInDataWordForm = DataWord.valueFromHex(address2.toHexString());
        String blockIdentifierString = "latest";
        long blockNumber = 1L;

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(new CallArguments());
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam(blockIdentifierString);

        // 1st make address #1 dirty by adding balance to it
        AccountOverride accountOverrideToMakeAddressDirty = new AccountOverride(address1);
        accountOverrideToMakeAddressDirty.setBalance(BigInteger.ONE);

        // 2nd set move precompiled to address #1 (a dirty address)
        // Also we're simulating that address2 contains a PCC
        AccountOverride accountOverrideToMovePrecompiled = new AccountOverride(address2);
        accountOverrideToMovePrecompiled.setMovePrecompileToAddress(address1);

        List<AccountOverride> accountOverrideList = List.of(accountOverrideToMakeAddressDirty, accountOverrideToMovePrecompiled);

        ExecutionBlockRetriever.Result blockResultMock = mock(ExecutionBlockRetriever.Result.class);

        Block blockMock = mock(Block.class);
        when(blockMock.getNumber()).thenReturn(blockNumber);

        ExecutionBlockRetriever executionBlockRetrieverMock = mock(ExecutionBlockRetriever.class);
        when(executionBlockRetrieverMock.retrieveExecutionBlock(blockIdentifierString))
                .thenReturn(blockResultMock);
        when(blockResultMock.getBlock()).thenReturn(blockMock);
        when(blockResultMock.getFinalState()).thenReturn(new Trie());

        ActivationConfig.ForBlock forBlockMock = mock(ActivationConfig.ForBlock.class);

        ActivationConfig activationConfigMock = mock(ActivationConfig.class);
        when(activationConfigMock.forBlock(blockNumber)).thenReturn(forBlockMock);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                null, null, null, signatureCache);

        PrecompiledContracts.PrecompiledContract precompiledContractMock = mock(PrecompiledContracts.PrecompiledContract.class);

        OverrideablePrecompiledContracts overrideablePrecompiledContractsMock = mock(OverrideablePrecompiledContracts.class);
        when(overrideablePrecompiledContractsMock.getContractForAddress(forBlockMock, addressInDataWordForm)).thenReturn(precompiledContractMock);

        EthModule eth = spy(new EthModule(
                null,
                (byte) 1,
                null,
                null,
                executionBlockRetrieverMock,
                null,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                activationConfigMock,
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(activationConfigMock)));

        doReturn(overrideablePrecompiledContractsMock).when(eth).getOverridablePrecompiledContracts();

        // When

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class, () -> {
            eth.call(callArgumentsParam, blockIdentifierParam, accountOverrideList);
        });

        // Then

        assertEquals(-32602, exception.getCode());
        assertEquals("Precompiled contracts can not be moved to an overridden address", exception.getMessage());
        verify(activationConfigMock, times(1)).forBlock(blockNumber);
        verify(overrideablePrecompiledContractsMock, times(1)).getContractForAddress(forBlockMock, addressInDataWordForm);

    }

    @Test
    void callSmokeTestWithAccountOverrideAndBlockFinalStateIsNotNull() {
        // Given
        AccountOverride accountOverride = new AccountOverride(TestUtils.generateAddress("test"));
        accountOverride.setBalance(BigInteger.valueOf(100000));

        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);
        when(blockResult.getFinalState()).thenReturn(new Trie());

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);
        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        RepositorySnapshot snapshot = new MutableRepository(new TrieStoreImpl(new HashMapDB()), new Trie());
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionOnSnapshot(any(), eq(block), any(), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                repositoryLocator,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(config.getActivationConfig()));

        String expectedResult = HexUtils.toUnformattedJsonHex(hReturn);

        // When
        String actualResult = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"), List.of(accountOverride));

        // Then
        assertEquals(expectedResult, actualResult);
    }

    @Test
    void callWithAccountOverrideAndBlockFinalStateIsNotNull_preservesType4Params() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");

        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress(to.toJsonString());
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        List<CallArguments.AccessListEntry> accessList = List.of(entry);

        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(new byte[0]);
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());
        args.setAccessList(accessList);

        AccountOverride accountOverride = new AccountOverride(to);
        accountOverride.setBalance(BigInteger.valueOf(100_000));

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);
        when(blockResult.getFinalState()).thenReturn(new Trie());

        ProgramResult result = mock(ProgramResult.class);
        when(result.getHReturn()).thenReturn(new byte[0]);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionOnSnapshot(any(), eq(block), any(), any(), any())).thenReturn(result);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);
        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(config.getActivationConfig()));

        eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"), List.of(accountOverride));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> captor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(executor).executeTransactionOnSnapshot(any(), eq(block), any(), any(), captor.capture());

        ReversibleTransactionExecutor.ReversibleTransactionParams params = captor.getValue();

        assertAll(
                () -> assertEquals(TransactionType.TYPE_4, params.type()),
                () -> assertArrayEquals(AccessListCodec.encodeAccessList(accessList), params.accessListBytes()),
                () -> assertNotNull(params.authorizationList()),
                () -> assertEquals(1, params.authorizationList().size())
        );
    }

    @Test
    void callWithoutReturn() {
        // Given
        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = new byte[0];
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        String expectedResult = HexUtils.toUnformattedJsonHex(hReturn);

        // When
        String actualResult = eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"));

        // Then
        assertEquals(expectedResult, actualResult);
    }

    @Test
    void test_revertedTransaction() {
        // Given
        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = Hex.decode(
                "08c379a000000000000000000000000000000000000000000000000000000000" +
                        "0000002000000000000000000000000000000000000000000000000000000000" +
                        "0000000f6465706f73697420746f6f2062696700000000000000000000000000" +
                        "00000000");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.isRevert()).thenReturn(true);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");

        // When
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        // Then
        RskJsonRpcRequestException exception = assertThrows(
                RskJsonRpcRequestException.class,
                () -> eth.call(
                        callArgumentsParam,
                        blockIdentifierParam
                )
        );
        assertThat(exception.getMessage(), Matchers.containsString("deposit too big"));
        assertNotNull(exception.getRevertData());
        assertArrayEquals(hReturn, exception.getRevertData());
    }

    @Test
    void test_revertedTransactionWithNoRevertDataOrSizeLowerThan4() {
        CallArguments args = new CallArguments();
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.isRevert()).thenReturn(true);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 0,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        List<byte[]> hReturns = Arrays.asList(null, new byte[0], Hex.decode("08"), Hex.decode("08c3"), Hex.decode("08c379"));
        for (byte[] hReturn : hReturns) {
            when(executorResult.getHReturn()).thenReturn(hReturn);

            RskJsonRpcRequestException exception = assertThrows(
                    RskJsonRpcRequestException.class,
                    () -> eth.call(
                            callArgumentsParam,
                            blockIdentifierParam
                    )
            );
            assertArrayEquals(hReturn, exception.getRevertData());
        }
    }

    @Test
    void sendTransactionWithGasLimitTest() {

        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        Transaction tx = TransactionFactoryHelper.createTransaction(args, constants.getChainId(), wallet.getAccount(sender));
        String txExpectedResult = tx.getHash().toJsonString();

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);
//from = "0xa1d21d93a3f827f2325c7d73a9fbb959ea6b3763"
//to = "0xc597a4349e43ba4b6f36aaa90763460c5e7ee29b"
        // Hash of the actual transaction builded inside the sendTransaction
        String txResult = ethModuleTransaction.sendTransaction(TransactionFactoryHelper.toCallArgumentsParam(args));

        assertEquals(txExpectedResult, txResult);
    }

    @Test
    void sendTransactionThrowsErrorOnChainIdValidationTest() {

        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setChainId("" + ((int) constants.getChainId() - 2));

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        Assertions.assertThrows(RskJsonRpcRequestException.class, () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
    }

    @Test
    void sendTransaction_legacyOnChainIdAbove110_isAcceptedWithAOneByteV() {
        Constants constants = spy(Constants.regtest());
        doReturn((byte) 200).when(constants).getChainId();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(TransactionFactoryHelper.createArguments(sender, receiver));

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        TransactionGateway transactionGateway = mock(TransactionGateway.class);

        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, mock(TransactionPool.class), transactionGateway);

        String txHash = assertDoesNotThrow(() -> ethModuleTransaction.sendTransaction(callArgumentsParam));

        assertNotNull(txHash);
        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway).receiveTransaction(captor.capture());
        byte[] wireV = RLP.decodeList(captor.getValue().getEncoded()).get(6).getRLPData();
        assertEquals(1, wireV.length, "the legacy v on the wire must be one byte");
    }

    @Test
    void sendTransaction_whenNoNonceProvided_usesNonceFromPendingState() {
        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // No nonce set — supplier must be invoked
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setNonce(null);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        BigInteger expectedNonce = BigInteger.TEN;

        PendingState pendingState = mock(PendingState.class);
        when(pendingState.getNonce(sender)).thenReturn(expectedNonce);

        TransactionPool transactionPool = mock(TransactionPool.class);
        when(transactionPool.getPendingState()).thenReturn(pendingState);

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);
        ethModuleTransaction.sendTransaction(callArgumentsParam);

        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway).receiveTransaction(captor.capture());
        BigInteger actualNonce = new BigInteger(1, captor.getValue().getNonce());
        assertEquals(expectedNonce, actualNonce);
    }

    @Test
    void sendTransaction_whenNoNonceProvidedAndNonceIsAboveSingleHexDigit_nonceIsCorrect() {
        // Nonce 16 in decimal is "10" in hex. Without a 0x prefix, strHexOrStrNumberToBigInteger
        // treats the string as decimal, so toString(16) would silently produce nonce 10 instead of 16.
        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setNonce(null);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        BigInteger expectedNonce = BigInteger.valueOf(16);

        PendingState pendingState = mock(PendingState.class);
        when(pendingState.getNonce(sender)).thenReturn(expectedNonce);

        TransactionPool transactionPool = mock(TransactionPool.class);
        when(transactionPool.getPendingState()).thenReturn(pendingState);

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);
        ethModuleTransaction.sendTransaction(callArgumentsParam);

        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway).receiveTransaction(captor.capture());
        BigInteger actualNonce = new BigInteger(1, captor.getValue().getNonce());
        assertEquals(expectedNonce, actualNonce);
    }

    @Test
    void sendRawTransactionThrowsErrorOnChainIdValidationTest() {

        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setChainId("" + ((int) constants.getChainId() - 2));

        Transaction tx = TransactionFactoryHelper.createTransaction(args, (byte) ((int) constants.getChainId() - 1), wallet.getAccount(sender));

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);

        String rawData = ByteUtil.toHexString(tx.getEncoded());
        HexDataParam hexDataParam = new HexDataParam(rawData);
        Assertions.assertThrows(RskJsonRpcRequestException.class, () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
    }

    @Test
    void sendRawTransaction_legacyChainIdWithTwoByteV_throwsInvalidParams() {
        // Legacy EIP-155 tx signed for chainId 111: v = 111*2 + 35 + yParity = 257, which needs two bytes.
        String raw = "0xf8638203e801825208947986b3df570230288501eea3d890bd66948c9b790180820101"
                + "a0f2c1c4648c681c5d901bca52fdb1b7ec8148da9f0481bb38bce41c7a46dffa33"
                + "a01d367a76e7eb2e115147a0dc07b47ff4ccc40365f9ac2e146500579d5ea79e76";
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);
        HexDataParam hexDataParam = new HexDataParam(raw);

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
        assertEquals(-32602, ex.getCode());
        assertEquals("Invalid transaction: Signature V is invalid", ex.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendTransaction_type2PriorityFeeAboveMaxFee_throwsInvalidParams() {
        Constants constants = Constants.regtest();
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setGasPrice(null);
        args.setType("0x2");
        args.setChainId("0x21");
        args.setMaxPriorityFeePerGas("0x77359400");
        args.setMaxFeePerGas("0x3b9aca00");

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, mock(TransactionPool.class), transactionGateway);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
        assertEquals(-32602, ex.getCode());
        assertEquals("Invalid transaction: maxPriorityFeePerGas (2000000000) must not exceed maxFeePerGas (1000000000)", ex.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendTransaction_accessListAddressNotHex_throwsInvalidParams() {
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress("0xzz" + "00".repeat(19));
        entry.setStorageKeys(List.of());

        assertSendTransactionInvalidParams("0x1", args -> args.setAccessList(List.of(entry)),
                "Access list entry address must be a 20-byte hex value at index 0");
    }

    @Test
    void sendTransaction_authorizationListRNotHex_throwsInvalidParams() {
        CallArguments.AuthorizationListEntry entry = new CallArguments.AuthorizationListEntry();
        entry.setChainId("0x21");
        entry.setAddress("0x" + "11".repeat(20));
        entry.setNonce("0x0");
        entry.setYParity("0x0");
        entry.setR("0xzz");
        entry.setS("0x1");

        assertSendTransactionInvalidParams("0x4", args -> {
                    args.setGasPrice(null);
                    args.setAuthorizationList(List.of(entry));
                },
                "Authorization list entry r must be hex at index 0");
    }

    private static void assertSendTransactionInvalidParams(
            String type, Consumer<CallArguments> customizer, String expectedMessage) {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        CallArguments args = TransactionFactoryHelper.createArguments(sender, wallet.addAccount());
        args.setType(type);
        args.setChainId("0x21");
        customizer.accept(args);
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(Constants.regtest(), wallet, mock(TransactionPool.class), transactionGateway);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class, () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
        assertEquals(-32602, ex.getCode());
        assertEquals(expectedMessage, ex.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendRawTransaction_highSLegacy_reportsInvalidSignatureNotChainId() {
        // cow, chainId 33, s replaced by n - s (and v parity flipped)
        assertSendRawTransactionError("0xf86380843b9aca00825208940000000000000000000000000000000000001234018066a0f53d18aab36abf06f1a949c41b22e595c238359cee7b21de5f5aca46e5348643a0eeb67fbc51d66da3ac6c08a71e966a662e01e0ac81fc67afa62ac0f1121e378f",
                "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_highSType2_reportsInvalidSignatureNotChainId() {
        assertSendRawTransactionError("0x02f866218001843b9aca008252089400000000000000000000000000000000000012340180c001a0b92e98d144431440978c1979b1e2e6e842a2b7d2df534ca6baca121b4e365f7ea092e0bb82c67746ec8365f618a816cabd337a87104b848488750305f0f4943919",
                "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_type2ChainId200_reportsUnsignedChainId() {
        assertSendRawTransactionError("0x02f86781c88001843b9aca008252089400000000000000000000000000000000000012340180c001a0a048b82d4f92d1c4a4932ae046ad260993c345f96959432901d6b179f093befda07e84f07e2eb801b997baabfd57e47c318410c409ce6398118a367d1f8b34fcab",
                "Invalid chainId: 200");
    }

    @Test
    void sendRawTransaction_legacyWrongChainId_stillReportsChainId() {
        assertSendRawTransactionError("0xf86380843b9aca00825208940000000000000000000000000000000000001234018061a00245b6b834cbe95175953c8483b0685483faae336fc854c2a402a31ff82c1407a02a2661345258c3b86a913ce1c2af60b005a9be82d5848037276acf3472d21a3f",
                "Invalid chainId: 31");
    }

    @Test
    void sendRawTransaction_highSAndWrongChain_reportsInvalidSignature() {
        // chainId 31 (wrong for regtest) AND s > n/2: the signature problem is reported first
        Transaction tx = Transaction.builder()
                .nonce(new byte[]{1}).gasPrice(BigInteger.valueOf(1_000_000_000L)).gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new RskAddress(new byte[20])).value(BigInteger.ONE).chainId((byte) 31).build();
        tx.sign(ECKey.fromPrivate(BigInteger.ONE).getPrivKeyBytes());
        ECDSASignature sig = tx.getSignature();
        BigInteger highS = Constants.getSECP256K1N().subtract(sig.getS());
        tx.setSignature(new ECDSASignature(sig.getR(), highS, sig.getV() == 27 ? (byte) 28 : (byte) 27));
        assertSendRawTransactionError("0x" + Hex.toHexString(tx.getEncoded()),
                "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_legacyGasLimitEncodedEmpty_reportsMissingParameterBeforeChainId() {
        Transaction tx = new Transaction(
                new byte[]{1},
                Coin.valueOf(1_000_000_000L),
                new byte[0],
                new RskAddress(new byte[20]),
                Coin.valueOf(1L),
                null,
                (byte) 31,
                false,
                TransactionTypePrefix.legacy(),
                null,
                null,
                null,
                null);
        tx.sign(ECKey.fromPrivate(BigInteger.ONE).getPrivKeyBytes());
        assertSendRawTransactionError("0x" + Hex.toHexString(tx.getEncoded()),
                "Missing parameter, gasPrice, gas or value");
    }

    @Test
    void sendRawTransaction_legacyGasLimitEncoded_reachesTransactionGateway() {
        Constants constants = Constants.regtest();
        Transaction tx = Transaction.builder()
                .nonce(new byte[]{1}).gasPrice(BigInteger.valueOf(1_000_000_000L)).gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new RskAddress(new byte[20])).value(BigInteger.ONE).chainId(constants.getChainId()).build();
        tx.sign(ECKey.fromPrivate(BigInteger.ONE).getPrivKeyBytes());
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class)))
                .thenReturn(TransactionPoolAddResult.okPendingTransaction(tx));
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                constants, new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);

        String hash = ethModuleTransaction.sendRawTransaction(new HexDataParam("0x" + Hex.toHexString(tx.getEncoded())));

        assertEquals(tx.getHash().toJsonString(), hash);
        verify(transactionGateway).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendRawTransaction_highS_reportsInvalidSignature() {
        Transaction tx = signedLegacyTransaction(Constants.regtest().getChainId());
        ECDSASignature signature = tx.getSignature();
        byte flippedV = signature.getV() == 27 ? (byte) 28 : (byte) 27;
        replaceSignature(tx, signature.getR(), SECP256K1N.subtract(signature.getS()), flippedV);

        assertSendRawTransactionRejected(tx, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_sEqualToCurveOrder_reportsInvalidSignature() {
        Transaction tx = signedLegacyTransaction(Constants.regtest().getChainId());
        ECDSASignature signature = tx.getSignature();
        replaceSignature(tx, signature.getR(), SECP256K1N, signature.getV());

        assertSendRawTransactionRejected(tx, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_zeroR_reportsInvalidSignature() {
        assertSendRawTransactionRejected(ZeroSignatureComponentTransactions.ZERO_R_HEX, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_zeroS_reportsInvalidSignature() {
        assertSendRawTransactionRejected(ZeroSignatureComponentTransactions.ZERO_S_HEX, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_validSignatureWrongChainId_reportsInvalidChainId() {
        Transaction tx = signedLegacyTransaction((byte) 31);

        assertSendRawTransactionRejected(tx, "Invalid chainId: 31");
    }

    @Test
    void sendRawTransaction_badSignatureAndWrongChainId_reportsInvalidSignature() {
        Transaction tx = signedLegacyTransaction((byte) 31);
        ECDSASignature signature = tx.getSignature();
        replaceSignature(tx, signature.getR(), SECP256K1N, signature.getV());

        assertSendRawTransactionRejected(tx, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_unsigned_reportsInvalidSignature() {
        Transaction tx = unsignedLegacyTransaction((byte) 0);

        assertSendRawTransactionRejected(tx, "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_validSignatureAndChainId_isAdded() {
        Transaction tx = signedLegacyTransaction(Constants.regtest().getChainId());
        TransactionPoolAddResult added = mock(TransactionPoolAddResult.class);
        when(added.transactionsWereAdded()).thenReturn(true);
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(added);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);

        String hash = ethModuleTransaction.sendRawTransaction(new HexDataParam(ByteUtil.toHexString(tx.getEncoded())));

        assertEquals(tx.getHash().toJsonString(), hash);
        verify(transactionGateway).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendRawTransaction_truncatedRlp_reportsInvalidInput() {
        // list header announces 95 bytes, one follows
        assertSendRawTransactionError("0xf85f80",
                "Invalid input: The RLP byte array doesn't have enough space to hold an element with the specified length");
    }

    @Test
    void sendRawTransaction_sixFieldLegacy_reportsInvalidParams() {
        // legacy fields without v, r and s
        assertSendRawTransactionError("0xdc80018252089400000000000000000000000000000000000000aa0180",
                "Invalid transaction: Legacy-format transaction must have exactly 9 elements");
    }

    @Test
    void sendRawTransaction_tenFieldLegacy_reportsInvalidParams() {
        // legacy fields plus four one-byte fields
        assertSendRawTransactionError("0xe080018252089400000000000000000000000000000000000000aa018001010101",
                "Invalid transaction: Legacy-format transaction must have exactly 9 elements");
    }

    @Test
    void sendRawTransaction_rEqualToCurveOrder_reportsInvalidSignature() {
        // chainId 33, r = n (secp256k1 order): out of range [1, n - 1]
        assertSendRawTransactionError("0xf85f80018252089400000000000000000000000000000000000000aa018065"
                        + "a0fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364141"
                        + "a0455260f1987677b1c28f3b5ec5271593f01f338c59389e7306d42baa6ac2c389",
                "Invalid transaction signature");
    }

    @Test
    void sendRawTransaction_recoveryThrowsInsideAdmission_isNotReportedAsInvalidParams() throws SignatureException {
        // Bouncy Castle throws for an r that is not a curve point (r = n - 1 here); the answer stays as on master
        Secp256k1Service bc = mock(Secp256k1Service.class);
        when(bc.signatureToKey(any(), any())).thenThrow(new IllegalArgumentException("Invalid point compression"));
        TransactionGateway gateway = poolLikeGateway(tx -> {
            tx.getSender(new ReceivedTxSignatureCache());
            return TransactionPoolAddResult.okPendingTransaction(tx);
        });

        IllegalArgumentException e = sendRawWith(IllegalArgumentException.class, bc, gateway, R_NOT_ON_CURVE_TX);
        assertEquals("Invalid point compression", e.getMessage());
        verify(bc, times(1)).signatureToKey(any(), any());
    }

    @Test
    void sendRawTransaction_nodeFaultBeforeRecovery_doesNotRecover() {
        Secp256k1Service secp = mock(Secp256k1Service.class);
        TransactionGateway gateway = poolLikeGateway(tx -> {
            throw new IllegalArgumentException("The trie with root 0xabc is missing in this store");
        });

        IllegalArgumentException e = sendRawWith(IllegalArgumentException.class, secp, gateway, R_NOT_ON_CURVE_TX);
        assertEquals("The trie with root 0xabc is missing in this store", e.getMessage());
        verifyNoInteractions(secp);
    }

    @Test
    void sendRawTransaction_poolRecoveredNullSender_reportsPoolError() throws SignatureException {
        // the native backend yields no key, and the pool refuses the null sender as an unknown account
        Secp256k1Service nativeLib = mock(Secp256k1Service.class);
        when(nativeLib.signatureToKey(any(), any())).thenThrow(new SignatureException("Could not recover public key"));
        TransactionGateway gateway = poolLikeGateway(tx -> {
            tx.getSender(new ReceivedTxSignatureCache());
            return TransactionPoolAddResult.withError("the sender account doesn't exist");
        });

        RskJsonRpcRequestException e = sendRawWith(RskJsonRpcRequestException.class, nativeLib, gateway, R_NOT_ON_CURVE_TX);
        assertEquals(-32010, e.getCode());
        assertEquals("the sender account doesn't exist", e.getMessage());
    }

    @Test
    void sendRawTransaction_refusedBeforeRecovery_doesNotRecover() throws SignatureException {
        Secp256k1Service secp = mock(Secp256k1Service.class);
        when(secp.signatureToKey(any(), any())).thenReturn(ECKey.fromPrivate(BigInteger.ONE));
        TransactionGateway gateway = poolLikeGateway(
                tx -> TransactionPoolAddResult.withError("pending transaction with same hash already exists"));

        RskJsonRpcRequestException e = sendRawWith(RskJsonRpcRequestException.class, secp, gateway, R_NOT_ON_CURVE_TX);
        assertEquals(-32010, e.getCode());
        assertEquals("pending transaction with same hash already exists", e.getMessage());
        verifyNoInteractions(secp);
    }

    @Test
    void sendRawTransaction_nodeFaultAfterRecovery_doesNotRecoverAgain() throws SignatureException {
        Secp256k1Service secp = mock(Secp256k1Service.class);
        when(secp.signatureToKey(any(), any())).thenReturn(ECKey.fromPrivate(BigInteger.ONE));
        TransactionGateway gateway = poolLikeGateway(tx -> {
            tx.getSender(new ReceivedTxSignatureCache());
            throw new IllegalArgumentException("The trie with root 0xabc is missing in this store");
        });
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), gateway);

        try (MockedStatic<Secp256k1> secp256k1 = mockStatic(Secp256k1.class)) {
            secp256k1.when(Secp256k1::getInstance).thenReturn(secp);
            HexDataParam hexDataParam = new HexDataParam(R_NOT_ON_CURVE_TX);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
            assertEquals("The trie with root 0xabc is missing in this store", e.getMessage());
        }
        verify(secp, times(1)).signatureToKey(any(), any());
    }

    @Test
    void sendRawTransaction_poolFailsWithIllegalArgument_isNotReportedAsInvalidParams() {
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class)))
                .thenThrow(new IllegalArgumentException("The trie with root 0xabc is missing in this store"));
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);
        HexDataParam hexDataParam = new HexDataParam("0x" + Hex.toHexString(signedRegtestTransaction().getEncoded()));

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
        assertEquals("The trie with root 0xabc is missing in this store", e.getMessage());
    }

    @Test
    void sendRawTransaction_bestBlockStateMissing_isNotReportedAsInvalidParams(@TempDir Path tmp) {
        try (RskTestContext ctx = new RskTestContext(tmp, "--regtest")) {
            RskSystemProperties rskConfig = ctx.getRskSystemProperties();
            RepositoryLocator emptyStore = new RepositoryLocator(new TrieStoreImpl(new HashMapDB()),
                    new StateRootHandler(rskConfig.getActivationConfig(), new StateRootsStoreImpl(new HashMapDB())));
            TransactionPoolImpl pool = new TransactionPoolImpl(rskConfig, emptyStore, ctx.getBlockStore(),
                    ctx.getBlockFactory(), ctx.getCompositeEthereumListener(), ctx.getTransactionExecutorFactory(),
                    ctx.getReceivedTxSignatureCache(), 10, 100, mock(TxQuotaChecker.class), mock(GasPriceTracker.class));
            pool.setBestBlock(ctx.getBlockchain().getBestBlock());
            EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(rskConfig.getNetworkConstants(),
                    new Wallet(new HashMapDB()), pool, new TransactionGateway(mock(ChannelManager.class), pool));
            HexDataParam hexDataParam = new HexDataParam("0x" + Hex.toHexString(signedRegtestTransaction().getEncoded()));

            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
            assertTrue(e.getMessage().endsWith("is missing in this store"), e.getMessage());
        }
    }

    // chainId 33, r = n - 1: in range, but not the x coordinate of a curve point
    private static final String R_NOT_ON_CURVE_TX = "0xf85f80018252089400000000000000000000000000000000000000aa018065"
            + "a0fffffffffffffffffffffffffffffffebaaedce6af48a03bbfd25e8cd0364140"
            + "a0455260f1987677b1c28f3b5ec5271593f01f338c59389e7306d42baa6ac2c389";

    private static TransactionGateway poolLikeGateway(Function<Transaction, TransactionPoolAddResult> pool) {
        TransactionGateway gateway = mock(TransactionGateway.class);
        when(gateway.receiveTransaction(any(Transaction.class))).thenAnswer(inv -> pool.apply(inv.getArgument(0)));
        return gateway;
    }

    private static <T extends Throwable> T sendRawWith(Class<T> expected, Secp256k1Service secp, TransactionGateway gateway,
                                                       String rawHex) {
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), gateway);
        HexDataParam hexDataParam = new HexDataParam(rawHex);
        try (MockedStatic<Secp256k1> secp256k1 = mockStatic(Secp256k1.class)) {
            secp256k1.when(Secp256k1::getInstance).thenReturn(secp);
            return assertThrows(expected, () -> ethModuleTransaction.sendRawTransaction(hexDataParam));
        }
    }

    private static Transaction signedRegtestTransaction() {
        Transaction tx = Transaction.builder()
                .nonce(new byte[]{1}).gasPrice(BigInteger.valueOf(1_000_000_000L)).gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(new RskAddress(new byte[20])).value(BigInteger.ONE)
                .chainId(Constants.regtest().getChainId()).build();
        tx.sign(ECKey.fromPrivate(BigInteger.ONE).getPrivKeyBytes());
        return tx;
    }

    private static void assertSendRawTransactionError(String rawHex, String expectedMessage) {
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        // accept anything, so a missing check shows up as "nothing thrown"
        when(transactionGateway.receiveTransaction(any(Transaction.class)))
                .thenAnswer(inv -> TransactionPoolAddResult.okPendingTransaction(inv.getArgument(0)));
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);

        RskJsonRpcRequestException e = Assertions.assertThrows(RskJsonRpcRequestException.class,
                () -> ethModuleTransaction.sendRawTransaction(new HexDataParam(rawHex)));
        assertEquals(-32602, e.getCode());
        assertEquals(expectedMessage, e.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    private static Transaction unsignedLegacyTransaction(byte chainId) {
        return Transaction.builder()
                .nonce(BigInteger.ONE)
                .gasPrice(BigInteger.valueOf(1_000_000_000L))
                .gasLimit(BigInteger.valueOf(21_000))
                .receiveAddress(new RskAddress("0x0000000000000000000000000000000000001234"))
                .value(BigInteger.ONE)
                .chainId(chainId)
                .build();
    }

    private static Transaction signedLegacyTransaction(byte chainId) {
        Transaction tx = unsignedLegacyTransaction(chainId);
        tx.sign(ECKey.fromPrivate(BigInteger.valueOf(0xC0FFEE)).getPrivKeyBytes());
        return tx;
    }

    private static void replaceSignature(Transaction tx, BigInteger r, BigInteger s, byte v) {
        tx.setSignature(new ECDSASignature(r, s, v));
    }

    private static void assertSendRawTransactionRejected(Transaction tx, String expectedMessage) {
        assertSendRawTransactionRejected(ByteUtil.toHexString(tx.getEncoded()), expectedMessage);
    }

    private static void assertSendRawTransactionRejected(String rawTransactionHex, String expectedMessage) {
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), new Wallet(new HashMapDB()), mock(TransactionPool.class), transactionGateway);
        HexDataParam rawData = new HexDataParam(rawTransactionHex);

        RskJsonRpcRequestException e = assertThrows(RskJsonRpcRequestException.class,
                () -> ethModuleTransaction.sendRawTransaction(rawData));

        assertEquals(-32602, e.getCode());
        assertEquals(expectedMessage, e.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    @Test
    void sendTransaction_pendingStateLookupFails_isNotReportedAsInvalidParams() {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        CallArguments args = TransactionFactoryHelper.createArguments(sender, wallet.addAccount());
        args.setNonce(null);
        TransactionPool transactionPool = mock(TransactionPool.class);
        when(transactionPool.getPendingState()).thenThrow(new IllegalArgumentException("The trie with root 0xabc is missing in this store"));
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(Constants.regtest(), wallet, transactionPool, mock(TransactionGateway.class));
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        assertThrows(IllegalArgumentException.class, () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
    }

    @Test
    void sendTransaction_poolFailsWithIllegalArgument_isNotReportedAsInvalidParams() {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        CallArguments args = TransactionFactoryHelper.createArguments(sender, wallet.addAccount());
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenThrow(new IllegalArgumentException("The trie with root 0xabc is missing in this store"));
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(Constants.regtest(), wallet, mock(TransactionPool.class), transactionGateway);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        assertThrows(IllegalArgumentException.class, () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
    }

    @Test
    void sendTransaction_invalidSenderAccount_throwsRskJsonRpcRequestException() {
        // Given
        Constants constants = Constants.regtest();
        Wallet wallet = new Wallet(new HashMapDB());
        TransactionPool transactionPoolMock = mock(TransactionPool.class);
        TransactionGateway transactionGatewayMock = mock(TransactionGateway.class);

        CallArguments argsMock = mock(CallArguments.class);
        RskAddress addressFrom = new RskAddress(new ECKey().getAddress());
        doReturn(addressFrom.toJsonString()).when(argsMock).getFrom(); // Address not in wallet

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPoolMock, transactionGatewayMock);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(argsMock);
        // Then
        try {
            ethModuleTransaction.sendTransaction(callArgumentsParam);
            fail("RskJsonRpcRequestException should be thrown");
        } catch (RskJsonRpcRequestException ex) {
            assertEquals("Could not find account for address: " + addressFrom.toJsonString(), ex.getMessage());
        }
    }

    @Test
    void chainId() {
        BridgeSupportFactory bridgeSupportFactoryMock = mock(BridgeSupportFactory.class);
        EthModule eth = new EthModule(
                mock(BridgeConstants.class),
                (byte) 33,
                mock(Blockchain.class),
                mock(ReversibleTransactionExecutor.class),
                mock(ExecutionBlockRetriever.class),
                mock(RepositoryLocator.class),
                mock(EthModuleWallet.class),
                mock(EthModuleTransaction.class),
                mock(BridgeSupportFactory.class),
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactoryMock, signatureCache),
                false,
                mock(DefaultStateOverrideApplier.class)
        );
        assertThat(eth.chainId(), is("0x21"));
    }

    @Test
    void whenExecuteCallWithDataParameter_callExecutorWithData() {
        CallArguments args = new CallArguments();
        args.setData(TEST_DATA);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");

        eth.call(callArgumentsParam, blockIdentifierParam);

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(executor, times(1))
                .executeTransactionAtBlock(eq(block), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getData()), paramsCaptor.getValue().data());
    }

    @Test
    void whenExecuteCallWithInputParameter_callExecutorWithInput() {
        CallArguments args = new CallArguments();
        args.setInput(TEST_DATA);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");

        eth.call(callArgumentsParam, blockIdentifierParam);

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(executor, times(1))
                .executeTransactionAtBlock(eq(block), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getInput()), paramsCaptor.getValue().data());
    }

    @Test
    void whenExecuteCallWithInputAndDataParameters_callExecutorWithInput() {
        CallArguments args = new CallArguments();
        args.setData(TEST_DATA);
        args.setInput(TEST_DATA);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest"))
                .thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        byte[] hReturn = HexUtils.stringToByteArray("hello");
        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.getHReturn())
                .thenReturn(hReturn);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionAtBlock(eq(block), any(), any()))
                .thenReturn(executorResult);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                (byte) 1,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);


        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam blockIdentifierParam = new BlockIdentifierParam("latest");

        eth.call(callArgumentsParam, blockIdentifierParam);

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(executor, times(1))
                .executeTransactionAtBlock(eq(block), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getInput()), paramsCaptor.getValue().data());
    }

    @Test
    void whenExecuteEstimateGasWithDataParameter_callExecutorWithData() {
        CallArguments args = new CallArguments();
        args.setData(TEST_DATA);
        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        Blockchain blockchain = mock(Blockchain.class);

        ProgramResult executorResult = mock(ProgramResult.class);
        TransactionExecutor transactionExecutor = mock(TransactionExecutor.class);
        when(transactionExecutor.getResult())
                .thenReturn(executorResult);

        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);
        when(reversibleTransactionExecutor.estimateGas(eq(block), any(), any(), any()))
                .thenReturn(transactionExecutor);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        eth.estimateGas(callArgumentsParam, new BlockIdentifierParam("latest"));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(reversibleTransactionExecutor, times(1))
                .estimateGas(eq(block), any(), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getData()), paramsCaptor.getValue().data());
    }

    @Test
    void testwhenExecuteEstimateGasWithDataParameter_callExecutorWithData() {
        CallArguments args = new CallArguments();
        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        Blockchain blockchain = mock(Blockchain.class);

        ProgramResult executorResult = mock(ProgramResult.class);
        when(executorResult.isRevert()).thenReturn(true);
        TransactionExecutor transactionExecutor = mock(TransactionExecutor.class);
        when(transactionExecutor.getResult())
                .thenReturn(executorResult);

        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);
        when(reversibleTransactionExecutor.estimateGas(eq(block), any(), any(), any()))
                .thenReturn(transactionExecutor);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class, () -> {
            eth.estimateGas(callArgumentsParam, new BlockIdentifierParam("latest"));
        });
        assertThat(exception.getMessage(), Matchers.containsString("transaction reverted"));
    }

    @Test
    void whenExecuteEstimateGasWithInputParameter_callExecutorWithInput() {
        CallArguments args = new CallArguments();
        args.setInput(TEST_DATA);
        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        Blockchain blockchain = mock(Blockchain.class);

        ProgramResult executorResult = mock(ProgramResult.class);
        TransactionExecutor transactionExecutor = mock(TransactionExecutor.class);
        when(transactionExecutor.getResult())
                .thenReturn(executorResult);

        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);
        when(reversibleTransactionExecutor.estimateGas(eq(block), any(), any(), any()))
                .thenReturn(transactionExecutor);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        eth.estimateGas(callArgumentsParam, new BlockIdentifierParam("latest"));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(reversibleTransactionExecutor, times(1))
                .estimateGas(eq(block), any(), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getInput()), paramsCaptor.getValue().data());
    }

    @Test
    void whenExecuteEstimateGasWithInputAndDataParameters_callExecutorWithInput() {
        CallArguments args = new CallArguments();
        args.setData(TEST_DATA);
        args.setInput(TEST_DATA);
        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        Blockchain blockchain = mock(Blockchain.class);

        ProgramResult executorResult = mock(ProgramResult.class);
        TransactionExecutor transactionExecutor = mock(TransactionExecutor.class);
        when(transactionExecutor.getResult())
                .thenReturn(executorResult);

        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);
        when(reversibleTransactionExecutor.estimateGas(eq(block), any(), any(), any()))
                .thenReturn(transactionExecutor);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        eth.estimateGas(callArgumentsParam, new BlockIdentifierParam("latest"));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> paramsCaptor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(reversibleTransactionExecutor, times(1))
                .estimateGas(eq(block), any(), any(), paramsCaptor.capture());
        assertArrayEquals(HexUtils.strHexOrStrNumberToByteArray(args.getInput()), paramsCaptor.getValue().data());
    }

    @Test
    void whenExecuteSendTransactionWithDataParameter_callExecutorWithData() {
        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setData(TEST_DATA);

        String expectedDataValue = args.getData().substring(2);

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        ethModuleTransaction.sendTransaction(callArgumentsParam);

        ArgumentCaptor<Transaction> transactionCaptor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway, times(1))
                .receiveTransaction(transactionCaptor.capture());
        assertArrayEquals(Hex.decode(expectedDataValue), transactionCaptor.getValue().getData());
    }

    @Test
    void whenExecuteSendTransactionWithInputParameter_callExecutorWithInput() {
        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setInput(TEST_DATA);

        String expectedDataValue = args.getInput().substring(2);

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        ethModuleTransaction.sendTransaction(callArgumentsParam);

        ArgumentCaptor<Transaction> transactionCaptor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway, times(1))
                .receiveTransaction(transactionCaptor.capture());
        assertArrayEquals(Hex.decode(expectedDataValue), transactionCaptor.getValue().getData());
    }

    @Test
    void whenExecuteSendTransactionWithInputAndDataParameters_callExecutorWithInput() {
        Constants constants = Constants.regtest();

        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        RskAddress receiver = wallet.addAccount();

        // Hash of the expected transaction
        CallArguments args = TransactionFactoryHelper.createArguments(sender, receiver);
        args.setData(TEST_DATA);
        args.setInput(TEST_DATA);

        String expectedDataValue = args.getInput().substring(2);

        TransactionPoolAddResult transactionPoolAddResult = mock(TransactionPoolAddResult.class);
        when(transactionPoolAddResult.transactionsWereAdded()).thenReturn(true);

        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(transactionPoolAddResult);

        TransactionPool transactionPool = mock(TransactionPool.class);

        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(constants, wallet, transactionPool, transactionGateway);

        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        ethModuleTransaction.sendTransaction(callArgumentsParam);

        ArgumentCaptor<Transaction> transactionCaptor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway, times(1))
                .receiveTransaction(transactionCaptor.capture());
        assertArrayEquals(Hex.decode(expectedDataValue), transactionCaptor.getValue().getData());
    }

    @Test
    void testEthPendingTransactionsWithNoTransactions() {
        EthModuleWallet ethModuleWalletMock = mock(EthModuleWallet.class);
        TransactionPool transactionPoolMock = mock(TransactionPool.class);
        when(transactionPoolMock.getPendingTransactions()).thenReturn(Collections.emptyList());

        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        Blockchain blockchain = mock(Blockchain.class);

        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule ethModule  = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                ethModuleWalletMock,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        List<Transaction> result = ethModule.ethPendingTransactions();

        assertTrue(result.isEmpty(), "Expected no transactions");
    }

    @Test
    void pendingTransactionsWithMultipleManagedAccounts() {
        Wallet wallet = mock(Wallet.class);
        TransactionPool transactionPoolMock = mock(TransactionPool.class);
        EthModuleWalletEnabled ethModuleWallet = new EthModuleWalletEnabled(wallet, transactionPoolMock, signatureCache);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        Blockchain blockchain = mock(Blockchain.class);
        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule ethModule = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                ethModuleWallet,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        Transaction mockTransaction1 = createMockTransaction("0x63a15ed8c3b83efc744f2e0a7824a00846c21860");
        Transaction mockTransaction2 = createMockTransaction( "0xa3a15ed8c3b83efc744f2e0a7824a00846c21860");
        Transaction mockTransaction3 = createMockTransaction( "0xb3a15ed8c3b83efc744f2e0a7824a00846c21860");
        List<Transaction> allTransactions = Arrays.asList(mockTransaction1, mockTransaction2, mockTransaction3);

        when(transactionPoolMock.getPendingTransactions()).thenReturn(allTransactions);
        when(ethModuleWallet.accounts()).thenReturn(new String[]{"0x63a15ed8c3b83efc744f2e0a7824a00846c21860", "0xa3a15ed8c3b83efc744f2e0a7824a00846c21860"});

        List<Transaction> result = ethModule.ethPendingTransactions();

        assertEquals(2, result.size(), "Expected only transactions from managed accounts");
    }

    @Test
    void pendingTransactionsWithNoManagedAccounts() {
        Wallet wallet = mock(Wallet.class);
        TransactionPool transactionPoolMock = mock(TransactionPool.class);
        EthModuleWalletEnabled ethModuleWallet = new EthModuleWalletEnabled(wallet, transactionPoolMock, signatureCache);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        Blockchain blockchain = mock(Blockchain.class);
        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule ethModule = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                ethModuleWallet,
                null,
                new BridgeSupportFactory(null, null, null, signatureCache),
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        Transaction mockTransaction1 = createMockTransaction("0x63a15ed8c3b83efc744f2e0a7824a00846c21860");
        Transaction mockTransaction2 = createMockTransaction("0x13a15ed8c3b83efc744f2e0a7824a00846c21860");
        List<Transaction> allTransactions = Arrays.asList(mockTransaction1, mockTransaction2);

        when(transactionPoolMock.getPendingTransactions()).thenReturn(allTransactions);
        when(ethModuleWallet.accounts()).thenReturn(new String[]{});

        List<Transaction> result = ethModule.ethPendingTransactions();

        assertTrue(result.isEmpty(), "Expected no transactions as there are no managed accounts");
    }

    @Test
    void pendingTransactionsWithWalletDisabled() {
        EthModuleWalletDisabled ethModuleWallet = new EthModuleWalletDisabled();
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        Blockchain blockchain = mock(Blockchain.class);
        ReversibleTransactionExecutor reversibleTransactionExecutor = mock(ReversibleTransactionExecutor.class);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule ethModule = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                blockchain,
                reversibleTransactionExecutor,
                retriever,
                mock(RepositoryLocator.class),
                ethModuleWallet,
                null,
                new BridgeSupportFactory(null, null, null, signatureCache),
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        List<Transaction> result = ethModule.ethPendingTransactions();

        assertTrue(result.isEmpty(), "Expected no transactions as wallet is disabled");
    }

    @Test
    void call_type4WithStateOverride_usesSnapshotAndPreservesTypedParams() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");
        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(new byte[0]);

        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());

        CallArguments.AccessListEntry accessListEntry = new CallArguments.AccessListEntry();
        accessListEntry.setAddress(to.toJsonString());
        accessListEntry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        List<CallArguments.AccessListEntry> accessList = List.of(accessListEntry);
        args.setAccessList(accessList);

        AccountOverride accountOverride = new AccountOverride(to);

        accountOverride.setBalance(BigInteger.valueOf(100_000));

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);

        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        RepositorySnapshot snapshot = new MutableRepository(new TrieStoreImpl(new HashMapDB()), new Trie());
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);

        ProgramResult result = mock(ProgramResult.class);
        when(result.getHReturn()).thenReturn(new byte[0]);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);

        when(executor.executeTransactionOnSnapshot(any(), eq(block), any(), any(), any())).thenReturn(result);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);
        EthModule eth = new EthModule(
                        null,
                        Constants.REGTEST_CHAIN_ID,
                        null,
                        executor,
                        retriever,
                        repositoryLocator,
                        null,
                        null,
                        bridgeSupportFactory,
                        config.getGasEstimationCap(),
                        config.getCallGasCap(),
                        config.getActivationConfig(),
                        new PrecompiledContracts(
                                config,
                                bridgeSupportFactory,
                                signatureCache),
                        true,
                        new DefaultStateOverrideApplier(
                                config.getActivationConfig()));


        eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"), List.of(accountOverride));
        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> captor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);

        verify(executor).executeTransactionOnSnapshot(any(), eq(block), any(), any(), captor.capture());
        verify(executor, never()).executeTransactionAtBlock(any(), any(), any());

        ReversibleTransactionExecutor.ReversibleTransactionParams params = captor.getValue();

        assertAll(
                () -> assertEquals(TransactionType.TYPE_4, params.type()),
                () -> assertEquals(Constants.REGTEST_CHAIN_ID, params.chainId()),
                () -> assertArrayEquals(AccessListCodec.encodeAccessList(accessList), params.accessListBytes()),
                () -> assertArrayEquals(new byte[]{0x0a}, params.maxPriorityFeePerGas()),
                () -> assertArrayEquals(new byte[]{0x64}, params.maxFeePerGas()),
                () -> assertNotNull(params.authorizationList()),
                () -> assertEquals(1, params.authorizationList().size())
        );
    }

    @Test
    void call_type2WithStateOverride_usesSnapshotAndPreservesTypedParams() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");

        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress(to.toJsonString());
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        List<CallArguments.AccessListEntry> accessList = List.of(entry);

        CallArguments args = new CallArguments();
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());
        args.setGas("0x100000");
        args.setMaxPriorityFeePerGas("0x2");
        args.setMaxFeePerGas("0x5");
        args.setAccessList(accessList);

        AccountOverride accountOverride = new AccountOverride(to);
        accountOverride.setBalance(BigInteger.valueOf(100_000));

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);

        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        RepositorySnapshot snapshot = new MutableRepository(new TrieStoreImpl(new HashMapDB()), new Trie());
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);

        ProgramResult result = mock(ProgramResult.class);
        when(result.getHReturn()).thenReturn(new byte[0]);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.executeTransactionOnSnapshot(any(), eq(block), any(), any(), any())).thenReturn(result);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);
        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                null,
                executor,
                retriever,
                repositoryLocator,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                true,
                new DefaultStateOverrideApplier(config.getActivationConfig()));

        eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"), List.of(accountOverride));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> captor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);

        verify(executor).executeTransactionOnSnapshot(any(), eq(block), any(), any(), captor.capture());
        verify(executor, never()).executeTransactionAtBlock(any(), any(), any());

        ReversibleTransactionExecutor.ReversibleTransactionParams params = captor.getValue();

        assertAll(
                () -> assertEquals(TransactionType.TYPE_2, params.type()),
                () -> assertEquals(Constants.REGTEST_CHAIN_ID, params.chainId()),
                () -> assertArrayEquals(AccessListCodec.encodeAccessList(accessList), params.accessListBytes()),
                () -> assertArrayEquals(new byte[]{0x02}, params.maxPriorityFeePerGas()),
                () -> assertArrayEquals(new byte[]{0x05}, params.maxFeePerGas()),
                () -> assertTrue(params.authorizationList().isEmpty())
        );
    }

    @Test
    void estimateGas_type4_preservesAllTypedTransactionParams() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");

        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress(to.toJsonString());
        entry.setStorageKeys(List.of("0x" + "0".repeat(63) + "1"));
        List<CallArguments.AccessListEntry> accessList = List.of(entry);

        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(new byte[0]);
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());
        args.setMaxPriorityFeePerGas("0x3");
        args.setMaxFeePerGas("0x9");
        args.setAccessList(accessList);

        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);

        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);

        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        RepositorySnapshot snapshot = mock(RepositorySnapshot.class);
        when(repositoryLocator.snapshotAt(any())).thenReturn(snapshot);

        ProgramResult programResult = mock(ProgramResult.class);
        TransactionExecutor transactionExecutor = mock(TransactionExecutor.class);
        when(transactionExecutor.getResult()).thenReturn(programResult);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        when(executor.estimateGas(eq(block), any(), eq(snapshot), any())).thenReturn(transactionExecutor);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                mock(Blockchain.class),
                executor,
                retriever,
                repositoryLocator,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        eth.estimateGas(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> captor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);
        verify(executor).estimateGas(eq(block), any(), eq(snapshot), captor.capture());

        ReversibleTransactionExecutor.ReversibleTransactionParams params = captor.getValue();

        assertAll(
                () -> assertEquals(TransactionType.TYPE_4, params.type()),
                () -> assertEquals(Constants.REGTEST_CHAIN_ID, params.chainId()),
                () -> assertArrayEquals(AccessListCodec.encodeAccessList(accessList), params.accessListBytes()),
                () -> assertArrayEquals(new byte[]{0x03}, params.maxPriorityFeePerGas()),
                () -> assertArrayEquals(new byte[]{0x09}, params.maxFeePerGas()),
                () -> assertNotNull(params.authorizationList()),
                () -> assertEquals(1, params.authorizationList().size())
        );
    }

    @Test
    void call_maxPriorityHigherThanMaxFee_rejects() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");

        CallArguments args = new CallArguments();
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());
        args.setMaxPriorityFeePerGas("0xa");
        args.setMaxFeePerGas("0x5");

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        RskJsonRpcRequestException exception = assertThrows(
                RskJsonRpcRequestException.class,
                () -> eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest")));

        assertEquals(-32602, exception.getCode());

        verify(executor, never()).executeTransactionAtBlock(any(), any(), any());
        verify(executor, never()).executeTransactionOnSnapshot(any(), any(), any(), any(), any());
    }

    @Test
    void call_accessListAddressNotHex_throwsInvalidParams() {
        CallArguments.AccessListEntry entry = new CallArguments.AccessListEntry();
        entry.setAddress("0xzz" + "00".repeat(19));
        entry.setStorageKeys(List.of());

        CallArguments args = new CallArguments();
        args.setFrom(TestUtils.generateAddress("from").toJsonString());
        args.setTo(TestUtils.generateAddress("to").toJsonString());
        args.setAccessList(List.of(entry));

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                null,
                executor,
                retriever,
                mock(RepositoryLocator.class),
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);

        RskJsonRpcRequestException exception = assertThrows(
                RskJsonRpcRequestException.class,
                () -> eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest")));

        assertEquals(-32602, exception.getCode());
        assertEquals("Access list entry address must be a 20-byte hex value at index 0", exception.getMessage());

        verify(executor, never()).executeTransactionAtBlock(any(), any(), any());
        verify(executor, never()).executeTransactionOnSnapshot(any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource({
            "call, yParity, 0x100, Authorization y_parity must fit in a single byte at index 0",
            "call, nonce, 0x010000000000000000, Authorization nonce must be less than 2^64 at index 0",
            "call, chainId, -1, Authorization list entry chainId must not be negative at index 0",
            "call, nonce, -1, Authorization list entry nonce must not be negative at index 0",
            "estimateGas, yParity, 0x100, Authorization y_parity must fit in a single byte at index 0",
            "estimateGas, nonce, 0x010000000000000000, Authorization nonce must be less than 2^64 at index 0",
            "estimateGas, chainId, -1, Authorization list entry chainId must not be negative at index 0",
            "estimateGas, nonce, -1, Authorization list entry nonce must not be negative at index 0",
    })
    void callAndEstimateGas_invalidAuthorizationEntry_throwsInvalidParams(
            String method, String field, String value, String expectedMessage) {
        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(new byte[0]);
        args.setFrom(TestUtils.generateAddress("from").toJsonString());
        args.setAuthorizationList(List.of(authorizationEntryWith(field, value)));

        Block block = mock(Block.class);
        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        when(blockResult.getBlock()).thenReturn(block);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        when(repositoryLocator.snapshotAt(any())).thenReturn(mock(RepositorySnapshot.class));
        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth = new EthModule(
                null,
                Constants.REGTEST_CHAIN_ID,
                mock(Blockchain.class),
                executor,
                retriever,
                repositoryLocator,
                null,
                null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);
        BlockIdentifierParam latest = new BlockIdentifierParam("latest");

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class, () -> {
            if ("call".equals(method)) {
                eth.call(argsParam, latest);
            } else {
                eth.estimateGas(argsParam, latest);
            }
        });

        assertEquals(-32602, exception.getCode());
        assertEquals(expectedMessage, exception.getMessage());
        verifyNoInteractions(executor);
    }

    @ParameterizedTest
    @CsvSource({
            "yParity, 0x100, Authorization y_parity must fit in a single byte at index 0",
            "chainId, -1, Authorization list entry chainId must not be negative at index 0",
            "nonce, -1, Authorization list entry nonce must not be negative at index 0",
    })
    void sendTransaction_invalidAuthorizationEntry_throwsInvalidParams(String field, String value, String expectedMessage) {
        CallArguments.AuthorizationListEntry entry = authorizationEntryWith(field, value);

        assertSendTransactionInvalidParams("0x4", args -> {
                    args.setGasPrice(null);
                    args.setAuthorizationList(List.of(entry));
                }, expectedMessage);
    }

    private static CallArguments.AuthorizationListEntry authorizationEntryWith(String field, String value) {
        CallArguments.AuthorizationListEntry entry = Rskip545TestSupport.defaultType4AuthorizationEntry();
        switch (field) {
            case "chainId" -> entry.setChainId(value);
            case "nonce" -> entry.setNonce(value);
            case "yParity" -> entry.setYParity(value);
            default -> throw new IllegalArgumentException(field);
        }
        return entry;
    }

    @Test
    void call_type4WithoutStateOverride_usesBlockAndPreservesTypedParams() {
        RskAddress from = TestUtils.generateAddress("from");
        RskAddress to = TestUtils.generateAddress("to");

        CallArguments args = Rskip545TestSupport.defaultType4CallArguments(new byte[0]);
        args.setFrom(from.toJsonString());
        args.setTo(to.toJsonString());

        ExecutionBlockRetriever.Result blockResult = mock(ExecutionBlockRetriever.Result.class);
        Block block = mock(Block.class);
        ExecutionBlockRetriever retriever = mock(ExecutionBlockRetriever.class);
        when(retriever.retrieveExecutionBlock("latest")).thenReturn(blockResult);
        when(blockResult.getBlock()).thenReturn(block);

        ProgramResult result = mock(ProgramResult.class);
        when(result.getHReturn()).thenReturn(new byte[0]);

        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);

        when(executor.executeTransactionAtBlock(eq(block), any(), any())).thenReturn(result);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null, null, null, signatureCache);

        EthModule eth =
                new EthModule(
                        null,
                        Constants.REGTEST_CHAIN_ID,
                        null,
                        executor,
                        retriever,
                        mock(RepositoryLocator.class),
                        null,
                        null,
                        bridgeSupportFactory,
                        config.getGasEstimationCap(),
                        config.getCallGasCap(),
                        config.getActivationConfig(),
                        new PrecompiledContracts(
                                config,
                                bridgeSupportFactory,
                                signatureCache),
                        true,
                        new DefaultStateOverrideApplier(
                                config.getActivationConfig()));

        eth.call(TransactionFactoryHelper.toCallArgumentsParam(args), new BlockIdentifierParam("latest"));

        ArgumentCaptor<ReversibleTransactionExecutor.ReversibleTransactionParams> captor = ArgumentCaptor.forClass(ReversibleTransactionExecutor.ReversibleTransactionParams.class);

        verify(executor).executeTransactionAtBlock(eq(block), any(), captor.capture());
        verify(executor, never()).executeTransactionOnSnapshot(any(), any(), any(), any(), any());
        ReversibleTransactionExecutor.ReversibleTransactionParams params = captor.getValue();

        assertEquals(TransactionType.TYPE_4, params.type());
        assertEquals(Constants.REGTEST_CHAIN_ID, params.chainId());

        assertNotNull(params.authorizationList());
        assertEquals(1, params.authorizationList().size());
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#rejected")
    void sendTransaction_fieldsDisagreeWithType_isRejected(TransactionTypeRequestCases.Shape shape) {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        CallArguments args = shape.applyTo(TransactionFactoryHelper.createArguments(sender, wallet.addAccount()),
                TransactionTypeRequestCases.accessListEntry(), Rskip545TestSupport.defaultType4AuthorizationEntry());
        TransactionPoolAddResult added = mock(TransactionPoolAddResult.class);
        when(added.transactionsWereAdded()).thenReturn(true);
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(added);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), wallet, mock(TransactionPool.class), transactionGateway);
        CallArgumentsParam callArgumentsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = assertThrows(RskJsonRpcRequestException.class,
                () -> ethModuleTransaction.sendTransaction(callArgumentsParam));
        assertEquals(-32602, ex.getCode());
        assertEquals(shape.sendError(), ex.getMessage());
        verify(transactionGateway, never()).receiveTransaction(any(Transaction.class));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("org.ethereum.util.TransactionTypeRequestCases#accepted")
    void sendTransaction_typeFollowsFields_keepsEveryField(TransactionTypeRequestCases.Shape shape) {
        Wallet wallet = new Wallet(new HashMapDB());
        RskAddress sender = wallet.addAccount();
        CallArguments.AccessListEntry accessListEntry = TransactionTypeRequestCases.accessListEntry();
        CallArguments args = shape.applyTo(TransactionFactoryHelper.createArguments(sender, wallet.addAccount()),
                accessListEntry, Rskip545TestSupport.defaultType4AuthorizationEntry());
        TransactionPoolAddResult added = mock(TransactionPoolAddResult.class);
        when(added.transactionsWereAdded()).thenReturn(true);
        TransactionGateway transactionGateway = mock(TransactionGateway.class);
        when(transactionGateway.receiveTransaction(any(Transaction.class))).thenReturn(added);
        EthModuleTransactionBase ethModuleTransaction = new EthModuleTransactionBase(
                Constants.regtest(), wallet, mock(TransactionPool.class), transactionGateway);

        ethModuleTransaction.sendTransaction(TransactionFactoryHelper.toCallArgumentsParam(args));

        ArgumentCaptor<Transaction> captor = ArgumentCaptor.forClass(Transaction.class);
        verify(transactionGateway).receiveTransaction(captor.capture());
        shape.assertCarriedBy(captor.getValue(), accessListEntry);
    }

    private Transaction createMockTransaction(String fromAddress) {
        Transaction transaction = mock(Transaction.class);
        RskAddress address = new RskAddress(fromAddress);
        System.out.println("mock address: " + address);
        when(transaction.getSender(any(SignatureCache.class))).thenReturn(address);

        byte[] mockHashBytes = new byte[32];
        Arrays.fill(mockHashBytes, (byte) 1);
        Keccak256 mockHash = new Keccak256(mockHashBytes);
        when(transaction.getHash()).thenReturn(mockHash);
        when(transaction.getReceiveAddress()).thenReturn(address);
        when(transaction.getNonce()).thenReturn(BigInteger.ZERO.toByteArray());
        when(transaction.getGasLimit()).thenReturn(BigInteger.valueOf(21000).toByteArray());
        when(transaction.getGasPrice()).thenReturn(Coin.valueOf(50_000_000_000L));
        when(transaction.getValue()).thenReturn(Coin.ZERO);
        when(transaction.getData()).thenReturn(new byte[0]);
        ECDSASignature mockSignature = new ECDSASignature(BigInteger.ONE, BigInteger.ONE);
        when(transaction.getSignature()).thenReturn(mockSignature);
        when(transaction.getEncodedV()).thenReturn((byte) 1);

        return transaction;
    }
}
