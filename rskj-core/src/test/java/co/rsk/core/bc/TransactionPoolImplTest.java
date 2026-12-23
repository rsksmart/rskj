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

package co.rsk.core.bc;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.config.RskSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.core.genesis.TestGenesisLoader;
import co.rsk.db.RepositoryLocator;
import co.rsk.net.handler.quota.TxQuotaChecker;
import co.rsk.remasc.RemascTransaction;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import co.rsk.test.builders.TransactionBuilder;
import org.ethereum.TestUtils;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfigsForTest;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.Blockchain;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionPoolAddResult;
import org.ethereum.core.TransactionTypePrefix;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.genesis.GenesisLoader;
import org.ethereum.listener.GasPriceTracker;
import org.ethereum.util.RskTestContext;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.PrecompiledContracts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.ethereum.util.TransactionFactoryHelper.createAccount;
import static org.ethereum.util.TransactionFactoryHelper.createSampleTransaction;
import static org.ethereum.util.TransactionFactoryHelper.createSampleTransactionWithData;
import static org.ethereum.util.TransactionFactoryHelper.createSampleTransactionWithGasPrice;
import static org.ethereum.util.TransactionFactoryHelper.withZeroNonceSpelledAsZeroByte;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Created by ajlopez on 08/08/2016.
 */
class TransactionPoolImplTest {
    private static final int MAX_CACHE_SIZE = 6000;
    // a regtest federation change authorizer key
    private static final String FREE_BRIDGE_TX_SENDER = "auth-a";

    @TempDir
    public Path tempDir;

    private RskTestContext rskTestContext;
    private Blockchain blockChain;
    private TransactionPoolImpl transactionPool;
    private Repository repository;
    private ReceivedTxSignatureCache signatureCache;
    private TxQuotaChecker quotaChecker;
    private TransactionExecutorFactory transactionExecutorFactory;

    @BeforeEach
    void setUp() {
        rskTestContext = new RskTestContext(tempDir, "--regtest") {
            @Override
            protected GenesisLoader buildGenesisLoader() {
                return new TestGenesisLoader(getTrieStore(), "rsk-unittests.json", BigInteger.ZERO, true, true, true);
            }

            @Override
            protected RepositoryLocator buildRepositoryLocator() {
                return spy(super.buildRepositoryLocator());
            }
        };

        blockChain = rskTestContext.getBlockchain();
        RepositoryLocator repositoryLocator = rskTestContext.getRepositoryLocator();
        repository = repositoryLocator.startTrackingAt(blockChain.getBestBlock().getHeader());
        signatureCache = spy(rskTestContext.getReceivedTxSignatureCache());

        RskSystemProperties rskSystemProperties = spy(rskTestContext.getRskSystemProperties());
        when(rskSystemProperties.isAccountTxRateLimitEnabled()).thenReturn(true);

        transactionExecutorFactory = spy(rskTestContext.getTransactionExecutorFactory());

        transactionPool = new TransactionPoolImpl(
                rskSystemProperties,
                repositoryLocator,
                rskTestContext.getBlockStore(),
                rskTestContext.getBlockFactory(),
                rskTestContext.getCompositeEthereumListener(),
                transactionExecutorFactory,
                signatureCache,
                10,
                100,
                Mockito.mock(TxQuotaChecker.class),
                Mockito.mock(GasPriceTracker.class));

        quotaChecker = mock(TxQuotaChecker.class);
        when(quotaChecker.acceptTx(any(), any(), any())).thenReturn(true);
        TestUtils.setInternalState(transactionPool, "quotaChecker", quotaChecker);

        // don't call start to avoid creating threads
        transactionPool.processBest(blockChain.getBestBlock());

        // this is to workaround the current test structure, which abuses the Repository by
        // modifying it in place
        doReturn(repository).when(repositoryLocator).snapshotAt(any());
    }

    @AfterEach
    void tearDown() {
        rskTestContext.close();
    }

    @Test
    void usingInit() {
        Assertions.assertFalse(transactionPool.hasCleanerFuture());
        Assertions.assertNotEquals(0, transactionPool.getOutdatedThreshold());
        Assertions.assertNotEquals(0, transactionPool.getOutdatedTimeout());
    }

    @Test
    void usingCleanUp() {
        transactionPool.cleanUp();

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
    }

    @Test
    void usingStart() {
        Assertions.assertFalse(transactionPool.hasCleanerFuture());
        transactionPool.start();
        Assertions.assertTrue(transactionPool.hasCleanerFuture());
    }

    @Test
    void usingAccountsWithInitialBalance() {
        createTestAccounts(2, Coin.valueOf(10L));

        PendingState pendingState = transactionPool.getPendingState();

        Assertions.assertNotNull(pendingState);

        Account account1 = createAccount(1);
        Account account2 = createAccount(2);

        Assertions.assertEquals(BigInteger.TEN, pendingState.getBalance(account1.getAddress()).asBigInteger());
        Assertions.assertEquals(BigInteger.TEN, pendingState.getBalance(account2.getAddress()).asBigInteger());
    }

    @Test
    void getEmptyPendingTransactionList() {
        List<Transaction> transactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(transactions);
        Assertions.assertTrue(transactions.isEmpty());
    }

    @Test
    void addAndGetPendingTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 0);

        transactionPool.addTransaction(tx);
        List<Transaction> transactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(transactions);
        Assertions.assertFalse(transactions.isEmpty());
        Assertions.assertTrue(transactions.contains(tx));
    }

    @Test
    void addAndGetQueuedTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 4);

        transactionPool.addTransaction(tx);

        List<Transaction> pendingTransactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(pendingTransactions);
        Assertions.assertTrue(pendingTransactions.isEmpty());

        List<Transaction> queuedTransactions = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(queuedTransactions);
        Assertions.assertFalse(queuedTransactions.isEmpty());
        Assertions.assertEquals(1, queuedTransactions.size());
        Assertions.assertTrue(queuedTransactions.contains(tx));
    }

    @Test
    void addAndGetTwoQueuedTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 1);
        Transaction tx2 = createSampleTransaction(1, 2, 1000, 2);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        List<Transaction> pendingTransactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(pendingTransactions);
        Assertions.assertTrue(pendingTransactions.isEmpty());

        List<Transaction> queuedTransactions = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(queuedTransactions);
        Assertions.assertFalse(queuedTransactions.isEmpty());
        Assertions.assertEquals(2, queuedTransactions.size());
        Assertions.assertTrue(queuedTransactions.contains(tx1));
        Assertions.assertTrue(queuedTransactions.contains(tx2));
    }

    @Test
    void addAndGetTwoQueuedTransactionAsPendingOnes() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx0 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 1);
        Transaction tx2 = createSampleTransaction(1, 2, 1000, 2);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(tx2).transactionsWereAdded());

        List<Transaction> transactionsToProcess = new ArrayList<>();
        transactionsToProcess.add(tx0);

        List<Transaction> processedTransactions = transactionPool.addTransactions(transactionsToProcess);

        Assertions.assertNotNull(processedTransactions);
        Assertions.assertFalse(processedTransactions.isEmpty());
        Assertions.assertEquals(3, processedTransactions.size());
        Assertions.assertTrue(processedTransactions.contains(tx0));
        Assertions.assertTrue(processedTransactions.contains(tx1));
        Assertions.assertTrue(processedTransactions.contains(tx2));

        List<Transaction> pendingTransactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(pendingTransactions);
        Assertions.assertFalse(pendingTransactions.isEmpty());
        Assertions.assertEquals(3, pendingTransactions.size());
        Assertions.assertTrue(pendingTransactions.contains(tx0));
        Assertions.assertTrue(pendingTransactions.contains(tx1));
        Assertions.assertTrue(pendingTransactions.contains(tx2));

        List<Transaction> queuedTransactions = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(queuedTransactions);
        Assertions.assertTrue(queuedTransactions.isEmpty());
    }

    @Test
    void addAndExecutePendingTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 0);
        Account receiver = createAccount(2);

        transactionPool.addTransaction(tx);

        PendingState pendingState = transactionPool.getPendingState();
        Assertions.assertEquals(BigInteger.valueOf(1001000), pendingState.getBalance(receiver.getAddress()).asBigInteger());
    }

    @Test
    void removeObsoletePendingTransactionsByBlock() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        Assertions.assertEquals(10, transactionPool.getOutdatedThreshold());

        List<Transaction> list = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        transactionPool.removeObsoleteTransactions(1, 1, 100);

        list = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        transactionPool.removeObsoleteTransactions(20, transactionPool.getOutdatedThreshold(), 100);

        list = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertTrue(list.isEmpty());
    }

    @Test
    void removeObsoleteQueuedTransactionsByBlock() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 1);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 2);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        Assertions.assertEquals(10, transactionPool.getOutdatedThreshold());

        List<Transaction> list = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        transactionPool.removeObsoleteTransactions(1, 1, 100);

        list = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        transactionPool.removeObsoleteTransactions(20, transactionPool.getOutdatedThreshold(), 100);

        list = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertTrue(list.isEmpty());
    }

    @Test
    @SuppressWarnings("squid:S2925") // Thread.sleep() used
    void removeObsoletePendingTransactionsByTimeout() throws InterruptedException {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        Assertions.assertEquals(10, transactionPool.getOutdatedThreshold());

        List<Transaction> list = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        Thread.sleep(3000);

        transactionPool.removeObsoleteTransactions(1, 1, 1);

        list = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertTrue(list.isEmpty());
    }

    @Test
    @SuppressWarnings("squid:S2925") // Thread.sleep() used
    void removeObsoleteQueuedTransactionsByTimeout() throws InterruptedException {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 1);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 2);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        Assertions.assertEquals(10, transactionPool.getOutdatedThreshold());

        List<Transaction> list = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertFalse(list.isEmpty());
        Assertions.assertEquals(2, list.size());

        Thread.sleep(3000);

        transactionPool.removeObsoleteTransactions(1, 1, 1);

        list = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(list);
        Assertions.assertTrue(list.isEmpty());
    }

    @Test
    void getAllPendingTransactions() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);

        transactionPool.addTransaction(tx1);
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx1);
        txs.add(tx2);
        transactionPool.addTransactions(txs);

        List<Transaction> alltxs = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(alltxs);
        Assertions.assertFalse(alltxs.isEmpty());
        Assertions.assertEquals(2, alltxs.size());
        Assertions.assertTrue(alltxs.contains(tx1));
        Assertions.assertTrue(alltxs.contains(tx2));
    }

    @Test
    void processBestBlockRemovesTransactionsInBlock() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(3, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);
        Transaction tx3 = createSampleTransaction(2, 3, 1000, 0);
        Transaction tx4 = createSampleTransaction(2, 3, 3000, 1);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx1);
        txs.add(tx2);
        txs.add(tx3);
        txs.add(tx4);

        transactionPool.addTransactions(txs);

        List<Transaction> btxs = new ArrayList<>();
        btxs.add(tx1);
        btxs.add(tx3);

        Block genesis = blockChain.getBestBlock();
        Block block = new BlockBuilder(null, null, null).parent(genesis).transactions(btxs).build();

        transactionPool.processBest(block);

        List<Transaction> alltxs = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(alltxs);
        Assertions.assertFalse(alltxs.isEmpty());
        Assertions.assertEquals(2, alltxs.size());
        Assertions.assertFalse(alltxs.contains(tx1));
        Assertions.assertTrue(alltxs.contains(tx2));
        Assertions.assertFalse(alltxs.contains(tx3));
        Assertions.assertTrue(alltxs.contains(tx4));

        Assertions.assertSame(block, transactionPool.getBestBlock());
    }

    @Test
    void retractBlockAddsTransactionsAsPending() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(3, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);
        Transaction tx3 = createSampleTransaction(2, 3, 1000, 0);
        Transaction tx4 = createSampleTransaction(2, 3, 3000, 1);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        List<Transaction> txs = new ArrayList<>();
        txs.add(tx3);
        txs.add(tx4);

        Block block = new BlockBuilder(null, null, null)
                .parent(new BlockGenerator().getGenesisBlock()).transactions(txs).build();

        transactionPool.retractBlock(block);

        List<Transaction> alltxs = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(alltxs);
        Assertions.assertFalse(alltxs.isEmpty());
        Assertions.assertEquals(4, alltxs.size());
        Assertions.assertTrue(alltxs.contains(tx1));
        Assertions.assertTrue(alltxs.contains(tx2));
        Assertions.assertTrue(alltxs.contains(tx3));
        Assertions.assertTrue(alltxs.contains(tx4));

        List<Transaction> ptxs = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(ptxs);
        Assertions.assertFalse(ptxs.isEmpty());
        Assertions.assertEquals(4, ptxs.size());
        Assertions.assertTrue(ptxs.contains(tx1));
        Assertions.assertTrue(ptxs.contains(tx2));
        Assertions.assertTrue(ptxs.contains(tx3));
        Assertions.assertTrue(ptxs.contains(tx4));
    }

    @Test
    void updateTransactionPool() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 3000, 1);
        Account receiver = createAccount(2);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        PendingState pendingState = transactionPool.getPendingState();
        Assertions.assertEquals(BigInteger.valueOf(1004000), pendingState.getBalance(receiver.getAddress()).asBigInteger());
    }

    @Test
    void addTwiceAndGetPendingTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 0);

        transactionPool.addTransaction(tx);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("pending transaction with same hash already exists", result.getErrorMessage());

        List<Transaction> transactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(transactions);
        Assertions.assertFalse(transactions.isEmpty());
        Assertions.assertEquals(1, transactions.size());
        Assertions.assertTrue(transactions.contains(tx));
    }

    @Test
    void addTwiceAndGetQueuedTransaction() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(1, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 1);

        transactionPool.addTransaction(tx);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("queued transaction with same hash already exists", result.getErrorMessage());

        List<Transaction> transactions = transactionPool.getQueuedTransactions();

        Assertions.assertNotNull(transactions);
        Assertions.assertFalse(transactions.isEmpty());
        Assertions.assertEquals(1, transactions.size());
        Assertions.assertTrue(transactions.contains(tx));
    }

    @Test
    void getEmptyTransactionList() {
        List<Transaction> transactions = transactionPool.getPendingTransactions();

        Assertions.assertNotNull(transactions);
        Assertions.assertTrue(transactions.isEmpty());
    }

    @Test
    void executeContractWithFakeBlock() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        // "NUMBER PUSH1 0x00 SSTORE" compiled to bytecodes
        String code = "43600055";
        Transaction tx = createSampleTransactionWithData(1, 0, code);

        transactionPool.addTransaction(tx);

        Assertions.assertNotNull(tx.getContractAddress().getBytes());
        // Stored value at 0 position should be 1, one more than the blockChain best block
        Assertions.assertEquals(DataWord.ONE, transactionPool.getPendingState().getStorageValue(tx.getContractAddress(), DataWord.ZERO));
    }

    @Test
    void checkTxWithSameNonceIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 0, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 0, 2000, 0);

        transactionPool.addTransaction(tx);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx2);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("gas price not enough to bump transaction", result.getErrorMessage());
    }

    @Test
    void checkTxQuotaValidatorAccepted() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 0, 1000, 0);

        when(quotaChecker.acceptTx(eq(tx), any(), any())).thenReturn(true);
        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertTrue(result.transactionsWereAdded());
    }

    @Test
    void checkTxQuotaValidatorRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 0, 1000, 0);

        when(quotaChecker.acceptTx(eq(tx), any(), any())).thenReturn(false);
        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("account exceeds quota", result.getErrorMessage());
    }

    @Test
    void checkTxMaxSizeAccepted() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Transaction mockedTx = spy(createSampleTransaction(1, 0, 1000, 0));
        long txMaxSize = 128L * 1024;
        when(mockedTx.getSize()).thenReturn(txMaxSize);

        TransactionPoolAddResult result = transactionPool.addTransaction(mockedTx);
        Assertions.assertTrue(result.transactionsWereAdded());
    }

    @Test
    void checkTxMaxSizeRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Transaction mockedTx = spy(createSampleTransaction(1, 0, 1000, 0));
        long txMaxSize = 128L * 1024;
        when(mockedTx.getSize()).thenReturn(txMaxSize + 1);

        TransactionPoolAddResult result = transactionPool.addTransaction(mockedTx);
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertTrue(result.getErrorMessage().contains("transaction's size is higher than defined maximum"));
    }

    @Test
    void checkTxWithSameNonceBumpedIsAccepted() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransactionWithGasPrice(1, 0, 1000, 0, 1);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 0, 2000, 0, 2);

        transactionPool.addTransaction(tx1);
        Assertions.assertTrue(transactionPool.addTransaction(tx2).transactionsWereAdded());
        Assertions.assertTrue(transactionPool.getPendingTransactions().stream().anyMatch(tx -> tx.getHash().equals(tx2.getHash())));
        Assertions.assertFalse(transactionPool.getPendingTransactions().stream().anyMatch(tx -> tx.getHash().equals(tx1.getHash())));
    }

    // Nonce 0 has two RLP spellings, 0x80 and 0x00. A same-nonce replacement in the other spelling
    // replaces the pending transaction, so the balance check must count only the replacement.
    @Test
    void zeroByteNonceReplacementOfCanonicalZeroNonce_isAccepted() {
        createTestAccounts(2, costOfOneTransferAtGasPrice(2));
        Transaction pending = createZeroNonceTransfer(1);
        Transaction replacement = Transaction.fromRaw(withZeroNonceSpelledAsZeroByte(createZeroNonceTransfer(2).getEncoded()));

        assertReplacesPendingTransaction(pending, replacement);
    }

    @Test
    void canonicalZeroNonceReplacementOfZeroByteNonce_isAccepted() {
        createTestAccounts(2, costOfOneTransferAtGasPrice(2));
        Transaction pending = Transaction.fromRaw(withZeroNonceSpelledAsZeroByte(createZeroNonceTransfer(1).getEncoded()));
        Transaction replacement = createZeroNonceTransfer(2);

        assertReplacesPendingTransaction(pending, replacement);
    }

    @Test
    void typedReplacementOfZeroByteNonce_isAccepted() {
        createTestAccounts(2, costOfOneTransferAtGasPrice(2));
        Transaction pending = Transaction.fromRaw(withZeroNonceSpelledAsZeroByte(createZeroNonceTransfer(1).getEncoded()));
        Transaction replacement = new co.rsk.test.builders.TransactionBuilder()
                .sender(createAccount(1))
                .receiver(createAccount(2))
                .nonce(0)
                .value(BigInteger.valueOf(ZERO_NONCE_TRANSFER_VALUE))
                .transactionType((byte) 0x02)
                .maxFeePerGas(BigInteger.TWO)
                .maxPriorityFeePerGas(BigInteger.TWO)
                .build();

        assertReplacesPendingTransaction(pending, replacement);
    }

    @Test
    void replacementOfZeroByteNonceFromPublicConstructor_isAccepted() {
        createTestAccounts(2, costOfOneTransferAtGasPrice(2));
        Transaction pending = withNonceBytes(createZeroNonceTransfer(1), new byte[]{0x00}, createAccount(1));
        Transaction replacement = createZeroNonceTransfer(2);
        Assertions.assertArrayEquals(new byte[]{0x00}, pending.getNonce());
        Assertions.assertArrayEquals(new byte[0], replacement.getNonce());

        assertReplacesPendingTransaction(pending, replacement);
    }

    @Test
    void checkTxWithHighGasLimitIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 0, BigInteger.valueOf(3000001));
        createAccount(2);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction's gas limit of 3000001 is higher than the block's gas limit of 3000000", result.getErrorMessage());

        List<Transaction> pending = transactionPool.getPendingTransactions();
        Assertions.assertTrue(pending.isEmpty());
    }

    @Test
    void checkTxWithHighNonceIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 2, 1000, 16);
        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction nonce too high", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void checkTxWithLowNonceIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Transaction tx = createSampleTransaction(1, 2, 3000, 0);

        repository.increaseNonce(tx.getSender());

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction nonce too low", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void checkRemascTxIsRejected() {
        RemascTransaction tx = new RemascTransaction(10);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction is a remasc transaction", result.getErrorMessage());
    }

    @Test
    void checkTxWithLowGasPriceIsRejected() {
        Block newBest = new BlockBuilder(null, null, null)
                .parent(transactionPool.getBestBlock()).minGasPrice(BigInteger.valueOf(100)).build();
        transactionPool.processBest(newBest);

        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransactionWithGasPrice(1, 2, 1000, 0, 1);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction's gas price lower than block's minimum", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
    }

    @Test
    void checkTxFromAccountWithLowBalanceIsRejected() {
        Coin balance = Coin.valueOf(1000);
        createTestAccounts(2, balance);
        Transaction tx = createSampleTransaction(1, 2, 10000, 0);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
    }

    @Test
    void checkTxFromNullStateIsRejected() {
        Transaction tx = createSampleTransaction(1, 2, 1000, 0);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("the sender account doesn't exist", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
    }

    @Test
    void checkTxWithHighIntrinsicGasIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        // basic tx cost is 21000, set the gas limit below that
        Transaction tx = createSampleTransaction(1, 2, 1000, 0, BigInteger.valueOf(20000));

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("transaction's basic cost is above the gas limit", result.getErrorMessage());

        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
    }

    @Test
    void checkTxWhichCanNotBePaidIsRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        // basic tx cost is 21000
        Transaction tx1 = createSampleTransaction(1, 2, 500000 - 21000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 500001 - 21000, 1);

        transactionPool.addTransaction(tx1);
        TransactionPoolAddResult result = transactionPool.addTransaction(tx2);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", result.getErrorMessage());

        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void pendingCostOfFeeCappedTxsAccumulatesAtTheMaxFeePerGasCeiling() {
        createTestAccounts(2, Coin.valueOf(1_000_000));

        Transaction tx1 = feeCappedTx(0);
        Transaction tx2 = feeCappedTx(1);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded(),
                "one transaction at the ceiling fits in the balance");

        TransactionPoolAddResult result = transactionPool.addTransaction(tx2);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", result.getErrorMessage());
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
    }

    @Test
    void pendingStateChargesFeeCappedTxsAtTheBestBlocksMinimumGasPrice() {
        Coin balance = Coin.valueOf(1_000_000);
        createTestAccounts(2, balance);
        Block best = new BlockBuilder(null, null, null)
                .parent(blockChain.getBestBlock())
                .minGasPrice(BigInteger.TEN)
                .build();
        transactionPool.processBest(best);

        Assertions.assertTrue(transactionPool.addTransaction(feeCappedTx(0)).transactionsWereAdded());

        // base fee 10 plus the whole tip of 1, under the fee cap of 30
        Coin charged = Coin.valueOf(11).multiply(BigInteger.valueOf(21000));
        Assertions.assertEquals(balance.subtract(charged),
                transactionPool.getPendingState().getBalance(createAccount(1).getAddress()),
                "the pending block must carry the best block's minimum gas price as its base fee");
    }


    @Test
    void aDynamicFeeTxIsReplacedOnlyWhenThePriceItPaysIsBumped() {
        createTestAccounts(2, Coin.valueOf(10_000_000));
        Block best = new BlockBuilder(null, null, null)
                .parent(blockChain.getBestBlock())
                .minGasPrice(BigInteger.TEN)
                .build();
        transactionPool.processBest(best);
        Transaction pending = dynamicFeeTx(0, 1, 30);
        Transaction sameTipHigherMaxFeePerGas = dynamicFeeTx(0, 1, 100);
        Transaction higherTip = dynamicFeeTx(0, 6, 30);
        Assertions.assertTrue(transactionPool.addTransaction(pending).transactionsWereAdded());

        TransactionPoolAddResult rejected = transactionPool.addTransaction(sameTipHigherMaxFeePerGas);

        // both pay 10 + 1 = 11
        Assertions.assertFalse(rejected.transactionsWereAdded());
        Assertions.assertEquals("gas price not enough to bump transaction", rejected.getErrorMessage());

        TransactionPoolAddResult replaced = transactionPool.addTransaction(higherTip);

        // 10 + 6 = 16 clears the 40% bump over 11
        Assertions.assertTrue(replaced.transactionsWereAdded(), replaced.getErrorMessage());
        List<Transaction> pendingTransactions = transactionPool.getPendingTransactions();
        Assertions.assertEquals(1, pendingTransactions.size());
        Assertions.assertEquals(higherTip.getHash(), pendingTransactions.get(0).getHash());
    }

    @Test
    void theBumpOfADynamicFeeTxIsMeasuredOverAPriceThatIncludesTheBaseFee() {
        createTestAccounts(2, Coin.valueOf(10_000_000));
        processBestWithMinimumGasPrice(10);
        Transaction pending = dynamicFeeTx(0, 1, 30);
        Assertions.assertTrue(transactionPool.addTransaction(pending).transactionsWereAdded());

        TransactionPoolAddResult result = transactionPool.addTransaction(dynamicFeeTx(0, 4, 30));

        // the price goes from 11 to 14 and the 40% bump needs 15, while the tips alone would clear it
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("gas price not enough to bump transaction", result.getErrorMessage());
        Assertions.assertEquals(List.of(pending), transactionPool.getPendingTransactions());
    }

    @Test
    void pendingStateExecutesDynamicFeeTxsByThePriceTheyPayAtTheBestBlocksMinimumGasPrice() {
        createTestAccounts(2, Coin.valueOf(10_000_000));
        processBestWithMinimumGasPrice(50);
        // at a base fee of 0 they pay 100 and 90, at a base fee of 50 they pay 120 and 140
        Transaction higherTip = dynamicFeeTx(createAccount(1), 0, 100, 120);
        Transaction higherMaxFeePerGas = dynamicFeeTx(createAccount(2), 0, 90, 200);
        Assertions.assertTrue(transactionPool.addTransaction(higherTip).pendingTransactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(higherMaxFeePerGas).pendingTransactionsWereAdded());
        clearInvocations(transactionExecutorFactory);

        // reading a balance is what executes the pending transactions
        transactionPool.getPendingState().getBalance(createAccount(1).getAddress());

        InOrder executions = inOrder(transactionExecutorFactory);
        executions.verify(transactionExecutorFactory).newInstance(eq(higherMaxFeePerGas), anyInt(), any(), any(), any(), anyLong());
        executions.verify(transactionExecutorFactory).newInstance(eq(higherTip), anyInt(), any(), any(), any(), anyLong());
    }

    @Test
    void pendingStateKeepsTheBestBlockItWasCreatedWithWhenANewOneArrivesBeforeItExecutes() {
        Coin balance = Coin.valueOf(10_000_000);
        createTestAccounts(2, balance);
        processBestWithMinimumGasPrice(10);
        Assertions.assertTrue(transactionPool.addTransaction(dynamicFeeTx(0, 1, 30)).pendingTransactionsWereAdded());
        PendingState pendingState = transactionPool.getPendingState();

        processBestWithMinimumGasPrice(50);

        // base fee 10 plus the tip of 1, where the new best block would charge the maxFeePerGas of 30
        Coin charged = Coin.valueOf(11).multiply(BigInteger.valueOf(21000));
        Assertions.assertEquals(balance.subtract(charged), pendingState.getBalance(createAccount(1).getAddress()));
    }

    private void processBestWithMinimumGasPrice(long minimumGasPrice) {
        transactionPool.processBest(new BlockBuilder(null, null, null)
                .parent(blockChain.getBestBlock())
                .minGasPrice(BigInteger.valueOf(minimumGasPrice))
                .build());
    }

    private static Transaction feeCappedTx(int nonce) {
        return dynamicFeeTx(nonce, 1, 30);
    }

    private static Transaction dynamicFeeTx(int nonce, long maxPriorityFeePerGas, long maxFeePerGas) {
        return dynamicFeeTx(createAccount(1), nonce, maxPriorityFeePerGas, maxFeePerGas);
    }

    private static Transaction dynamicFeeTx(Account sender, int nonce, long maxPriorityFeePerGas, long maxFeePerGas) {
        return new TransactionBuilder()
                .sender(sender)
                .receiver(createAccount(2))
                .nonce(nonce)
                .value(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(21000))
                .transactionType(TransactionType.TYPE_2.getByteCode())
                .maxPriorityFeePerGas(BigInteger.valueOf(maxPriorityFeePerGas))
                .maxFeePerGas(BigInteger.valueOf(maxFeePerGas))
                .build();
    }

    @Test
    void checkTxBumpIsNotConsideredOnTotalCosts() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        // basic tx cost is 21000
        int basicCost = 21000;
        int gasPrice = 500000 / basicCost;
        int gasPriceBumped = (int) (gasPrice * 1.4);

        // tx cost: 483000, accumulated after: 483000
        Transaction tx1 = createSampleTransactionWithGasPrice(1, 2, 0, 0, gasPrice);
        // tx cost: 672000, accumulated after: 672000 (replaced tx cost is skipped from calculations
        Transaction tx1Replaced = createSampleTransactionWithGasPrice(1, 2, 0, 0, gasPriceBumped);
        // tx cost: 483000, accumulated after: 1155000 (not enough balance for this tx)
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 2, 0, 1, gasPrice);

        TransactionPoolAddResult resultTx1 = transactionPool.addTransaction(tx1);
        Assertions.assertTrue(resultTx1.transactionsWereAdded(), "tx1 should be added, balance is enough for its cost");
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());

        TransactionPoolAddResult resultTx1Replaced = transactionPool.addTransaction(tx1Replaced);
        Assertions.assertTrue(resultTx1Replaced.transactionsWereAdded(), "tx1Replaced should be added, it was replacing a pending tx and balance is enough for its new cost (replaced tx cost should be skipped from calculations)");
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());

        TransactionPoolAddResult resultTx2 = transactionPool.addTransaction(tx2);
        Assertions.assertFalse(resultTx2.transactionsWereAdded(), "tx2 should NOT be added, with tx1Replaced bumped price there should not be enough balance to pay for both tx1Replaced and tx2");
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", resultTx2.getErrorMessage());
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void staleTxCostIsNotCountedInBalanceCheck() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Account sender = createAccount(1);
        Transaction stale = createSampleTransaction(1, 2, 479_000, 0); // costs 500,000
        Assertions.assertTrue(transactionPool.addTransaction(stale).pendingTransactionsWereAdded());
        repository.increaseNonce(sender.getAddress());

        // costs 500,001, which the balance covers on its own
        TransactionPoolAddResult result = transactionPool.addTransaction(createSampleTransaction(1, 2, 479_001, 1));
        Assertions.assertTrue(result.pendingTransactionsWereAdded(), result.getErrorMessage());
    }

    @Test
    void validPendingTxCostIsStillCountedNextToStaleTx() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Account sender = createAccount(1);
        Transaction stale = createSampleTransaction(1, 2, 79_000, 0); // costs 100,000
        Assertions.assertTrue(transactionPool.addTransaction(stale).pendingTransactionsWereAdded());
        repository.increaseNonce(sender.getAddress());

        // each costs 300,000, so the valid pending cost is 600,000
        TransactionPoolAddResult first = transactionPool.addTransaction(createSampleTransaction(1, 2, 279_000, 1));
        Assertions.assertTrue(first.pendingTransactionsWereAdded(), first.getErrorMessage());
        TransactionPoolAddResult second = transactionPool.addTransaction(createSampleTransaction(1, 2, 279_000, 2));
        Assertions.assertTrue(second.pendingTransactionsWereAdded(), second.getErrorMessage());

        // costs 400,001, so the valid total is 1,000,001 and exceeds the balance even without the stale cost
        TransactionPoolAddResult result = transactionPool.addTransaction(createSampleTransaction(1, 2, 379_001, 3));
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", result.getErrorMessage());
    }

    @Test
    void severalStaleTxCostsAreNotCountedInBalanceCheck() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Account sender = createAccount(1);
        Transaction stale0 = createSampleTransaction(1, 2, 579_000, 0); // costs 600,000
        Transaction stale1 = createSampleTransaction(1, 2, 79_000, 1); // costs 100,000
        Assertions.assertTrue(transactionPool.addTransaction(stale0).pendingTransactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(stale1).pendingTransactionsWereAdded());
        repository.increaseNonce(sender.getAddress());
        repository.increaseNonce(sender.getAddress());

        // costs 500,000: the balance covers it alone, but not next to the nonce 0 stale tx (1,100,000)
        TransactionPoolAddResult result = transactionPool.addTransaction(createSampleTransaction(1, 2, 479_000, 2));
        Assertions.assertTrue(result.pendingTransactionsWereAdded(), result.getErrorMessage());
    }

    @Test
    void missingSenderAccountHasZeroBalanceInBalanceCheck() {
        TransactionPoolImpl pool = createPoolWithFreeBridgeTxs();
        Account sender = new AccountBuilder().name(FREE_BRIDGE_TX_SENDER).build();
        Assertions.assertNull(repository.getAccountState(sender.getAddress()));

        TransactionPoolAddResult free = pool.addTransaction(createBridgeTransaction(sender, 0, 0));
        Assertions.assertTrue(free.pendingTransactionsWereAdded(), free.getErrorMessage());

        // costs 1, which a zero balance cannot pay
        TransactionPoolAddResult result = pool.addTransaction(createBridgeTransaction(sender, 1, 1));
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", result.getErrorMessage());
    }

    @Test
    void missingSenderAccountHasNonceZeroInBalanceCheck() {
        TransactionPoolImpl pool = createPoolWithFreeBridgeTxs();
        Account sender = new AccountBuilder().name(FREE_BRIDGE_TX_SENDER).build();
        repository.addBalance(sender.getAddress(), Coin.valueOf(1_000_000));
        TransactionPoolAddResult pooled = pool.addTransaction(createBridgeTransaction(sender, 500_000, 0));
        Assertions.assertTrue(pooled.pendingTransactionsWereAdded(), pooled.getErrorMessage());

        // the account disappears, as after a reorg onto a chain without it, while its tx stays pooled
        repository.delete(sender.getAddress());
        Assertions.assertNull(repository.getAccountState(sender.getAddress()));

        // the nonce 0 tx is not stale for a missing account, so its 500,000 still counts against a zero balance
        TransactionPoolAddResult result = pool.addTransaction(createBridgeTransaction(sender, 0, 1));
        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("insufficient funds to pay for pending and new transactions", result.getErrorMessage());
    }

    @Test
    void aNewTxIsAddedInTxPoolAndShouldBeAddedInCache() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);
        Account account1 = createAccount(1);
        Transaction tx = createSampleTransaction(1, 2, 1000, 0);
        transactionPool.addTransaction(tx);

        Assertions.assertNotNull(signatureCache.getSender(tx));
        Assertions.assertArrayEquals(signatureCache.getSender(tx).getBytes(), account1.getAddress().getBytes());
    }

    @Test
    void twoTxsAreAddedInTxPoolAndShouldBeAddedInCache() {
        Coin balance = Coin.valueOf(1000000);
        Account account1 = createAccount(1);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 1000, 1);

        transactionPool.addTransaction(tx1);
        transactionPool.addTransaction(tx2);

        Assertions.assertNotNull(signatureCache.getSender(tx1));
        Assertions.assertNotNull(signatureCache.getSender(tx2));
        Assertions.assertArrayEquals(signatureCache.getSender(tx1).getBytes(), account1.getAddress().getBytes());
        Assertions.assertArrayEquals(signatureCache.getSender(tx2).getBytes(), account1.getAddress().getBytes());
    }

    @Test
    void invalidTxsIsSentAndShouldntBeInCache() {
        Coin balance = Coin.valueOf(0);
        createTestAccounts(2, balance);
        Transaction tx1 = createSampleTransaction(1, 2, 1000, 1);
        transactionPool.addTransaction(tx1);
        Assertions.assertNotNull(signatureCache.getSender(tx1));
    }

    @Test
    void remascTxIsReceivedAndShouldntBeInCache() {
        RemascTransaction tx = new RemascTransaction(10);
        transactionPool.addTransaction(tx);

        Assertions.assertNotNull(signatureCache.getSender(tx));
        verify(signatureCache, times(0)).storeSender(tx);

        signatureCache.storeSender(tx);
        Assertions.assertNotNull(signatureCache.getSender(tx));
    }

    @Test
    void firstTxIsRemovedWhenTheCacheLimitSizeIsExceeded() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(6005, balance);
        Transaction tx = createSampleTransaction(1, 2, 1, 0);
        transactionPool.addTransaction(tx);

        for (int i = 0; i < MAX_CACHE_SIZE; i++) {
            if (i == MAX_CACHE_SIZE - 1) {
                Assertions.assertNotNull(signatureCache.getSender(tx));
            }
            Transaction sampleTransaction = createSampleTransaction(i + 2, 2, 1, 1);
            TransactionPoolAddResult result = transactionPool.addTransaction(sampleTransaction);
            Assertions.assertTrue(result.transactionsWereAdded());
        }

        Assertions.assertNotNull(signatureCache.getSender(tx));
    }

    private static final long ZERO_NONCE_TRANSFER_VALUE = 1000;
    private static final long TRANSFER_GAS_LIMIT = 21000;

    private static Transaction createZeroNonceTransfer(long gasPrice) {
        return createSampleTransactionWithGasPrice(1, 2, ZERO_NONCE_TRANSFER_VALUE, 0, gasPrice);
    }

    // enough for one transfer at gasPrice, not for that transfer plus the one it replaces
    private static Coin costOfOneTransferAtGasPrice(long gasPrice) {
        return Coin.valueOf(ZERO_NONCE_TRANSFER_VALUE + gasPrice * TRANSFER_GAS_LIMIT);
    }

    // a signed legacy copy of template whose nonce field holds exactly nonceBytes
    private static Transaction withNonceBytes(Transaction template, byte[] nonceBytes, Account signer) {
        Transaction tx = new Transaction(
                nonceBytes,
                template.getGasPrice(),
                template.getGasLimit(),
                template.getReceiveAddress(),
                template.getValue(),
                template.getData(),
                template.getChainId(),
                false,
                TransactionTypePrefix.legacy(),
                null,
                null,
                null,
                null);
        tx.sign(signer.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private void assertReplacesPendingTransaction(Transaction pending, Transaction replacement) {
        Assertions.assertTrue(transactionPool.addTransaction(pending).pendingTransactionsWereAdded());

        TransactionPoolAddResult result = transactionPool.addTransaction(replacement);

        Assertions.assertTrue(result.pendingTransactionsWereAdded(), result.getErrorMessage());
        List<Transaction> pendingTransactions = transactionPool.getPendingTransactions();
        Assertions.assertEquals(1, pendingTransactions.size());
        Assertions.assertEquals(replacement.getHash(), pendingTransactions.get(0).getHash());
    }

    /**
     * Builds a pool where bridge txs from a regtest federation change authorizer are free, because bridge txs are
     * unpaid. The pool admits such txs from a sender with no account.
     */
    private TransactionPoolImpl createPoolWithFreeBridgeTxs() {
        RskSystemProperties config = spy(rskTestContext.getRskSystemProperties());
        when(config.getActivationConfig()).thenReturn(ActivationConfigsForTest.allBut(ConsensusRule.ARE_BRIDGE_TXS_PAID));
        TransactionPoolImpl pool = new TransactionPoolImpl(
                config,
                rskTestContext.getRepositoryLocator(),
                rskTestContext.getBlockStore(),
                rskTestContext.getBlockFactory(),
                rskTestContext.getCompositeEthereumListener(),
                rskTestContext.getTransactionExecutorFactory(),
                signatureCache,
                10,
                100,
                quotaChecker,
                Mockito.mock(GasPriceTracker.class));
        pool.processBest(blockChain.getBestBlock());
        return pool;
    }

    private static Transaction createBridgeTransaction(Account sender, long value, int nonce) {
        return new TransactionBuilder()
                .sender(sender)
                .receiverAddress(PrecompiledContracts.BRIDGE_ADDR.getBytes())
                .nonce(nonce)
                .value(BigInteger.valueOf(value))
                .build();
    }

    private void createTestAccounts(int naccounts, Coin balance) {
        Repository track = repository.startTracking();

        for (int k = 1; k <= naccounts; k++) {
            Account account = createAccount(k);
            track.createAccount(account.getAddress());
            track.addBalance(account.getAddress(), balance);
        }

        track.commit();
    }

    @Test
    void addTransaction_addTwoTransactionsUnsorted_ResultWithPendingTransactionsSortedByNonce() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 0, 1000, 0, 1);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 0, 2000, 1, 2);

        TransactionPoolAddResult result1 = transactionPool.addTransaction(tx2);

        Assertions.assertTrue(result1.queuedTransactionsWereAdded());
        Assertions.assertTrue(!result1.pendingTransactionsWereAdded());
        Assertions.assertEquals(1, result1.getQueuedTransactionsAdded().size());
        Assertions.assertEquals(result1.getQueuedTransactionsAdded().get(0), tx2);
        Assertions.assertEquals(1, transactionPool.getQueuedTransactions().size());
        Assertions.assertEquals(tx2, transactionPool.getQueuedTransactions().get(0));
        Assertions.assertEquals(0, transactionPool.getPendingTransactions().size());
        Assertions.assertNotNull(signatureCache.getSender(tx2));

        TransactionPoolAddResult result2 = transactionPool.addTransaction(tx1);

        Assertions.assertTrue(!result2.queuedTransactionsWereAdded());
        Assertions.assertTrue(result2.pendingTransactionsWereAdded());
        Assertions.assertEquals(2, result2.getPendingTransactionsAdded().size());
        Assertions.assertEquals(result2.getPendingTransactionsAdded().get(0), tx1);
        Assertions.assertEquals(result2.getPendingTransactionsAdded().get(1), tx2);
        Assertions.assertEquals(0, transactionPool.getQueuedTransactions().size());
        Assertions.assertEquals(2, transactionPool.getPendingTransactions().size());
        Assertions.assertEquals(tx1, transactionPool.getPendingTransactions().get(0));
        Assertions.assertEquals(tx2, transactionPool.getPendingTransactions().get(1));
        Assertions.assertNotNull(signatureCache.getSender(tx1));
        Assertions.assertNotNull(signatureCache.getSender(tx2));
    }

    @Test
    void addTransactions_addTwoTransactionsUnsorted_pendingTransactionsSortedByNonce() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 0, 1000, 0, 1);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 0, 2000, 1, 2);

        List<Transaction> result = transactionPool.addTransactions(Arrays.asList(tx2, tx1));

        Assertions.assertEquals(2, result.size());
        Assertions.assertEquals(0, transactionPool.getQueuedTransactions().size());
        Assertions.assertEquals(2, transactionPool.getPendingTransactions().size());
        Assertions.assertEquals(tx1, transactionPool.getPendingTransactions().get(0));
        Assertions.assertEquals(tx2, transactionPool.getPendingTransactions().get(1));
        Assertions.assertNotNull(signatureCache.getSender(tx1));
        Assertions.assertNotNull(signatureCache.getSender(tx2));
    }

    @Test
    void delegatedAccount_addFirstPendingTransactionAccepted() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx = createSampleTransaction(1, 2, 1000, 0);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertTrue(result.transactionsWereAdded());
        Assertions.assertTrue(result.pendingTransactionsWereAdded());
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_addTransactionWithNonceGapRejected() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx = createSampleTransaction(1, 2, 1000, 1);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("gapped-nonce transaction from delegated account", result.getErrorMessage());
        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_addSecondTransactionRejectedWhenFirstIsPending() {
        createTestAccounts(2,  Coin.valueOf(1000000));

        makeAccountDelegated(1, 2);

        Transaction tx1 = createSampleTransaction(1, 2, 1000, 0);
        Transaction tx2 = createSampleTransaction(1, 2, 1000, 1);

        TransactionPoolAddResult result1 = transactionPool.addTransaction(tx1);
        TransactionPoolAddResult result2 = transactionPool.addTransaction(tx2);

        Assertions.assertTrue(result1.transactionsWereAdded());
        Assertions.assertFalse(result2.transactionsWereAdded());
        Assertions.assertEquals("delegated account already has a transaction in the pool", result2.getErrorMessage());
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccounts_eachAccountCanHaveOneTransaction() {
        createTestAccounts(3, Coin.valueOf(1000000));

        makeAccountDelegated(1, 3);
        makeAccountDelegated(2, 3);

        Transaction tx1 = createSampleTransaction(1, 3, 1000, 0);
        Transaction tx2 = createSampleTransaction(2, 3, 1000, 0);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(tx2).transactionsWereAdded());

        Assertions.assertEquals(2, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx2));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void nonDelegatedAccount_addTransactionWithNonceGapAcceptedAsQueued() {
        createTestAccounts(2,  Coin.valueOf(1000000));

        Transaction tx = createSampleTransaction(1, 2, 1000, 1);

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertTrue(result.transactionsWereAdded());
        Assertions.assertTrue(result.queuedTransactionsWereAdded());
        Assertions.assertTrue(transactionPool.getPendingTransactions().isEmpty());
        Assertions.assertEquals(1, transactionPool.getQueuedTransactions().size());
        Assertions.assertTrue(transactionPool.getQueuedTransactions().contains(tx));
    }

    @Test
    void delegatedAccount_queuedTransactionDroppedOnNewBestBlock() {
        createTestAccounts(2, Coin.valueOf(1000000));
        Transaction queued = createSampleTransaction(1, 2, 1000, 1);
        Assertions.assertTrue(transactionPool.addTransaction(queued).queuedTransactionsWereAdded());

        makeAccountDelegated(1, 2);
        Block block = new BlockBuilder(null, null, null).parent(blockChain.getBestBlock()).build();
        transactionPool.processBest(block);

        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void emptyPool_newBestBlockDoesNotReadState() {
        RepositoryLocator repositoryLocator = rskTestContext.getRepositoryLocator();
        clearInvocations(repositoryLocator);

        Block block = new BlockBuilder(null, null, null).parent(blockChain.getBestBlock()).build();
        transactionPool.processBest(block);

        verify(repositoryLocator, never()).snapshotAt(any());
    }

    @Test
    void delegatedAccount_replacementTransactionWithValidGasBumpAcceptedAndOnlyOneTransactionRemainsInPool() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 2, 1000, 0, 1);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 2, 2000, 0, 2);

        TransactionPoolAddResult result1 = transactionPool.addTransaction(tx1);
        TransactionPoolAddResult result2 = transactionPool.addTransaction(tx2);

        Assertions.assertTrue(result1.transactionsWereAdded());
        Assertions.assertTrue(result2.transactionsWereAdded());

        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx2));
        Assertions.assertFalse(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_replacementTransactionWithInsufficientGasBumpRejected() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 2, 1000, 0, 10);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 2, 2000, 0, 10);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded());

        TransactionPoolAddResult result = transactionPool.addTransaction(tx2);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("gas price not enough to bump transaction", result.getErrorMessage());
        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertFalse(transactionPool.getPendingTransactions().contains(tx2));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_replacementAcceptedButDifferentNonceStillRejected() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 2, 1000, 0, 1);
        Transaction tx1Replacement = createSampleTransactionWithGasPrice(1, 2, 2000, 0, 2);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 2, 3000, 1, 3);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(tx1Replacement).transactionsWereAdded());

        TransactionPoolAddResult result = transactionPool.addTransaction(tx2);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertEquals("delegated account already has a transaction in the pool", result.getErrorMessage());

        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx1Replacement));
        Assertions.assertFalse(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertFalse(transactionPool.getPendingTransactions().contains(tx2));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_replacementTransactionChecksQuotaAsReplacement() {
        createTestAccounts(2, Coin.valueOf(1000000));
        makeAccountDelegated(1, 2);

        Transaction tx1 = createSampleTransactionWithGasPrice(1, 2, 1000, 0, 1);
        Transaction tx2 = createSampleTransactionWithGasPrice(1, 2, 2000, 0, 2);

        Assertions.assertTrue(transactionPool.addTransaction(tx1).transactionsWereAdded());
        Assertions.assertTrue(transactionPool.addTransaction(tx2).transactionsWereAdded());

        verify(quotaChecker).acceptTx(eq(tx1), isNull(), any());
        verify(quotaChecker).acceptTx(eq(tx2), eq(tx1), any());

        Assertions.assertEquals(1, transactionPool.getPendingTransactions().size());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(tx2));
        Assertions.assertFalse(transactionPool.getPendingTransactions().contains(tx1));
        Assertions.assertTrue(transactionPool.getQueuedTransactions().isEmpty());
    }

    @Test
    void delegatedAccount_staleTransactionWithConsumedNonceDoesNotBlockNextNonce() {
        createTestAccounts(2, Coin.valueOf(1000000));
        Account sender = createAccount(1);

        Transaction staleTx = createSampleTransaction(1, 2, 1000, 0);
        Assertions.assertTrue(transactionPool.addTransaction(staleTx).pendingTransactionsWereAdded());

        // a sponsor's authorization tuple consumes nonce 0 and delegates the account;
        // the account's own nonce-0 tx is never mined and stays in the pool
        repository.increaseNonce(sender.getAddress());
        makeAccountDelegated(1, 2);

        Transaction nextTx = createSampleTransaction(1, 2, 1000, 1);
        TransactionPoolAddResult result = transactionPool.addTransaction(nextTx);

        Assertions.assertTrue(result.pendingTransactionsWereAdded(), result.getErrorMessage());
        Assertions.assertTrue(transactionPool.getPendingTransactions().contains(nextTx));
    }

    @Test
    void delegatedAccount_staleQueuedTransactionWithConsumedNonceDoesNotBlockNextNonce() {
        createTestAccounts(2, Coin.valueOf(1000000));
        Account sender = createAccount(1);

        Transaction staleQueuedTx = createSampleTransaction(1, 2, 1000, 1);
        Assertions.assertTrue(transactionPool.addTransaction(staleQueuedTx).queuedTransactionsWereAdded());

        repository.increaseNonce(sender.getAddress());
        repository.increaseNonce(sender.getAddress());
        makeAccountDelegated(1, 2);

        Transaction nextTx = createSampleTransaction(1, 2, 1000, 2);
        TransactionPoolAddResult result = transactionPool.addTransaction(nextTx);

        Assertions.assertTrue(result.pendingTransactionsWereAdded(), result.getErrorMessage());
    }

    @Test
    void delegatedAccount_liveQueuedTransactionOccupiesSlotUntilNextBestBlock() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Transaction queued = createSampleTransaction(1, 2, 1000, 2);
        Assertions.assertTrue(transactionPool.addTransaction(queued).queuedTransactionsWereAdded());
        // the state changes without a new best block, which a node only sees inside processBest
        makeAccountDelegated(1, 2);

        Transaction next = createSampleTransaction(1, 2, 1000, 0);
        TransactionPoolAddResult r = transactionPool.addTransaction(next);
        Assertions.assertFalse(r.transactionsWereAdded());
        Assertions.assertEquals("delegated account already has a transaction in the pool", r.getErrorMessage());

        Block block = new BlockBuilder(null, null, null).parent(blockChain.getBestBlock()).build();
        transactionPool.processBest(block);

        r = transactionPool.addTransaction(next);
        Assertions.assertTrue(r.pendingTransactionsWereAdded(), r.getErrorMessage());
        Assertions.assertEquals(List.of(next), transactionPool.getPendingTransactions());
    }

    @Test
    void delegatedAccount_staleCostIsNotCountedInBalanceCheck() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Account sender = createAccount(1);
        Transaction stale = createSampleTransaction(1, 2, 479_000, 0); // costs 500,000
        Assertions.assertTrue(transactionPool.addTransaction(stale).pendingTransactionsWereAdded());
        repository.increaseNonce(sender.getAddress());
        makeAccountDelegated(1, 2);

        // costs 500,001, which the balance covers on its own
        TransactionPoolAddResult r = transactionPool.addTransaction(createSampleTransaction(1, 2, 479_001, 1));
        Assertions.assertTrue(r.pendingTransactionsWereAdded(), r.getErrorMessage());
    }

    @Test
    void nonDelegatedAccount_staleCostIsNotCountedInBalanceCheck() {
        createTestAccounts(2, Coin.valueOf(1_000_000));
        Account sender = createAccount(1);
        Transaction stale = createSampleTransaction(1, 2, 479_000, 0); // costs 500,000
        Assertions.assertTrue(transactionPool.addTransaction(stale).pendingTransactionsWereAdded());
        repository.increaseNonce(sender.getAddress());

        // costs 500,001, which the balance covers on its own
        TransactionPoolAddResult r = transactionPool.addTransaction(createSampleTransaction(1, 2, 479_001, 1));
        Assertions.assertTrue(r.pendingTransactionsWereAdded(), r.getErrorMessage());
    }

    @Test
    void addTransaction_withNonCanonicalNonce_isRejected() {
        Coin balance = Coin.valueOf(1000000);
        createTestAccounts(2, balance);

        Account sender = createAccount(1);
        Account receiver = createAccount(2);

        // Structured ingress minimises the nonce (TransactionInput.resolveNonceBytes), so the
        // builder can no longer express a non-canonical one. The validator under test guards raw
        // ingress, where such a nonce still arrives on the legacy path, so the fixture is signed
        // with the raw field and then round-tripped through Transaction.fromRaw — the same entry
        // point eth_sendRawTransaction and the P2P handler use.
        Transaction signed = new Transaction(
                new byte[9],
                Coin.valueOf(1),
                BigInteger.valueOf(21000).toByteArray(),
                receiver.getAddress(),
                Coin.valueOf(1000),
                null,
                Constants.REGTEST_CHAIN_ID,
                false,
                TransactionTypePrefix.legacy(),
                null,
                null,
                null,
                null);
        signed.sign(sender.getEcKey().getPrivKeyBytes());

        Transaction tx = Transaction.fromRaw(signed.getEncoded());

        // Legacy raw ingress accepts the non-minimal nonce; rejecting it is the pool's job.
        Assertions.assertArrayEquals(new byte[9], tx.getNonce());

        TransactionPoolAddResult result = transactionPool.addTransaction(tx);

        Assertions.assertFalse(result.transactionsWereAdded());
        Assertions.assertTrue(result.getErrorMessage().contains("nonce"));

        List<Transaction> pending = transactionPool.getPendingTransactions();
        Assertions.assertTrue(pending.isEmpty());

        List<Transaction> queued = transactionPool.getQueuedTransactions();
        Assertions.assertTrue(queued.isEmpty());
    }

    private void makeAccountDelegated(int senderAccountId, int delegateAccountId) {
        Account sender = createAccount(senderAccountId);
        Account delegate = createAccount(delegateAccountId);

        // a set code authorization writes the delegation code and the delegation authority flag together
        repository.saveCode(
                sender.getAddress(),
                DelegationCodeResolver.createDelegatedCode(delegate.getAddress())
        );
        repository.setDelegationAuthority(sender.getAddress());
    }
}
