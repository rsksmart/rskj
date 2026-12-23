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
package co.rsk.core.bc.transactionexecutor;

import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.crypto.Keccak256;
import co.rsk.pcc.environment.Environment;
import org.ethereum.TestUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.*;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.HashUtil;
import org.ethereum.db.BlockStore;
import org.ethereum.db.MutableRepository;
import org.ethereum.db.ReceiptStore;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.PrecompiledContractArgs;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.invoke.ProgramInvoke;
import org.ethereum.vm.exception.VMException;
import org.ethereum.vm.program.ProgramResult;
import org.ethereum.vm.program.invoke.ProgramInvokeFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.math.BigInteger;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

class TransactionExecutorTest {

    private static final int MAX_CACHE_SIZE = 900;
    private ActivationConfig activationConfig;
    private Constants constants;
    private Repository repository;
    private BlockStore blockStore;
    private ReceiptStore receiptStore;
    private BlockFactory blockFactory;
    private ProgramInvokeFactory programInvokeFactory;
    private Block executionBlock;
    private PrecompiledContracts precompiledContracts;
    private int txIndex;
    private TestSystemProperties config;
    private RskAddress receiver;
    private RskAddress sender;

    @BeforeEach
    void setUp() {
        // paperwork: mock a whole nice transaction executor
        receiver = new RskAddress("0000000000000000000000000000000000000002");
        sender = new RskAddress("0000000000000000000000000000000000000001");
        txIndex = 1;
        activationConfig = ActivationConfigsForTest.all();
        constants = mock(Constants.class);
        repository = mock(Repository.class);
        blockStore = mock(BlockStore.class);
        receiptStore = mock(ReceiptStore.class);
        blockFactory = mock(BlockFactory.class);
        programInvokeFactory = mock(ProgramInvokeFactory.class);
        executionBlock = mock(Block.class);
        precompiledContracts = mock(PrecompiledContracts.class);
        config = spy(new TestSystemProperties());
        when(config.getActivationConfig()).thenReturn(activationConfig);
        when(config.getNetworkConstants()).thenReturn(constants);
        when(executionBlock.getNumber()).thenReturn(10L);
    }

    @Test
    void testInitHandlesFreeTransactionsOK() {
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        Transaction transaction = mock(Transaction.class);
        // paperwork: transaction has high gas limit, execution block has normal gas limit
        // and the nonces are okey
        when(transaction.getGasLimit()).thenReturn(BigInteger.valueOf(4000000).toByteArray());
        when(transaction.getTypePrefix()).thenReturn(TransactionTypePrefix.legacy());
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        when(repository.getNonce(transaction.getSender())).thenReturn(BigInteger.valueOf(1L));
        when(transaction.getNonce()).thenReturn(BigInteger.valueOf(1L).toByteArray());
        // more paperwork, the receiver is just someone
        when(transaction.getReceiveAddress()).thenReturn(receiver);
        when(transaction.acceptTransactionSignature(constants.getChainId())).thenReturn(true);
        // sender has no balance
        when(repository.getBalance(transaction.getSender())).thenReturn(new Coin(BigInteger.valueOf(0L)));
        // but is sending some nice value over the wire
        when(transaction.getValue()).thenReturn(new Coin(BigInteger.valueOf(68000)));
        // note that the transaction is free of cost
        assertEquals(0, transaction.transactionCost(constants, activationConfig.forBlock(executionBlock.getNumber()), new BlockTxSignatureCache(new ReceivedTxSignatureCache())));
        assertFalse(txExecutor.executeTransaction());
    }

    @Test
    void txInBlockIsExecutedAndShouldBeAddedInCache(){
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);

        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 68000L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertTrue(txExecutor.executeTransaction());
        assertNotNull(blockTxSignatureCache.getSender(transaction));
        assertArrayEquals(blockTxSignatureCache.getSender(transaction).getBytes(), sender.getBytes());
    }

    @Test
    void TwoTxsAreInBlockAndThemShouldBeContainedInCache() {
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);

        RskAddress sender2 = new RskAddress("0000000000000000000000000000000000000003");
        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 68000L);
        mockRepositoryForAnAccountWithBalance(sender2, 68000L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value, 1);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor.executeTransaction());

        Transaction transaction2 = getTransaction(sender2, receiver, gasLimit, txNonce, gasPrice, value, 2);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());
        TransactionExecutor txExecutor1 = transactionExecutorFactory.newInstance(transaction2, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor1.executeTransaction());

        assertNotNull(blockTxSignatureCache.getSender(transaction));
        assertArrayEquals(blockTxSignatureCache.getSender(transaction).getBytes(), sender.getBytes());

        assertNotNull(blockTxSignatureCache.getSender(transaction2));
        assertArrayEquals(blockTxSignatureCache.getSender(transaction2).getBytes(), sender2.getBytes());
    }

    @Test
    void PrecompiledContractInitShouldBeCalledWithCacheTrack() {
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);
        PrecompiledContracts.PrecompiledContract precompiledContract = mock(PrecompiledContracts.PrecompiledContract.class);

        when(repository.startTracking()).thenReturn(cacheTrack);

        RskAddress sender = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress receiver = new RskAddress("0000000000000000000000000000000000000002");
        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));


        when(precompiledContracts.getContractForAddress(any(ActivationConfig.ForBlock.class), eq(DataWord.valueOf(receiver.getBytes())))).thenReturn(precompiledContract);
        when(repository.getNonce(sender)).thenReturn(BigInteger.valueOf(1L));
        when(repository.getBalance(sender)).thenReturn(new Coin(BigInteger.valueOf(68000L)));
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value, 1);

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor.executeTransaction());

        ArgumentCaptor<PrecompiledContractArgs> argsCaptor = ArgumentCaptor.forClass(PrecompiledContractArgs.class);

        verify(precompiledContract, times(1)).init(argsCaptor.capture());

        assertEquals(cacheTrack, argsCaptor.getValue().getRepository());
    }

    @Test
    void InvalidTxsIsInBlockAndShouldntBeInCache() {
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);

        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 0L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertEquals(0, transaction.transactionCost(constants, activationConfig.forBlock(executionBlock.getNumber()), new BlockTxSignatureCache(new ReceivedTxSignatureCache())));
        assertFalse(txExecutor.executeTransaction());
        assertNotNull(blockTxSignatureCache.getSender(transaction));
    }

    @Test
    void blockTxWithGasBelowIntrinsicCostIsRejectedWithReason() {
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(mock(ReceivedTxSignatureCache.class));
        mockRepositoryForAnAccountWithBalance(sender, 1_000_000L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, BigInteger.valueOf(20999).toByteArray(),
                BigInteger.ONE.toByteArray(), Coin.valueOf(1), Coin.ZERO);
        when(transaction.transactionCost(any(), any(), any())).thenReturn(21000L);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertFalse(txExecutor.executeTransaction());
        assertEquals("Not enough gas for transaction execution: tx needs: 21000 tx sent: 20999", txExecutor.getExecutionError());
    }

    @Test
    void remascTxIsReceivedAndShouldntBeInCache(){
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);

        RskAddress sender = PrecompiledContracts.REMASC_ADDR;
        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 0L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertEquals(0, transaction.transactionCost(constants, activationConfig.forBlock(executionBlock.getNumber()), new BlockTxSignatureCache(new ReceivedTxSignatureCache())));
        assertFalse(txExecutor.executeTransaction());
        assertNotNull(blockTxSignatureCache.getSender(transaction));
    }

    @Test
    void txInBlockIsReceivedAndShouldBeUsedInTxExecutorInsteadOfComputeSender(){
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);

        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 68000L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value);
        when(receivedTxSignatureCache.getSender(transaction)).thenReturn(sender);

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor.executeTransaction());

        TransactionExecutor txExecutor1 = transactionExecutorFactory.newInstance(transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor1.executeTransaction()); //Execute two times the same tx

        verify(receivedTxSignatureCache, times(1)).getSender(transaction);
        assertArrayEquals(blockTxSignatureCache.getSender(transaction).getBytes(), sender.getBytes());
    }

    @Test
    void firstTxIsRemovedWhenTheCacheLimitSizeIsExceeded() {
        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);


        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 68000L);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value, -1);

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor.executeTransaction());

        Random random = new Random(TransactionExecutorTest.class.hashCode());
        for (int i = 0; i < MAX_CACHE_SIZE; i++) {
            if (i == MAX_CACHE_SIZE - 1) {
                assertNotNull(blockTxSignatureCache.getSender(transaction));
            }
            sender = new RskAddress(TestUtils.generateBytesFromRandom(random,20));
            mockRepositoryForAnAccountWithBalance(sender, 68000L);
            when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

            Transaction transactionAux = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value, i);
            txExecutor = transactionExecutorFactory.newInstance(transactionAux, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
            assertTrue(txExecutor.executeTransaction());
        }

        assertNotNull(blockTxSignatureCache.getSender(transaction));
    }

    @Test
    void callInitFromPrecompiledContract() {
        PrecompiledContracts.PrecompiledContract precompiledContract = spy(new Environment(activationConfig, PrecompiledContracts.ENVIRONMENT_ADDR));
        when(precompiledContracts.getContractForAddress(any(ActivationConfig.ForBlock.class), eq(PrecompiledContracts.ENVIRONMENT_ADDR_DW)))
                .thenReturn(precompiledContract);

        ReceivedTxSignatureCache receivedTxSignatureCache = mock(ReceivedTxSignatureCache.class);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(receivedTxSignatureCache);
        MutableRepository cacheTrack = mock(MutableRepository.class);
        when(repository.startTracking()).thenReturn(cacheTrack);

        RskAddress sender = new RskAddress("0000000000000000000000000000000000000001");
        RskAddress receiver = new RskAddress(PrecompiledContracts.ENVIRONMENT_ADDR_STR);
        byte[] gasLimit = BigInteger.valueOf(4000000).toByteArray();
        byte[] txNonce = BigInteger.valueOf(1L).toByteArray();
        Coin gasPrice = Coin.valueOf(1);
        Coin value = new Coin(BigInteger.valueOf(2));

        when(repository.getNonce(sender)).thenReturn(BigInteger.valueOf(1L));
        when(repository.getBalance(sender)).thenReturn(new Coin(BigInteger.valueOf(68000L)));
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6800000).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value, 1);

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex++, executionBlock.getCoinbase(), repository, executionBlock, 0L);
        assertTrue(txExecutor.executeTransaction());

        ArgumentCaptor<PrecompiledContractArgs> argsCaptor = ArgumentCaptor.forClass(PrecompiledContractArgs.class);

        verify(precompiledContract, times(1)).init(argsCaptor.capture());

        assertNull(argsCaptor.getValue().getProgramInvoke());
    }

    @Test
    void typedTransactionIsRejectedBeforeRSKIP543Activation() {
        activationConfig = ActivationConfigsForTest.allBut(ConsensusRule.RSKIP543);
        when(config.getActivationConfig()).thenReturn(activationConfig);
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6_800_000).toByteArray());

        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
        Transaction transaction = getTransaction(
                sender,
                receiver,
                BigInteger.valueOf(4_000_000).toByteArray(),
                BigInteger.ONE.toByteArray(),
                Coin.valueOf(1),
                Coin.ZERO
        );
        when(transaction.getTypePrefix()).thenReturn(TransactionTypePrefix.typed(TransactionType.TYPE_1));
        when(transaction.isTypedTransactionNotAllowed(any())).thenReturn(true);

        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(
                config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(
                transaction, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertFalse(txExecutor.executeTransaction());
    }

    @Test
    void topLevelLegacyCall_beforeRskip545Activation_doesNotResolveDelegation() {
        activationConfig = ActivationConfigsForTest.allBut(ConsensusRule.RSKIP545);
        when(config.getActivationConfig()).thenReturn(activationConfig);

        MutableRepository cacheTrack = mock(MutableRepository.class);
        when(repository.startTracking()).thenReturn(cacheTrack);

        RskAddress delegated = new RskAddress("0000000000000000000000000000000000000003");
        byte[] historicalDelegationCode = DelegationCodeResolver.createDelegatedCode(delegated);
        byte[] delegatedRuntimeCode = new byte[] { 0x00 }; // STOP

        // Sender
        when(repository.getNonce(sender)).thenReturn(BigInteger.ONE);
        when(repository.getBalance(sender)).thenReturn(Coin.valueOf(1_000_000));
        // Historical account containing EF0100 || delegated.
        when(repository.isExist(receiver)).thenReturn(true);
        when(repository.getCode(receiver)).thenReturn(historicalDelegationCode);

        when(repository.isExist(delegated)).thenReturn(true);
        when(repository.getCode(delegated)).thenReturn(delegatedRuntimeCode);

        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6_800_000).toByteArray());

        Transaction tx = getTransaction(sender, receiver, BigInteger.valueOf(600_000).toByteArray(), BigInteger.ONE.toByteArray(), Coin.valueOf(1), Coin.ZERO);
        when(tx.getHash()).thenReturn(new Keccak256(HashUtil.keccak256(BigInteger.valueOf(1).toByteArray())));
        ProgramInvoke programInvoke = mock(ProgramInvoke.class);

        when(programInvokeFactory.createProgramInvoke(eq(tx), eq(txIndex), eq(executionBlock), eq(cacheTrack), eq(blockStore), any(SignatureCache.class))).thenReturn(programInvoke);

        when(programInvoke.getRepository()).thenReturn(cacheTrack);
        when(programInvoke.getOwnerAddress()).thenReturn(DataWord.valueOf(receiver.getBytes()));
        when(programInvoke.getCallerAddress()).thenReturn(DataWord.valueOf(sender.getBytes()));
        when(programInvoke.getBalance()).thenReturn(DataWord.ZERO);
        when(programInvoke.getCallValue()).thenReturn(DataWord.ZERO);
        when(programInvoke.getDataSize()).thenReturn(DataWord.ZERO);
        when(programInvoke.getGas()).thenReturn(600_000L);

        TransactionExecutorFactory factory = new TransactionExecutorFactory(config, blockStore, receiptStore, blockFactory, programInvokeFactory, precompiledContracts, new BlockTxSignatureCache(new ReceivedTxSignatureCache()));
        TransactionExecutor executor = factory.newInstance(tx, txIndex, executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertTrue(executor.executeTransaction());
        verify(repository).getCode(receiver);

        verify(repository, never()).isExist(delegated);
        verify(repository, never()).getCode(delegated);

        verify(programInvokeFactory).createProgramInvoke(eq(tx), eq(txIndex), eq(executionBlock), eq(cacheTrack), eq(blockStore), any(SignatureCache.class));
        assertNotNull(executor.getResult().getException());

        String message = executor.getResult().getException().getMessage();

        assertTrue(message.contains("Invalid operation code"));
        assertTrue(message.contains("opcode[ef]"));
    }

    @Test
    void vmExceptionWithEmptyMessageKeepsSuccessfulReceiptBeforeRskip692() {
        ActivationConfig rskip692Inactive = ActivationConfigsForTest.allBut(ConsensusRule.RSKIP692);
        assertFalse(rskip692Inactive.isActive(ConsensusRule.RSKIP692, executionBlock.getNumber()));
        RuntimeException failure = new RuntimeException("");

        TransactionExecutor txExecutor = executeContractCallFailingInTheVm(rskip692Inactive, failure);

        assertSame(failure, txExecutor.getResult().getException());
        assertArrayEquals(new byte[]{0x01}, txExecutor.getReceipt().getStatus());
    }

    @Test
    void vmExceptionWithEmptyMessageFailsReceiptAfterRskip692() {
        ActivationConfig rskip692Active = ActivationConfigsForTest.all();
        assertTrue(rskip692Active.isActive(ConsensusRule.RSKIP692, executionBlock.getNumber()));
        RuntimeException failure = new RuntimeException("");

        TransactionExecutor txExecutor = executeContractCallFailingInTheVm(rskip692Active, failure);

        assertSame(failure, txExecutor.getResult().getException());
        assertArrayEquals(new byte[0], txExecutor.getReceipt().getStatus());
    }

    @Test
    void vmExceptionWithoutMessageFailsReceiptAfterRskip692() {
        ActivationConfig rskip692Active = ActivationConfigsForTest.all();
        assertTrue(rskip692Active.isActive(ConsensusRule.RSKIP692, executionBlock.getNumber()));
        RuntimeException failure = new RuntimeException((String) null);

        TransactionExecutor txExecutor = executeContractCallFailingInTheVm(rskip692Active, failure);

        assertSame(failure, txExecutor.getResult().getException());
        assertArrayEquals(new byte[0], txExecutor.getReceipt().getStatus());
    }

    @Test
    void vmExceptionOfAnonymousClassWithoutMessageFailsReceiptAfterRskip692() {
        ActivationConfig rskip692Active = ActivationConfigsForTest.all();
        assertTrue(rskip692Active.isActive(ConsensusRule.RSKIP692, executionBlock.getNumber()));
        // An anonymous class has an empty simple name, so the error text cannot come from it
        RuntimeException failure = new RuntimeException((String) null) {
        };

        TransactionExecutor txExecutor = executeContractCallFailingInTheVm(rskip692Active, failure);

        assertSame(failure, txExecutor.getResult().getException());
        assertArrayEquals(new byte[0], txExecutor.getReceipt().getStatus());
    }

    /**
     * Executes a call to a contract whose program throws {@code failure} when it first reads its gas,
     * which reaches the exception handler of the EVM path.
     */
    private TransactionExecutor executeContractCallFailingInTheVm(ActivationConfig activations, RuntimeException failure) {
        when(config.getActivationConfig()).thenReturn(activations);
        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(mock(ReceivedTxSignatureCache.class));
        MutableRepository cacheTrack = mock(MutableRepository.class);
        when(repository.startTracking()).thenReturn(cacheTrack);
        mockRepositoryForAnAccountWithBalance(sender, 1_000_000L);
        // STOP: the program never runs an opcode, it fails on its first gas check
        when(repository.isExist(receiver)).thenReturn(true);
        when(repository.getCode(receiver)).thenReturn(new byte[]{0x00});
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6_800_000L).toByteArray());

        ProgramInvoke programInvoke = mock(ProgramInvoke.class);
        when(programInvoke.getOwnerAddress()).thenReturn(DataWord.valueOf(receiver.getBytes()));
        when(programInvoke.getRepository()).thenReturn(cacheTrack);
        when(programInvoke.getGas()).thenThrow(failure);
        when(programInvokeFactory.createProgramInvoke(any(), anyInt(), any(), any(), any(), any())).thenReturn(programInvoke);

        Transaction transaction = getTransaction(sender, receiver, BigInteger.valueOf(100_000L).toByteArray(),
                BigInteger.ONE.toByteArray(), Coin.valueOf(1), Coin.ZERO, 1);
        TransactionExecutorFactory transactionExecutorFactory = new TransactionExecutorFactory(config, blockStore,
                receiptStore, blockFactory, programInvokeFactory, precompiledContracts, blockTxSignatureCache);
        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(transaction, txIndex,
                executionBlock.getCoinbase(), repository, executionBlock, 0L);

        assertTrue(txExecutor.executeTransaction());
        return txExecutor;
    }

    private void mockRepositoryForAnAccountWithBalance(RskAddress sender, long val) {
        when(repository.getNonce(sender)).thenReturn(BigInteger.valueOf(1L));
        when(repository.getBalance(sender)).thenReturn(new Coin(BigInteger.valueOf(val)));
    }

    private Transaction getTransaction(RskAddress sender, RskAddress receiver, byte[] gasLimit, byte[] txNonce, Coin gasPrice, Coin value) {
        Transaction transaction = mock(Transaction.class);
        when(transaction.getSender()).thenReturn(sender);
        when(transaction.getGasPrice()).thenReturn(gasPrice);
        when(transaction.effectiveGasPrice(any())).thenReturn(gasPrice);
        when(transaction.getGasLimit()).thenReturn(gasLimit);
        when(transaction.getSender(any())).thenCallRealMethod();
        when(transaction.getNonce()).thenReturn(txNonce);
        when(transaction.getReceiveAddress()).thenReturn(receiver);
        when(transaction.acceptTransactionSignature(constants.getChainId())).thenReturn(true);
        when(transaction.getValue()).thenReturn(value);
        when(transaction.getTypePrefix()).thenReturn(TransactionTypePrefix.legacy());
        return transaction;
    }

    private Transaction getTransaction(RskAddress sender, RskAddress receiver, byte[] gasLimit, byte[] txNonce, Coin gasPrice, Coin value, int hashSeed) {
        Transaction transaction = getTransaction(sender, receiver, gasLimit, txNonce, gasPrice, value);
        when(transaction.getHash()).thenReturn(new Keccak256(HashUtil.keccak256(BigInteger.valueOf(hashSeed).toByteArray())));
        return transaction;
    }

    @Test
    void precompiledContractExceptionShouldConsumeFullTransactionGasLimit() throws VMException {

        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache( mock(ReceivedTxSignatureCache.class));

        MutableRepository cacheTrack = mock(MutableRepository.class);
        PrecompiledContracts.PrecompiledContract precompiledContract = mock(PrecompiledContracts.PrecompiledContract.class);

        long txGasLimit = 100_000L;
        long requiredGas = 10_000L;

        when(repository.startTracking()).thenReturn(cacheTrack);

        when(precompiledContracts.getContractForAddress(any(ActivationConfig.ForBlock.class), eq(DataWord.valueOf(receiver.getBytes())))).thenReturn(precompiledContract);
        when(precompiledContract.getGasForData(any())).thenReturn(requiredGas);
        when(precompiledContract.execute(any())).thenThrow(new RuntimeException("precompile failure"));

        when(repository.getNonce(sender)).thenReturn(BigInteger.ONE);
        when(repository.getBalance(sender)).thenReturn(Coin.valueOf(1_000_000L));

        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6_800_000L).toByteArray());

        Transaction transaction = getTransaction(sender, receiver, BigInteger.valueOf(txGasLimit).toByteArray(), BigInteger.ONE.toByteArray(), Coin.valueOf(1), Coin.ZERO, 1);

        TransactionExecutorFactory transactionExecutorFactory =
                new TransactionExecutorFactory(
                        config,
                        blockStore,
                        receiptStore,
                        blockFactory,
                        programInvokeFactory,
                        precompiledContracts,
                        blockTxSignatureCache
                );

        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(
                transaction,
                txIndex,
                executionBlock.getCoinbase(),
                repository,
                executionBlock,
                0L
        );

        assertTrue(txExecutor.executeTransaction());

        ProgramResult result = txExecutor.getResult();

        assertNotNull(result.getException());

        assertEquals(txGasLimit, result.getGasUsed());
        assertEquals(txGasLimit, txExecutor.getGasConsumed());
    }

    @Test
    void successfulPrecompiledContractShouldConsumeOnlyRequiredGas() throws VMException {

        BlockTxSignatureCache blockTxSignatureCache = new BlockTxSignatureCache(mock(ReceivedTxSignatureCache.class));

        MutableRepository cacheTrack = mock(MutableRepository.class);
        PrecompiledContracts.PrecompiledContract precompiledContract = mock(PrecompiledContracts.PrecompiledContract.class);

        long txGasLimit = 100_000L;
        long requiredGas = 10_000L;

        when(repository.startTracking()).thenReturn(cacheTrack);
        when(precompiledContracts.getContractForAddress(any(ActivationConfig.ForBlock.class), eq(DataWord.valueOf(receiver.getBytes())))).thenReturn(precompiledContract);

        when(precompiledContract.getGasForData(any())).thenReturn(requiredGas);
        when(precompiledContract.execute(any())).thenReturn(new byte[0]);

        when(repository.getNonce(sender)).thenReturn(BigInteger.ONE);
        when(repository.getBalance(sender)).thenReturn(Coin.valueOf(1_000_000L));
        when(executionBlock.getGasLimit()).thenReturn(BigInteger.valueOf(6_800_000L).toByteArray());

        Transaction transaction = getTransaction(
                sender,
                receiver,
                BigInteger.valueOf(txGasLimit).toByteArray(),
                BigInteger.ONE.toByteArray(),
                Coin.valueOf(1),
                Coin.ZERO,
                1
        );

        TransactionExecutorFactory transactionExecutorFactory =
                new TransactionExecutorFactory(
                        config,
                        blockStore,
                        receiptStore,
                        blockFactory,
                        programInvokeFactory,
                        precompiledContracts,
                        blockTxSignatureCache
                );

        TransactionExecutor txExecutor = transactionExecutorFactory.newInstance(
                transaction,
                txIndex,
                executionBlock.getCoinbase(),
                repository,
                executionBlock,
                0L
        );

        assertTrue(txExecutor.executeTransaction());
        assertNull(txExecutor.getResult().getException());

        assertEquals(requiredGas, txExecutor.getResult().getGasUsed());
        assertEquals(requiredGas, txExecutor.getGasConsumed());
    }
}
