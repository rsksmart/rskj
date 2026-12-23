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

import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP126;
import static org.ethereum.config.blockchain.upgrades.ConsensusRule.RSKIP144;
import static org.ethereum.util.ByteUtil.EMPTY_BYTE_ARRAY;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;

import org.bouncycastle.util.BigIntegers;
import org.ethereum.config.Constants;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Account;
import org.ethereum.core.AccountState;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockHeader;
import org.ethereum.core.BlockHeaderV2;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.Blockchain;
import org.ethereum.core.DelegationCodeResolver;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.Repository;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionExecutor;
import org.ethereum.core.TransactionPool;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.cryptohash.Keccak256;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.db.MutableRepository;
import org.ethereum.listener.TestCompositeEthereumListener;
import org.ethereum.net.eth.message.StatusMessage;
import org.ethereum.net.message.Message;
import org.ethereum.net.p2p.HelloMessage;
import org.ethereum.net.rlpx.Node;
import org.ethereum.net.server.Channel;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.util.RskTestFactory;
import org.ethereum.vm.DataWord;
import org.ethereum.vm.GasCost;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.typesafe.config.ConfigValueFactory;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.config.RskSystemProperties;
import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.core.types.bytes.Bytes;
import co.rsk.db.MutableTrieImpl;
import co.rsk.db.RepositoryLocator;
import co.rsk.db.RepositorySnapshot;
import co.rsk.db.StateRootHandler;
import co.rsk.db.StateRootsStoreImpl;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.peg.BtcBlockStoreWithCache.Factory;
import co.rsk.peg.RepositoryBtcBlockStoreWithCache;
import co.rsk.peg.union.UnionBridgeStorageIndexKey;
import co.rsk.remasc.RemascTransaction;
import co.rsk.test.World;
import co.rsk.test.dsl.DslParser;
import co.rsk.test.dsl.WorldDslProcessor;
import co.rsk.trie.Trie;
import co.rsk.trie.TrieStore;
import co.rsk.trie.TrieStoreImpl;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;

/**
 * Created by ajlopez on 29/07/2016.
 */
public class BlockExecutorTest {
    private static final byte[] EMPTY_TRIE_HASH = sha3(RLP.encodeElement(EMPTY_BYTE_ARRAY));
    private static final boolean RSKIP_126_IS_ACTIVE = true;

    // One access-list entry: an address and one storage key. Its RLP is 58 bytes, charged at 80 gas per byte
    // (RSKIP-546), so a type-1 transfer uses 21,000 + 4,640 gas.
    private static final byte[] TYPE1_ACCESS_LIST = RLP.encodeList(RLP.encodeList(
            RLP.encodeElement(new byte[20]),
            RLP.encodeList(RLP.encodeElement(DataWord.ONE.getData()))));
    private static final long TYPE1_TX_GAS = 25_640L;
    // Type 2 pays min(maxFeePerGas, baseFee + maxPriorityFeePerGas) = min(3, 0 + 2) = 2 per gas: 21,000 x 2.
    private static final long TYPE2_TX_FEE = 42_000L;
    private static final long MIN_SEQUENTIAL_SET_GAS_LIMIT = Constants.regtest().getMinSequentialSetGasLimit();

    private final TestSystemProperties config = new TestSystemProperties();
    private final ActivationConfig activationConfig = spy(config.getActivationConfig());
    private final BlockFactory BLOCK_FACTORY = new BlockFactory(activationConfig);

    @TempDir
    public Path tempDir;

    private Blockchain blockchain;
    private TrieStore trieStore;
    private RepositorySnapshot repository;

    public static Account createAccount(String seed, Repository repository, Coin balance) {
        Account account = createAccount(seed);
        repository.createAccount(account.getAddress());
        repository.addBalance(account.getAddress(), balance);
        return account;
    }

    public static Account createAccount(String seed) {
        byte[] privateKeyBytes = HashUtil.keccak256(seed.getBytes());
        ECKey key = ECKey.fromPrivate(privateKeyBytes);
        return new Account(key);
    }

    private static Transaction createStrangeTransaction(
            Account sender, Account receiver,
            BigInteger value, BigInteger nonce, int strangeTransactionType) {
        byte[] privateKeyBytes = sender.getEcKey().getPrivKeyBytes();
        byte[] to = receiver.getAddress().getBytes();
        byte[] gasLimitData = BigIntegers.asUnsignedByteArray(BigInteger.valueOf(21000));
        byte[] valueData = BigIntegers.asUnsignedByteArray(value);

        if (strangeTransactionType == 0) {
            to = new byte[1]; // one zero
            to[0] = 127;
        } else if (strangeTransactionType == 1) {
            to = new byte[1024];
            java.util.Arrays.fill(to, (byte) -1); // fill with 0xff
        } else {
            // Bad encoding for value
            byte[] newValueData = new byte[1024];
            System.arraycopy(valueData, 0, newValueData, 1024 - valueData.length, valueData.length);
            valueData = newValueData;
        }

        Transaction tx = Transaction.builder()
                .nonce(nonce)
                .gasPrice(BigInteger.ONE)
                .gasLimit(gasLimitData)
                .receiveAddress(to)
                .value(valueData)
                .build(); // no data
        tx.sign(privateKeyBytes);
        return tx;
    }

    private static byte[] sha3(byte[] input) {
        Keccak256 digest = new Keccak256();
        digest.update(Bytes.of(input));
        return digest.digest();
    }

    @BeforeEach
    public void setUp() {
        RskTestFactory objects = new RskTestFactory(tempDir, config);
        blockchain = objects.getBlockchain();
        trieStore = objects.getTrieStore();
        repository = objects.getRepositoryLocator().snapshotAt(blockchain.getBestBlock().getHeader());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithoutTransaction(Boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        Block parent = blockchain.getBestBlock();
        Block block = new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(parent);
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertNotNull(result);
        Assertions.assertNotNull(result.getTransactionReceipts());
        Assertions.assertTrue(result.getTransactionReceipts().isEmpty());
        Assertions.assertArrayEquals(repository.getRoot(), parent.getStateRoot());
        Assertions.assertArrayEquals(repository.getRoot(), result.getFinalState().getHash().getBytes());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeForMining_whenTxExecutionThrowsError_isCaughtAndTxMarkedInvalid(boolean activeRskip144) {
        // A java.lang.Error (not just an Exception) thrown while executing a transaction must
        // be caught at the block-execution layer so block building does not abort: the
        // transaction is collected as invalid (so it can be evicted from the pending pool)
        // and execution continues with the remaining transactions.
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        Block block = getBlockWithOneTransaction(); // this changes the best block
        Block parent = blockchain.getBestBlock();
        Transaction tx = block.getTransactionsList().get(0);

        TransactionExecutor throwingExecutor = mock(TransactionExecutor.class);
        when(throwingExecutor.executeTransaction()).thenThrow(new OutOfMemoryError("simulated error during tx execution"));

        TransactionExecutorFactory factory = mock(TransactionExecutorFactory.class);
        // pre-RSKIP144 path (executeInternal) uses the 9-arg newInstance(...)
        when(factory.newInstance(any(), anyInt(), any(), any(), any(), anyLong(), anyBoolean(), anyInt(), any()))
                .thenReturn(throwingExecutor);
        // post-RSKIP144 mining path (executeForMiningAfterRSKIP144) uses the 11-arg newInstance(...)
        when(factory.newInstance(any(), anyInt(), any(), any(), any(), anyLong(), anyBoolean(), anyInt(), any(), anyBoolean(), anyLong()))
                .thenReturn(throwingExecutor);

        BlockExecutor executor = buildBlockExecutorWithFactory(factory, activeRskip144);

        BlockResult result = Assertions.assertDoesNotThrow(
                () -> executor.executeForMining(block, parent.getHeader(), true, false, false));

        Assertions.assertNotNull(result);
        Assertions.assertTrue(result.getInvalidTransactions().contains(tx));
    }

    @Test
    void execute_whenValidationTxThrowsError_propagatesInsteadOfRejectingBlock() {
        // During block validation, an Error (e.g. OutOfMemoryError) is non-deterministic across nodes
        // (heap-dependent), so it must NOT be turned into a block-invalidity verdict -that could split the
        // chain. It must propagate (fail-stop) instead. Mining, by contrast, recovers by dropping the tx
        // (covered by executeForMining_whenTxExecutionThrowsError_isCaughtAndTxMarkedInvalid).
        // pre-RSKIP144 validation goes through executeInternal, which is the path guarded by this rule.
        boolean activeRskip144 = false;
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        Block block = getBlockWithOneTransaction(); // this changes the best block
        Block parent = blockchain.getBestBlock();

        TransactionExecutor throwingExecutor = mock(TransactionExecutor.class);
        when(throwingExecutor.executeTransaction()).thenThrow(new OutOfMemoryError("simulated error during tx execution"));

        TransactionExecutorFactory factory = mock(TransactionExecutorFactory.class);
        when(factory.newInstance(any(), anyInt(), any(), any(), any(), anyLong(), anyBoolean(), anyInt(), any()))
                .thenReturn(throwingExecutor);

        BlockExecutor executor = buildBlockExecutorWithFactory(factory, activeRskip144);

        // discardInvalidTxs=false, acceptInvalidTransactions=false -> the block-validation path.
        Assertions.assertThrows(OutOfMemoryError.class,
                () -> executor.execute(null, 0, block, parent.getHeader(), false, false, false));
    }

    private BlockExecutor buildBlockExecutorWithFactory(TransactionExecutorFactory factory, boolean activeRskip144) {
        RskSystemProperties cfg = spy(config);
        doReturn(activationConfig).when(cfg).getActivationConfig();
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        doReturn(RSKIP_126_IS_ACTIVE).when(activationConfig).isActive(eq(RSKIP126), anyLong());
        StateRootHandler stateRootHandler = new StateRootHandler(cfg.getActivationConfig(),
                new StateRootsStoreImpl(new HashMapDB()));
        return new BlockExecutor(new RepositoryLocator(trieStore, stateRootHandler), factory, cfg);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithOneTransaction(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        executor.setRegisterProgramResults(false);
        Block block = getBlockWithOneTransaction(); // this changes the best block
        Block parent = blockchain.getBestBlock();

        Transaction tx = block.getTransactionsList().get(0);
        RskAddress account = tx.getSender();
        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertNotNull(result);
        Assertions.assertNotNull(result.getTransactionReceipts());
        Assertions.assertFalse(result.getTransactionReceipts().isEmpty());
        Assertions.assertEquals(1, result.getTransactionReceipts().size());

        Assertions.assertNull(executor.getProgramResult(tx.getHash()));

        TransactionReceipt receipt = result.getTransactionReceipts().get(0);
        Assertions.assertEquals(tx, receipt.getTransaction());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getGasUsed()).longValue());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getCumulativeGas()).longValue());
        Assertions.assertTrue(receipt.hasTxStatus() && receipt.isTxStatusOK() && receipt.isSuccessful());

        Assertions.assertEquals(21000, result.getGasUsed());
        Assertions.assertEquals(21000, result.getPaidFees().asBigInteger().intValueExact());

        Assertions.assertFalse(Arrays.equals(repository.getRoot(), result.getFinalState().getHash().getBytes()));

        byte[] calculatedLogsBloom = BlockExecutor.calculateLogsBloom(result.getTransactionReceipts());
        Assertions.assertEquals(256, calculatedLogsBloom.length);
        Assertions.assertArrayEquals(new byte[256], calculatedLogsBloom);

        AccountState accountState = repository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000), accountState.getBalance().asBigInteger());

        Repository finalRepository = new MutableRepository(trieStore,
                trieStore.retrieve(result.getFinalState().getHash().getBytes()).get());

        accountState = finalRepository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000 - 21000 - 10), accountState.getBalance().asBigInteger());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithOneTransactionAndCollectingProgramResults(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        executor.setRegisterProgramResults(true);
        Block block = getBlockWithOneTransaction(); // this changes the best block
        Block parent = blockchain.getBestBlock();

        Transaction tx = block.getTransactionsList().get(0);
        RskAddress account = tx.getSender();
        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertNotNull(result);
        Assertions.assertNotNull(result.getTransactionReceipts());
        Assertions.assertFalse(result.getTransactionReceipts().isEmpty());
        Assertions.assertEquals(1, result.getTransactionReceipts().size());

        Assertions.assertNotNull(executor.getProgramResult(tx.getHash()));
        executor.setRegisterProgramResults(false);

        TransactionReceipt receipt = result.getTransactionReceipts().get(0);
        Assertions.assertEquals(tx, receipt.getTransaction());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getGasUsed()).longValue());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getCumulativeGas()).longValue());
        Assertions.assertTrue(receipt.hasTxStatus() && receipt.isTxStatusOK() && receipt.isSuccessful());

        Assertions.assertEquals(21000, result.getGasUsed());
        Assertions.assertEquals(21000, result.getPaidFees().asBigInteger().intValueExact());

        Assertions.assertFalse(Arrays.equals(repository.getRoot(), result.getFinalState().getHash().getBytes()));

        byte[] calculatedLogsBloom = BlockExecutor.calculateLogsBloom(result.getTransactionReceipts());
        Assertions.assertEquals(256, calculatedLogsBloom.length);
        Assertions.assertArrayEquals(new byte[256], calculatedLogsBloom);

        AccountState accountState = repository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000), accountState.getBalance().asBigInteger());

        Repository finalRepository = new MutableRepository(trieStore,
                trieStore.retrieve(result.getFinalState().getHash().getBytes()).get());

        accountState = finalRepository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000 - 21000 - 10), accountState.getBalance().asBigInteger());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithTwoTransactions(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block block = getBlockWithTwoTransactions(); // this changes the best block
        Block parent = blockchain.getBestBlock();

        Transaction tx1 = block.getTransactionsList().get(0);
        Transaction tx2 = block.getTransactionsList().get(1);
        RskAddress account = tx1.getSender();
        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertNotNull(result);

        Assertions.assertNotNull(result.getTransactionReceipts());
        Assertions.assertFalse(result.getTransactionReceipts().isEmpty());
        Assertions.assertEquals(2, result.getTransactionReceipts().size());

        TransactionReceipt receipt = result.getTransactionReceipts().get(0);
        Assertions.assertEquals(tx1, receipt.getTransaction());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getGasUsed()).longValue());
        Assertions.assertEquals(21000, BigIntegers.fromUnsignedByteArray(receipt.getCumulativeGas()).longValue());
        Assertions.assertTrue(receipt.hasTxStatus() && receipt.isTxStatusOK() && receipt.isSuccessful());

        receipt = result.getTransactionReceipts().get(1);
        Assertions.assertEquals(tx2, receipt.getTransaction());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getGasUsed()).longValue());
        Assertions.assertEquals(42000, BigIntegers.fromUnsignedByteArray(receipt.getCumulativeGas()).longValue());
        Assertions.assertTrue(receipt.hasTxStatus() && receipt.isTxStatusOK() && receipt.isSuccessful());

        Assertions.assertEquals(42000, result.getGasUsed());
        Assertions.assertEquals(42000, result.getPaidFees().asBigInteger().intValueExact());

        // here is the problem: in the prior code repository root would never be
        // overwritten by childs
        // while the new code does overwrite the root.
        // Which semantic is correct ? I don't know

        Assertions.assertFalse(Arrays.equals(parent.getStateRoot(), result.getFinalState().getHash().getBytes()));

        byte[] calculatedLogsBloom = BlockExecutor.calculateLogsBloom(result.getTransactionReceipts());
        Assertions.assertEquals(256, calculatedLogsBloom.length);
        Assertions.assertArrayEquals(new byte[256], calculatedLogsBloom);

        AccountState accountState = repository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(60000), accountState.getBalance().asBigInteger());

        // here is the papa. my commit changes stateroot while previous commit did not.

        Repository finalRepository = new MutableRepository(trieStore,
                trieStore.retrieve(result.getFinalState().getHash().getBytes()).get());

        accountState = finalRepository.getAccountState(account);

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(60000 - 42000 - 20), accountState.getBalance().asBigInteger());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithNoSavingToStore(boolean activeRskip144) {
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        TrieStore trieStore = objects.getTrieStore();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        executor.executeAndFill(block, parent.getHeader());

        Assertions.assertEquals(Optional.empty(), trieStore.retrieve(block.getStateRoot()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithSavingToStore(boolean activeRskip144) {
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        TrieStore trieStore = objects.getTrieStore();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        BlockResult result = executor.execute(null, 0, block, parent.getHeader(), false, false, true);

        Assertions.assertEquals(trieStore.retrieve(block.getStateRoot()), Optional.of(result.getFinalState()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithOneTransaction(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);
        executor.executeAndFill(block, parent.getHeader());

        byte[] calculatedReceiptsRoot = BlockHashesHelper.calculateReceiptsTrieRoot(result.getTransactionReceipts(),
                true);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertArrayEquals(calculatedReceiptsRoot, block.getReceiptsRoot());
        Assertions.assertArrayEquals(result.getFinalState().getHash().getBytes(), block.getStateRoot());
        Assertions.assertEquals(result.getGasUsed(), block.getGasUsed());
        Assertions.assertEquals(result.getPaidFees(), block.getFeesPaidToMiner());
        Assertions.assertArrayEquals(BlockExecutor.calculateLogsBloom(result.getTransactionReceipts()),
                block.getLogBloom());

        Assertions.assertEquals(3000000, new BigInteger(1, block.getGasLimit()).longValue());
    }

    private Block createBlockWithExcludedTransaction(boolean withRemasc, boolean activeRskip144) {
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = new MutableRepository(new MutableTrieImpl(trieStore, new Trie(trieStore)));

        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(30000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));
        Account account3 = createAccount("acctest3", track, Coin.ZERO);

        track.commit();

        Assertions.assertFalse(Arrays.equals(EMPTY_TRIE_HASH, repository.getRoot()));

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Transaction tx3 = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx3.sign(account.getEcKey().getPrivKeyBytes());
        Transaction tx = tx3;
        Transaction tx1 = Transaction
                .builder()
                .nonce(repository.getNonce(account3.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx1.sign(account3.getEcKey().getPrivKeyBytes());
        Transaction tx2 = tx1;
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        txs.add(tx2);

        List<Transaction> expectedTxList = new ArrayList<Transaction>();
        expectedTxList.add(tx);

        if (withRemasc) {
            Transaction remascTx = new RemascTransaction(1L);
            txs.add(remascTx);
            expectedTxList.add(remascTx);
        }

        List<BlockHeader> uncles = new ArrayList<>();

        BlockGenerator blockGenerator = new BlockGenerator(Constants.regtest(), activationConfig);
        Block genesis = blockGenerator.getGenesisBlock();
        genesis.setStateRoot(repository.getRoot());
        Block block = blockGenerator.createChildBlock(genesis, txs, uncles, 1, null);

        executor.executeAndFill(block, genesis.getHeader());

        Assertions.assertEquals(tx, block.getTransactionsList().get(0));
        Assertions.assertArrayEquals(
                calculateTxTrieRoot(expectedTxList, block.getNumber()),
                block.getTxTrieRoot());

        return block;
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithTxToExcludeBecauseSenderHasNoBalance(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        Block block = createBlockWithExcludedTransaction(false, activeRskip144);

        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        // Check tx2 was excluded

        Assertions.assertEquals(1, block.getTransactionsList().size());

        Assertions.assertEquals(3141592, new BigInteger(1, block.getGasLimit()).longValue());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithTxThatMakesBlockInvalidSenderHasNoBalance(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = new MutableRepository(new MutableTrieImpl(trieStore, new Trie(trieStore)));

        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(30000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));
        Account account3 = createAccount("acctest3", track, Coin.ZERO);

        track.commit();

        Assertions.assertFalse(Arrays.equals(EMPTY_TRIE_HASH, repository.getRoot()));

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Transaction tx3 = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx3.sign(account.getEcKey().getPrivKeyBytes());
        Transaction tx = tx3;
        Transaction tx1 = Transaction
                .builder()
                .nonce(repository.getNonce(account3.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx1.sign(account3.getEcKey().getPrivKeyBytes());
        Transaction tx2 = tx1;
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        txs.add(tx2);

        List<BlockHeader> uncles = new ArrayList<>();

        BlockGenerator blockGenerator = new BlockGenerator(Constants.regtest(), activationConfig);
        Block genesis = blockGenerator.getGenesisBlock();
        genesis.setStateRoot(repository.getRoot());
        Block block = blockGenerator.createChildBlock(genesis, txs, uncles, 1, null);

        BlockResult result = executor.executeForMining(block, genesis.getHeader(), false, false, true);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeSequentiallyATransactionAndGasShouldBeSubtractedCorrectly(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        long expectedAccumulatedGas = 21000L;

        Block block = getBlockWithNIndependentTransactions(1, BigInteger.valueOf(expectedAccumulatedGas), false);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());
        short[] expectedEdges = expectedEdgesForIndependentTransactions(block, 1, expectedAccumulatedGas);

        Assertions.assertEquals(block.getTransactionsList(), blockResult.getExecutedTransactions());
        Assertions.assertEquals(expectedAccumulatedGas, blockResult.getGasUsed());
        Assertions.assertArrayEquals(expectedEdges, blockResult.getTxEdges());

        List<TransactionReceipt> transactionReceipts = blockResult.getTransactionReceipts();
        for (TransactionReceipt receipt : transactionReceipts) {
            Assertions.assertEquals(expectedAccumulatedGas, GasCost.toGas(receipt.getCumulativeGas()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeSequentiallyTenIndependentTxsAndThemShouldGoInBothSublists(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        long txGasLimit = 21000L;
        short[] expectedEdges;
        Block parent = blockchain.getBestBlock();
        int numberOfTxs = 12;

        Block block = getBlockWithNIndependentTransactions(numberOfTxs, BigInteger.valueOf(txGasLimit), false);
        expectedEdges = expectedEdgesForIndependentTransactions(block, numberOfTxs, txGasLimit);
        List<Transaction> txs = block.getTransactionsList();
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertEquals(txs.size(), blockResult.getExecutedTransactions().size());
        Assertions.assertTrue(txs.containsAll(blockResult.getExecutedTransactions()));
        Assertions.assertArrayEquals(expectedEdges, blockResult.getTxEdges());
        Assertions.assertEquals(txGasLimit * numberOfTxs, blockResult.getGasUsed());

        List<TransactionReceipt> transactionReceipts = blockResult.getTransactionReceipts();
        long accumulatedGasUsed = 0L;
        short i = 0;
        short edgeIndex = 0;
        for (TransactionReceipt receipt : transactionReceipts) {
            boolean isFromADifferentSublist = (edgeIndex < expectedEdges.length) && (i == expectedEdges[edgeIndex]);
            if (isFromADifferentSublist) {
                edgeIndex++;
                accumulatedGasUsed = 0L;
            }

            accumulatedGasUsed += txGasLimit;
            Assertions.assertEquals(accumulatedGasUsed, GasCost.toGas(receipt.getCumulativeGas()));
            i++;
        }

        Assertions.assertEquals(i, transactionReceipts.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void gasUsedShouldNeverSurprassBlockGasLimit(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        int gasLimit = 21000;
        int transactionNumberToFillSequentialSublist = (int) (BlockUtils.getSublistGasLimit(parent, true,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int transactionNumberToFillParallelSublist = (int) (BlockUtils.getSublistGasLimit(parent, false,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int totalNumberOfParallelSublists = Constants.getTransactionExecutionThreads();
        int totalTxs = (transactionNumberToFillParallelSublist * totalNumberOfParallelSublists)
                + transactionNumberToFillSequentialSublist + 1;
        Block block = getBlockWithNIndependentTransactions(totalTxs, BigInteger.valueOf(gasLimit), false);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());
        Assertions.assertFalse(block.getGasUsed() > GasCost.toGas(block.getGasLimit()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void whenParallelSublistsAreFullTheLastTxShouldGoToSequential(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        int gasLimit = 21000;
        int numberOfTransactions = (int) (BlockUtils.getSublistGasLimit(parent, false, MIN_SEQUENTIAL_SET_GAS_LIMIT)
                / gasLimit);
        int transactionsInSequential = 1;
        Block block = getBlockWithNIndependentTransactions(
                numberOfTransactions * Constants.getTransactionExecutionThreads() + transactionsInSequential,
                BigInteger.valueOf(gasLimit), false);
        short[] expectedEdges = expectedEdgesForIndependentTransactions(
                block,
                numberOfTransactions * Constants.getTransactionExecutionThreads() + transactionsInSequential,
                gasLimit
        );
        List<Transaction> transactionsList = block.getTransactionsList();
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertArrayEquals(expectedEdges, blockResult.getTxEdges());
        Assertions.assertEquals(transactionsList.size(), blockResult.getExecutedTransactions().size());
        Assertions.assertTrue(transactionsList.containsAll(blockResult.getExecutedTransactions()));

        List<TransactionReceipt> transactionReceipts = blockResult.getTransactionReceipts();
        long accumulatedGasUsed = 0L;
        short i = 0;
        short edgeIndex = 0;
        for (TransactionReceipt receipt : transactionReceipts) {
            accumulatedGasUsed += gasLimit;

            if ((edgeIndex < expectedEdges.length) && (i == expectedEdges[edgeIndex])) {
                edgeIndex++;
                accumulatedGasUsed = gasLimit;
            }
            Assertions.assertEquals(accumulatedGasUsed, GasCost.toGas(receipt.getCumulativeGas()));
            i++;
        }

        Assertions.assertEquals(i, transactionReceipts.size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeATxInSequentialAndBlockResultShouldTrackTheGasUsedInTheBlock(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        int gasLimit = 21000;
        int transactionNumberToFillParallelSublist = (int) (BlockUtils.getSublistGasLimit(parent, false,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int transactionsInSequential = 1;
        int totalTxsNumber = transactionNumberToFillParallelSublist * Constants.getTransactionExecutionThreads()
                + transactionsInSequential;
        Block block = getBlockWithNIndependentTransactions(totalTxsNumber, BigInteger.valueOf(gasLimit), false);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertEquals((long) gasLimit * totalTxsNumber, blockResult.getGasUsed());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void withTheSublistsFullTheLastTransactionShouldNotFit(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        int gasLimit = 21000;
        int transactionNumberToFillSequentialSublist = (int) (BlockUtils.getSublistGasLimit(parent, true,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int transactionNumberToFillParallelSublist = (int) (BlockUtils.getSublistGasLimit(parent, false,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int totalNumberOfSublists = Constants.getTransactionExecutionThreads();
        int totalTxs = (transactionNumberToFillParallelSublist * totalNumberOfSublists)
                + transactionNumberToFillSequentialSublist + 1;
        Block block = getBlockWithNIndependentTransactions(totalTxs, BigInteger.valueOf(gasLimit), false);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());
        Assertions.assertEquals(totalTxs - 1, blockResult.getExecutedTransactions().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void withSequentialSublistFullRemascTxShouldFit(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        int gasLimit = 21000;
        int transactionNumberToFillSequentialSublist = (int) (BlockUtils.getSublistGasLimit(parent, true,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int transactionNumberToFillParallelSublist = (int) (BlockUtils.getSublistGasLimit(parent, false,
                MIN_SEQUENTIAL_SET_GAS_LIMIT) / gasLimit);
        int totalNumberOfParallelSublists = Constants.getTransactionExecutionThreads();
        int expectedNumberOfTx = (transactionNumberToFillParallelSublist * totalNumberOfParallelSublists)
                + transactionNumberToFillSequentialSublist + 1;

        Block block = getBlockWithNIndependentTransactions(expectedNumberOfTx, BigInteger.valueOf(gasLimit), true);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());
        Assertions.assertEquals(expectedNumberOfTx, blockResult.getExecutedTransactions().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeParallelBlocksWithDifferentSubsets(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        doReturn(true).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        Block block1 = getBlockWithTenTransactions(new short[] { 4, 8 });
        BlockResult result1 = executor.execute(null, 0, block1, parent.getHeader(), true, false, true);

        Block block2 = getBlockWithTenTransactions(new short[] { 5 });
        BlockResult result2 = executor.execute(null, 0, block2, parent.getHeader(), true, false, true);

        Assertions.assertArrayEquals(result2.getFinalState().getHash().getBytes(),
                result1.getFinalState().getHash().getBytes());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeParallelBlockAgainstSequentialBlock(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        doReturn(true).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        Block pBlock = getBlockWithTenTransactions(new short[] { 4, 8 });
        BlockResult parallelResult = executor.execute(null, 0, pBlock, parent.getHeader(), true, false, true);

        Block sBlock = getBlockWithTenTransactions(null);
        BlockResult seqResult = executor.executeForMining(sBlock, parent.getHeader(), true, false, true);

        Assertions.assertEquals(pBlock.getTransactionsList().size(), parallelResult.getExecutedTransactions().size());
        Assertions.assertArrayEquals(seqResult.getFinalState().getHash().getBytes(),
                parallelResult.getFinalState().getHash().getBytes());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeInvalidParallelBlockDueToCollision(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        Block pBlock = getBlockWithTwoDependentTransactions(new short[] { 1, 2 });
        BlockResult result = executor.execute(null, 0, pBlock, parent.getHeader(), true, false, true);
        Assertions.assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void whenExecuteATxWithGasLimitExceedingSublistGasLimitShouldNotBeInlcuded(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();

        Repository track = repository.startTracking();
        Account sender = createAccount("sender", track, Coin.valueOf(6000000));
        Account receiver = createAccount("receiver", track, Coin.valueOf(6000000));

        track.commit();
        parent.setStateRoot(repository.getRoot());
        long sequentialSublistGasLimit = BlockUtils.getSublistGasLimit(parent, true, MIN_SEQUENTIAL_SET_GAS_LIMIT);

        List<Transaction> txs = new LinkedList<>();
        Transaction tx = Transaction.builder()
                .nonce(BigInteger.ZERO)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(sequentialSublistGasLimit + 1))
                .receiveAddress(receiver.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx.sign(sender.getEcKey().getPrivKeyBytes());
        txs.add(tx);
        List<BlockHeader> uncles = new ArrayList<>();

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        txs,
                        uncles,
                        1,
                        null,
                        parent.getGasLimit(),
                        parent.getCoinbase(),
                        new short[] { 1 });

        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());
        Assertions.assertEquals(0, blockResult.getExecutedTransactions().size());

        BlockResult result = executor.execute(null, 0, block, parent.getHeader(), true, false, true);
        Assertions.assertEquals(0, result.getExecutedTransactions().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void ifThereIsACollisionBetweenParallelAndSequentialSublistsTxShouldNotBeConsidered(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        Block pBlock = getBlockWithTwoDependentTransactions(new short[] { 1 });
        BlockResult result = executor.execute(null, 0, pBlock, parent.getHeader(), true, false, true);
        Assertions.assertTrue(pBlock.getTransactionsList().containsAll(result.getExecutedTransactions()));
        Assertions.assertEquals(pBlock.getTransactionsList().size(), result.getExecutedTransactions().size());
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeParallelBlockTwice(boolean activeRskip144) {
        if (!activeRskip144) {
            return;
        }

        doReturn(true).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = blockchain.getBestBlock();
        Block block1 = getBlockWithTenTransactions(new short[] { 4, 8 });
        BlockResult result1 = executor.execute(null, 0, block1, parent.getHeader(), true, false, true);

        Block block2 = getBlockWithTenTransactions(new short[] { 4, 8 });
        BlockResult result2 = executor.execute(null, 0, block2, parent.getHeader(), true, false, true);

        Assertions.assertArrayEquals(result2.getFinalState().getHash().getBytes(),
                result1.getFinalState().getHash().getBytes());
        Assertions.assertArrayEquals(block1.getHash().getBytes(), block2.getHash().getBytes());
    }

    private void testBlockWithTxTxEdgesMatchAndRemascTxIsAtLastPosition(int txAmount, Boolean activeRskip144) {
        Block block = getBlockWithNIndependentTransactions(txAmount, BigInteger.valueOf(21000), true);

        assertBlockResultHasTxEdgesAndRemascAtLastPosition(block, txAmount, activeRskip144);
    }

    private void assertBlockResultHasTxEdgesAndRemascAtLastPosition(Block block, int txAmount, Boolean activeRskip144) {
        Block parent = blockchain.getBestBlock();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        BlockResult blockResult = executor.executeAndFill(block, parent.getHeader());

        int expectedTxSize = txAmount + 1;
        short[] expectedSublistsEdges = expectedEdgesForIndependentTransactions(block, txAmount, 21000L);

        Assertions.assertArrayEquals(expectedSublistsEdges, blockResult.getTxEdges());
        Assertions.assertEquals(expectedTxSize, blockResult.getExecutedTransactions().size());
        Assertions.assertTrue(blockResult.getExecutedTransactions().get(txAmount) instanceof RemascTransaction);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void blockWithOnlyRemascShouldGoToSequentialSublist(boolean activeRskip144) {
        if (!activeRskip144)
            return;
        testBlockWithTxTxEdgesMatchAndRemascTxIsAtLastPosition(0, activeRskip144);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void blockWithOneTxRemascShouldGoToSequentialSublist(boolean activeRskip144) {
        if (!activeRskip144)
            return;
        testBlockWithTxTxEdgesMatchAndRemascTxIsAtLastPosition(1, activeRskip144);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void blockWithManyTxsRemascShouldGoToSequentialSublist(boolean activeRskip144) {
        if (!activeRskip144)
            return;
        testBlockWithTxTxEdgesMatchAndRemascTxIsAtLastPosition(2, activeRskip144);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void blockWithMoreThanThreadsTxsRemascShouldGoToSequentialSublist(boolean activeRskip144) {
        if (!activeRskip144)
            return;
        testBlockWithTxTxEdgesMatchAndRemascTxIsAtLastPosition(3, activeRskip144);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void blockWithExcludedTransactionHasRemascInSequentialSublist(boolean activeRskip144) {
        if (!activeRskip144)
            return;
        Block block = createBlockWithExcludedTransaction(true, activeRskip144);
        assertBlockResultHasTxEdgesAndRemascAtLastPosition(block, 0, activeRskip144);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void validateStateRootWithRskip126DisabledAndValidStateRoot(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Trie trie = new Trie(trieStore);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig).getBlock(1);
        block.setStateRoot(trie.getHash().getBytes());

        BlockResult blockResult = new BlockResult(block, Collections.emptyList(), Collections.emptyList(), new short[0],
                0,
                Coin.ZERO, trie);

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, false);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertTrue(executor.validateStateRoot(block.getHeader(), blockResult));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void validateStateRootWithRskip126DisabledAndInvalidStateRoot(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Trie trie = new Trie(trieStore);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig).getBlock(1);
        block.setStateRoot(new byte[] { 1, 2, 3, 4 });

        BlockResult blockResult = new BlockResult(block, Collections.emptyList(), Collections.emptyList(), new short[0],
                0,
                Coin.ZERO, trie);

        // RskSystemProperties cfg = spy(CONFIG);

        // ActivationConfig activationConfig = spy(cfg.getActivationConfig());
        boolean rskip126IsActive = false;
        // doReturn(activationConfig).when(cfg).getActivationConfig();

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, rskip126IsActive);

        short[] expectedEdges = activeRskip144 ? new short[0] : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertTrue(executor.validateStateRoot(block.getHeader(), blockResult));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void validateBlock(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertTrue(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void invalidBlockBadStateRoot(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        byte[] stateRoot = block.getStateRoot();
        stateRoot[0] = (byte) ((stateRoot[0] + 1) % 256);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertFalse(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void invalidBlockBadReceiptsRoot(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        byte[] receiptsRoot = block.getReceiptsRoot();
        receiptsRoot[0] = (byte) ((receiptsRoot[0] + 1) % 256);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertFalse(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void invalidBlockBadGasUsed(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        block.getHeader().setGasUsed(0);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertFalse(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void invalidBlockBadPaidFees(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        block.getHeader().setPaidFees(Coin.ZERO);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertFalse(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void invalidBlockBadLogsBloom(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(ConsensusRule.RSKIP144), anyLong());
        TestObjects objects = generateBlockWithOneTransaction(activeRskip144, RSKIP_126_IS_ACTIVE);
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        BlockExecutor executor = buildBlockExecutor(objects.getTrieStore(), activeRskip144, RSKIP_126_IS_ACTIVE);

        // getLogBloom() returns a copy, so write the corrupted bloom back through the header
        byte[] logBloom = block.getLogBloom();
        logBloom[0] = (byte) ((logBloom[0] + 1) % 256);
        block.getHeader().setLogsBloom(logBloom);
        short[] expectedEdges = activeRskip144 ? expectedEdgesForIndependentTransactions(block) : null;

        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertFalse(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithIndependentLegacyAndType4Transactions(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account legacySender = createAccount("legacySender", track, Coin.valueOf(600_000));
        Account legacyReceiver = createAccount("legacyReceiver", track, Coin.ZERO);
        Account type4Sender = createAccount("type4Sender", track, Coin.valueOf(600_000));
        Account type4Receiver = createAccount("type4Receiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(
                legacySender,
                legacyReceiver.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction type4Tx = createType4Tx(
                type4Sender,
                type4Receiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                new ECKey());

        List<Transaction> txs = Arrays.asList(legacyTx, type4Tx);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 1, 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        Assertions.assertEquals(legacyTx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(1));

        assertBlockTotals(block, result, 67_000L, Coin.valueOf(67_000L));
        assertReceiptsGasUsedAndStatus(result, 21_000L, 46_000L);
    }

    @Test
    void typedTransactionBlockReachesSameStateOnBothExecutors() {
        byte chainId = config.getNetworkConstants().getChainId();

        Repository track = repository.startTracking();
        Account legacySender = createAccount("bothExecutorsLegacySender", track, Coin.valueOf(600_000));
        Account legacyReceiver = createAccount("bothExecutorsLegacyReceiver", track, Coin.ZERO);
        Account type4Sender = createAccount("bothExecutorsType4Sender", track, Coin.valueOf(600_000));
        Account type4Receiver = createAccount("bothExecutorsType4Receiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(
                legacySender,
                legacyReceiver.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction type4Tx = createType4Tx(
                type4Sender,
                type4Receiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                new ECKey());

        Block block = createParallelTestBlock(parent, Arrays.asList(legacyTx, type4Tx, new RemascTransaction(1L)));

        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockResult parallelResult = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE)
                .executeForMining(block, parent.getHeader(), false, false, false);

        doReturn(false).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockResult sequentialResult = buildBlockExecutor(trieStore, false, RSKIP_126_IS_ACTIVE)
                .executeForMining(block, parent.getHeader(), false, false, false);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, parallelResult);
        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, sequentialResult);

        // They differ in how the block is scheduled...
        Assertions.assertArrayEquals(new short[] { 1, 2 }, parallelResult.getTxEdges());
        Assertions.assertNull(sequentialResult.getTxEdges());

        // ...and in nothing else.
        Assertions.assertEquals(parallelResult.getExecutedTransactions(), sequentialResult.getExecutedTransactions());
        Assertions.assertEquals(parallelResult.getGasUsed(), sequentialResult.getGasUsed());
        Assertions.assertEquals(parallelResult.getPaidFees(), sequentialResult.getPaidFees());
        Assertions.assertArrayEquals(
                parallelResult.getFinalState().getHash().getBytes(),
                sequentialResult.getFinalState().getHash().getBytes());

        assertResultTotals(parallelResult, 67_000L, Coin.valueOf(67_000L));
        assertReceiptsGasUsedAndStatus(parallelResult, 21_000L, 46_000L, 0L);
        assertResultTotals(sequentialResult, 67_000L, Coin.valueOf(67_000L));
        assertReceiptsGasUsedAndStatus(sequentialResult, 21_000L, 46_000L, 0L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithIndependentLegacyType1AndType2Transactions(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account legacySender = createAccount("independentTypedLegacySender", track, Coin.valueOf(600_000));
        Account legacyReceiver = createAccount("independentTypedLegacyReceiver", track, Coin.ZERO);
        Account type1Sender = createAccount("independentType1Sender", track, Coin.valueOf(600_000));
        Account type1Receiver = createAccount("independentType1Receiver", track, Coin.ZERO);
        Account type2Sender = createAccount("independentType2Sender", track, Coin.valueOf(600_000));
        Account type2Receiver = createAccount("independentType2Receiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(legacySender, legacyReceiver.getAddress(), BigInteger.ZERO, chainId);
        Transaction type1Tx = createType1Tx(type1Sender, type1Receiver.getAddress(), BigInteger.ZERO, chainId);
        Transaction type2Tx = createType2Tx(type2Sender, type2Receiver.getAddress(), BigInteger.ZERO, chainId);

        Block block = createParallelTestBlock(parent, Arrays.asList(legacyTx, type1Tx, type2Tx));

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        // How the parallel scheduler splits independent txs is not what this test is about, so only check that
        // there is a schedule when RSKIP-144 is on and none when it is off.
        if (activeRskip144) {
            Assertions.assertNotNull(result.getTxEdges());
        } else {
            Assertions.assertNull(result.getTxEdges());
            Assertions.assertEquals(Arrays.asList(legacyTx, type1Tx, type2Tx), result.getExecutedTransactions());
        }
        Assertions.assertArrayEquals(result.getTxEdges(), block.getHeader().getTxExecutionSublistsEdges());
        Assertions.assertEquals(
                new HashSet<>(Arrays.asList(legacyTx, type1Tx, type2Tx)),
                new HashSet<>(result.getExecutedTransactions()));

        assertBlockTotals(block, result, 67_640L, Coin.valueOf(88_640L));
        assertReceiptsGasUsedAndStatus(
                result,
                activeRskip144 ? receiptGasInExecutedOrder(result, type1Tx) : new long[] { 21_000L, TYPE1_TX_GAS, 21_000L });

        Repository finalState = new MutableRepository(trieStore, result.getFinalState());
        assertNonceAndBalance(finalState, legacySender, 1, 600_000L - 21_000L - 10L);
        assertNonceAndBalance(finalState, type1Sender, 1, 600_000L - TYPE1_TX_GAS - 10L);
        assertNonceAndBalance(finalState, type2Sender, 1, 600_000L - TYPE2_TX_FEE - 10L);
        assertNonceAndBalance(finalState, legacyReceiver, 0, 10L);
        assertNonceAndBalance(finalState, type1Receiver, 0, 10L);
        assertNonceAndBalance(finalState, type2Receiver, 0, 10L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithType1AndType2FromSameSenderKeepsThemInSameSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account typedSender = createAccount("sameSenderTypedSender", track, Coin.valueOf(600_000));
        Account typedReceiver = createAccount("sameSenderTypedReceiver", track, Coin.ZERO);
        Account legacySender = createAccount("sameSenderTypedLegacySender", track, Coin.valueOf(600_000));
        Account legacyReceiver = createAccount("sameSenderTypedLegacyReceiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type1Tx = createType1Tx(typedSender, typedReceiver.getAddress(), BigInteger.ZERO, chainId);
        Transaction type2Tx = createType2Tx(typedSender, typedReceiver.getAddress(), BigInteger.ONE, chainId);
        Transaction legacyTx = createLegacyTx(legacySender, legacyReceiver.getAddress(), BigInteger.ZERO, chainId);

        Block block = createParallelTestBlock(parent, Arrays.asList(type1Tx, type2Tx, legacyTx));

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2, 3 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();
        Assertions.assertEquals(type1Tx, executed.get(0));
        Assertions.assertEquals(type2Tx, executed.get(1));
        Assertions.assertEquals(legacyTx, executed.get(2));

        assertBlockTotals(block, result, 67_640L, Coin.valueOf(88_640L));
        assertReceiptsGasUsedAndStatus(result, TYPE1_TX_GAS, 21_000L, 21_000L);

        Repository finalState = new MutableRepository(trieStore, result.getFinalState());
        assertNonceAndBalance(finalState, typedSender, 2, 600_000L - TYPE1_TX_GAS - TYPE2_TX_FEE - 20L);
        assertNonceAndBalance(finalState, typedReceiver, 0, 20L);
        assertNonceAndBalance(finalState, legacySender, 1, 600_000L - 21_000L - 10L);
        assertNonceAndBalance(finalState, legacyReceiver, 0, 10L);
    }

    @Test
    void type1AndType2BlockReachesSameStateOnBothExecutors() {
        byte chainId = config.getNetworkConstants().getChainId();

        Repository track = repository.startTracking();
        Account legacySender = createAccount("bothExecutorsTypedLegacySender", track, Coin.valueOf(600_000));
        Account legacyReceiver = createAccount("bothExecutorsTypedLegacyReceiver", track, Coin.ZERO);
        Account type1Sender = createAccount("bothExecutorsType1Sender", track, Coin.valueOf(600_000));
        Account type1Receiver = createAccount("bothExecutorsType1Receiver", track, Coin.ZERO);
        Account type2Sender = createAccount("bothExecutorsType2Sender", track, Coin.valueOf(600_000));
        Account type2Receiver = createAccount("bothExecutorsType2Receiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(legacySender, legacyReceiver.getAddress(), BigInteger.ZERO, chainId);
        Transaction type1Tx = createType1Tx(type1Sender, type1Receiver.getAddress(), BigInteger.ZERO, chainId);
        Transaction type2Tx = createType2Tx(type2Sender, type2Receiver.getAddress(), BigInteger.ZERO, chainId);

        Block block = createParallelTestBlock(parent, Arrays.asList(legacyTx, type1Tx, type2Tx, new RemascTransaction(1L)));

        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockResult parallelResult = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE)
                .executeForMining(block, parent.getHeader(), false, false, false);

        doReturn(false).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        BlockResult sequentialResult = buildBlockExecutor(trieStore, false, RSKIP_126_IS_ACTIVE)
                .executeForMining(block, parent.getHeader(), false, false, false);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, parallelResult);
        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, sequentialResult);

        // They differ in how the block is scheduled...
        Assertions.assertNotNull(parallelResult.getTxEdges());
        Assertions.assertNull(sequentialResult.getTxEdges());

        // ...and in nothing else: the same transactions (maybe listed in another order), gas, fees and state.
        Assertions.assertEquals(
                new HashSet<>(parallelResult.getExecutedTransactions()),
                new HashSet<>(sequentialResult.getExecutedTransactions()));
        Assertions.assertEquals(parallelResult.getGasUsed(), sequentialResult.getGasUsed());
        Assertions.assertEquals(parallelResult.getPaidFees(), sequentialResult.getPaidFees());
        Assertions.assertArrayEquals(
                parallelResult.getFinalState().getHash().getBytes(),
                sequentialResult.getFinalState().getHash().getBytes());

        assertResultTotals(parallelResult, 67_640L, Coin.valueOf(88_640L));
        assertResultTotals(sequentialResult, 67_640L, Coin.valueOf(88_640L));
        assertReceiptsGasUsedAndStatus(sequentialResult, 21_000L, TYPE1_TX_GAS, 21_000L, 0L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithLegacyAndType4DependencyKeepsBothTxsInSameSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authorityAndLegacySender = createAccount("authorityAndLegacySender", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("type4Sender", track, Coin.valueOf(1_000_000));
        Account receiver = createAccount("receiver", track, Coin.ZERO);
        Account independentSender = createAccount("independentSender", track, Coin.valueOf(1_000_000));
        Account independentReceiver = createAccount("independentReceiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        RskAddress delegatedAddress = new RskAddress(new ECKey().getAddress());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddress,
                BigInteger.ZERO,
                authorityAndLegacySender.getEcKey());

        Transaction legacyTxDependingOnType4Authority = createLegacyTx(
                authorityAndLegacySender,
                receiver.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction independentLegacyTx = createLegacyTx(
                independentSender,
                independentReceiver.getAddress(),
                BigInteger.ZERO,
                chainId);

        List<Transaction> txs = Arrays.asList(
                type4Tx,
                legacyTxDependingOnType4Authority,
                independentLegacyTx);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2, 3 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(type4Tx, executed.get(0));
        Assertions.assertEquals(legacyTxDependingOnType4Authority, executed.get(1));
        Assertions.assertEquals(independentLegacyTx, executed.get(2));

        assertBlockTotals(block, result, 78_500L, Coin.valueOf(78_500L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 21_000L, 21_000L);
    }

    @Test
    void executeAndFillBlockWithTwoType4DifferentAuthoritiesDependentLegacyTxsAndSequentialTx() {
        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();

        Account authorityA = createAccount("authorityA", track, Coin.valueOf(1_000_000));
        Account authorityB = createAccount("authorityB", track, Coin.valueOf(1_000_000));
        Account type4SenderA = createAccount("type4SenderA", track, Coin.valueOf(1_000_000));
        Account type4SenderB = createAccount("type4SenderB", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("receiverA", track, Coin.ZERO);
        Account receiverB = createAccount("receiverB", track, Coin.ZERO);

        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        RskAddress delegatedAddressA = new RskAddress(new ECKey().getAddress());
        RskAddress delegatedAddressB = new RskAddress(new ECKey().getAddress());

        Transaction type4TxA = createType4Tx(
                type4SenderA,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddressA,
                BigInteger.ZERO,
                authorityA.getEcKey());

        Transaction type4TxB = createType4Tx(
                type4SenderB,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddressB,
                BigInteger.ZERO,
                authorityB.getEcKey());

        Transaction legacyDependingOnType4A = createLegacyTx(
                authorityA,
                receiverA.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction legacyDependingOnType4B = createLegacyTx(
                authorityB,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction sequentialTx = new RemascTransaction(1L);

        List<Transaction> txs = Arrays.asList(
                type4TxA,
                type4TxB,
                legacyDependingOnType4A,
                legacyDependingOnType4B,
                sequentialTx);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(5, result.getExecutedTransactions().size());

        Assertions.assertArrayEquals(new short[] { 2, 4 }, result.getTxEdges());
        Assertions.assertArrayEquals(new short[] { 2, 4 }, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(type4TxA, executed.get(0));
        Assertions.assertEquals(legacyDependingOnType4A, executed.get(1));
        Assertions.assertEquals(type4TxB, executed.get(2));
        Assertions.assertEquals(legacyDependingOnType4B, executed.get(3));
        Assertions.assertTrue(executed.get(4) instanceof RemascTransaction);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithTwoType4SameAuthorityGoToSameParallelSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();

        Account authority = createAccount("sameAuthority", track, Coin.valueOf(1_000_000));
        Account type4SenderA = createAccount("type4SameAuthoritySenderA", track, Coin.valueOf(1_000_000));
        Account type4SenderB = createAccount("type4SameAuthoritySenderB", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("receiverSameAuthorityA", track, Coin.ZERO);
        Account receiverB = createAccount("receiverSameAuthorityB", track, Coin.ZERO);

        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        RskAddress delegatedAddressA = new RskAddress(new ECKey().getAddress());
        RskAddress delegatedAddressB = new RskAddress(new ECKey().getAddress());

        Transaction type4TxA = createType4Tx(
                type4SenderA,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddressA,
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction type4TxB = createType4Tx(
                type4SenderB,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddressB,
                BigInteger.ONE,
                authority.getEcKey());

        List<Transaction> txs = Arrays.asList(type4TxA, type4TxB);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(type4TxA, executed.get(0));
        Assertions.assertEquals(type4TxB, executed.get(1));

        assertBlockTotals(block, result, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 36_500L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void executeAndFillBlockWithTwoType4DifferentAuthoritiesSameOuterSenderGoToSameSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();

        Account outerSender = createAccount("sameOuterSender", track, Coin.valueOf(2_000_000));
        Account authorityA = createAccount("sameSenderAuthorityA", track, Coin.valueOf(1_000_000));
        Account authorityB = createAccount("sameSenderAuthorityB", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("sameSenderReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("sameSenderReceiverB", track, Coin.ZERO);

        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        RskAddress delegatedAddressA = new RskAddress(new ECKey().getAddress());
        RskAddress delegatedAddressB = new RskAddress(new ECKey().getAddress());

        Transaction type4TxA = createType4Tx(
                outerSender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                delegatedAddressA,
                BigInteger.ZERO,
                authorityA.getEcKey());

        Transaction type4TxB = createType4Tx(
                outerSender,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId,
                delegatedAddressB,
                BigInteger.ZERO,
                authorityB.getEcKey());

        List<Transaction> txs = Arrays.asList(type4TxA, type4TxB);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(type4TxA, executed.get(0));
        Assertions.assertEquals(type4TxB, executed.get(1));

        assertBlockTotals(block, result, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 36_500L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4ThatDoesNotFitParallelSublistFallsBackToSequentialSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account legacySender = createAccount("parallelLegacySender", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("hugeType4Sender", track, Coin.valueOf(10_000_000));
        Account receiverA = createAccount("parallelLegacyReceiver", track, Coin.ZERO);
        Account receiverB = createAccount("hugeType4Receiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(
                legacySender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId);

        byte[] gasLimit = getParallelTestGasLimit(parent);

        Block gasProbeBlock = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        Collections.singletonList(legacyTx),
                        Collections.emptyList(),
                        1,
                        null,
                        gasLimit,
                        parent.getCoinbase(),
                        null);

        long parallelSublistGasLimit =
                BlockUtils.getSublistGasLimit(gasProbeBlock, false, MIN_SEQUENTIAL_SET_GAS_LIMIT);

        long sequentialSublistGasLimit =
                BlockUtils.getSublistGasLimit(gasProbeBlock, true, MIN_SEQUENTIAL_SET_GAS_LIMIT);

        Assertions.assertTrue(parallelSublistGasLimit > 0);
        Assertions.assertTrue(sequentialSublistGasLimit > parallelSublistGasLimit);

        long type4GasLimit = parallelSublistGasLimit + 1;

        Transaction hugeType4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(type4GasLimit))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverB.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(List.of(createValidAuthorizationTuple(
                        new RskAddress(new ECKey().getAddress()),
                        BigInteger.ZERO,
                        chainId,
                        new ECKey())))
                .build();
        hugeType4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        List<Transaction> txs = Arrays.asList(legacyTx, hugeType4Tx);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        txs,
                        Collections.emptyList(),
                        1,
                        null,
                        gasLimit,
                        parent.getCoinbase(),
                        null);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 1 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(legacyTx, executed.get(0));
        Assertions.assertEquals(hugeType4Tx, executed.get(1));

        assertBlockTotals(block, result, 67_000L, Coin.valueOf(67_000L));
        assertReceiptsGasUsedAndStatus(result, 21_000L, 46_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void twoType4WithDifferentAuthoritiesAndSameReceiverGoToSameParallelSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();

        Account authorityA = createAccount("receiverCollisionAuthorityA", track, Coin.valueOf(1_000_000));
        Account authorityB = createAccount("receiverCollisionAuthorityB", track, Coin.valueOf(1_000_000));
        Account type4SenderA = createAccount("receiverCollisionType4SenderA", track, Coin.valueOf(1_000_000));
        Account type4SenderB = createAccount("receiverCollisionType4SenderB", track, Coin.valueOf(1_000_000));
        Account sameReceiver = createAccount("sameReceiverForType4Txs", track, Coin.ZERO);

        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4TxA = createType4Tx(
                type4SenderA,
                sameReceiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authorityA.getEcKey());

        Transaction type4TxB = createType4Tx(
                type4SenderB,
                sameReceiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authorityB.getEcKey());

        List<Transaction> txs = Arrays.asList(type4TxA, type4TxB);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();

        Assertions.assertEquals(type4TxA, executed.get(0));
        Assertions.assertEquals(type4TxB, executed.get(1));

        assertBlockTotals(block, result, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 36_500L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4WithMultipleAuthoritiesShouldGroupLegacyTxsDependingOnAnyAuthority(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("multiAuthType4Sender", track, Coin.valueOf(2_000_000));
        Account authorityA = createAccount("multiAuthAuthorityA", track, Coin.valueOf(1_000_000));
        Account authorityB = createAccount("multiAuthAuthorityB", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("multiAuthReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("multiAuthReceiverB", track, Coin.ZERO);
        Account receiverC = createAccount("multiAuthReceiverC", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        SetCodeAuthorization authorizationA = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                authorityA.getEcKey());

        SetCodeAuthorization authorizationB = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                authorityB.getEcKey());

        Transaction type4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverA.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(Arrays.asList(authorizationA, authorizationB))
                .build();
        type4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction legacyDependingOnAuthorityA = createLegacyTx(
                authorityA,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction legacyDependingOnAuthorityB = createLegacyTx(
                authorityB,
                receiverC.getAddress(),
                BigInteger.ONE,
                chainId);

        List<Transaction> txs = Arrays.asList(
                type4Tx,
                legacyDependingOnAuthorityA,
                legacyDependingOnAuthorityB);

        Block block = createParallelTestBlock(parent, txs);
        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 3 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();
        Assertions.assertEquals(type4Tx, executed.get(0));
        Assertions.assertEquals(legacyDependingOnAuthorityA, executed.get(1));
        Assertions.assertEquals(legacyDependingOnAuthorityB, executed.get(2));

        assertBlockTotals(block, result, 94_000L, Coin.valueOf(94_000L));
        assertReceiptsGasUsedAndStatus(result, 52_000L, 21_000L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4AuthorityThatWasPreviousOuterSenderShouldStayInSameSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account sharedAccount = createAccount("outerSenderThenAuthority", track, Coin.valueOf(2_000_000));
        Account secondType4Sender = createAccount("secondType4Sender", track, Coin.valueOf(1_000_000));
        Account authorityB = createAccount("authorityBForCrossDependency", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("crossDependencyReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("crossDependencyReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction firstType4Tx = createType4Tx(
                sharedAccount,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authorityB.getEcKey());

        Transaction secondType4Tx = createType4Tx(
                secondType4Sender,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                sharedAccount.getEcKey());

        List<Transaction> txs = Arrays.asList(firstType4Tx, secondType4Tx);

        Block block = createParallelTestBlock(parent, txs);
        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();
        Assertions.assertEquals(firstType4Tx, executed.get(0));
        Assertions.assertEquals(secondType4Tx, executed.get(1));

        assertBlockTotals(block, result, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 36_500L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void legacyAndType4WithSameReceiverShouldStayInSameParallelSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account legacySender = createAccount("receiverCollisionLegacySender", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("receiverCollisionType4Sender", track, Coin.valueOf(1_000_000));
        Account authority = createAccount("receiverCollisionAuthority", track, Coin.valueOf(1_000_000));
        Account sameReceiver = createAccount("receiverCollisionSameReceiver", track, Coin.ZERO);
        Account independentSender = createAccount("receiverCollisionIndependentSender", track, Coin.valueOf(1_000_000));
        Account independentReceiver = createAccount("receiverCollisionIndependentReceiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction legacyTx = createLegacyTx(
                legacySender,
                sameReceiver.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction type4Tx = createType4Tx(
                type4Sender,
                sameReceiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction independentLegacyTx = createLegacyTx(
                independentSender,
                independentReceiver.getAddress(),
                BigInteger.ZERO,
                chainId);

        List<Transaction> txs = Arrays.asList(legacyTx, type4Tx, independentLegacyTx);

        Block block = createParallelTestBlock(parent, txs);
        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2, 3 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> executed = result.getExecutedTransactions();
        Assertions.assertEquals(legacyTx, executed.get(0));
        Assertions.assertEquals(type4Tx, executed.get(1));
        Assertions.assertEquals(independentLegacyTx, executed.get(2));

        assertBlockTotals(block, result, 78_500L, Coin.valueOf(78_500L));
        assertReceiptsGasUsedAndStatus(result, 21_000L, 36_500L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4MiningScheduleShouldBeValidForParallelExecution(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("scheduleAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("scheduleType4Sender", track, Coin.valueOf(1_000_000));
        Account legacySender = createAccount("scheduleLegacySender", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("scheduleReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("scheduleReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction dependentLegacyTx = createLegacyTx(
                authority,
                receiverA.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction independentLegacyTx = createLegacyTx(
                legacySender,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction remascTx = new RemascTransaction(1L);

        List<Transaction> txs = Arrays.asList(
                type4Tx,
                dependentLegacyTx,
                independentLegacyTx,
                remascTx);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult miningResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, miningResult);
        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2, 3 } : null, block.getHeader().getTxExecutionSublistsEdges());

        List<Transaction> minedTransactions = miningResult.getExecutedTransactions();
        Assertions.assertEquals(type4Tx, minedTransactions.get(0));
        Assertions.assertEquals(dependentLegacyTx, minedTransactions.get(1));
        Assertions.assertEquals(independentLegacyTx, minedTransactions.get(2));
        Assertions.assertTrue(minedTransactions.get(3) instanceof RemascTransaction);

        BlockResult parallelResult = executor.execute(
                null,
                0,
                block,
                parent.getHeader(),
                false,
                false,
                false);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, parallelResult);

        Assertions.assertEquals(
                miningResult.getExecutedTransactions(),
                parallelResult.getExecutedTransactions());

        Assertions.assertEquals(
                miningResult.getGasUsed(),
                parallelResult.getGasUsed());

        Assertions.assertEquals(
                miningResult.getPaidFees(),
                parallelResult.getPaidFees());

        Assertions.assertArrayEquals(
                miningResult.getFinalState().getHash().getBytes(),
                parallelResult.getFinalState().getHash().getBytes());

        assertBlockTotals(block, miningResult, 78_500L, Coin.valueOf(78_500L));
        assertReceiptsGasUsedAndStatus(miningResult, 36_500L, 21_000L, 21_000L, 0L);

        assertResultTotals(parallelResult, 78_500L, Coin.valueOf(78_500L));
        assertReceiptsGasUsedAndStatus(parallelResult, 36_500L, 21_000L, 21_000L, 0L);

        Assertions.assertTrue(executor.executeAndValidate(block, parent.getHeader()));
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4WithPartiallyInvalidAuthorizationListShouldStillTrackValidAuthorityDependency(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("partialInvalidType4Sender", track, Coin.valueOf(2_000_000));
        Account validAuthority = createAccount("partialInvalidValidAuthority", track, Coin.valueOf(1_000_000));
        Account invalidAuthority = createAccount("partialInvalidInvalidAuthority", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("partialInvalidReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("partialInvalidReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        SetCodeAuthorization validAuthorization = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                validAuthority.getEcKey());

        SetCodeAuthorization invalidAuthorization = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                chainId,
                invalidAuthority.getEcKey());

        Transaction type4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverA.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(Arrays.asList(validAuthorization, invalidAuthorization))
                .build();
        type4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction legacyDependingOnValidAuthority = createLegacyTx(
                validAuthority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        List<Transaction> txs = Arrays.asList(type4Tx, legacyDependingOnValidAuthority);
        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyDependingOnValidAuthority, result.getExecutedTransactions().get(1));

        assertBlockTotals(block, result, 82_500L, Coin.valueOf(82_500L));
        assertReceiptsGasUsedAndStatus(result, 61_500L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4ClearingDelegationShouldCollideWithLegacyFromAuthority(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("clearDelegationAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("clearDelegationType4Sender", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("clearDelegationReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("clearDelegationReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4ClearingDelegation = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                RskAddress.nullAddress(),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        List<Transaction> txs = Arrays.asList(type4ClearingDelegation, legacyDependingOnAuthority);
        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2 } : null, result.getTxEdges());

        Assertions.assertEquals(type4ClearingDelegation, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyDependingOnAuthority, result.getExecutedTransactions().get(1));

        assertBlockTotals(block, result, 57_500L, Coin.valueOf(57_500L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4WithRepeatedSameAuthorityInAuthorizationListShouldKeepAllDependentTxsTogether(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("repeatedAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("repeatedAuthorityType4Sender", track, Coin.valueOf(2_000_000));
        Account receiverA = createAccount("repeatedAuthorityReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("repeatedAuthorityReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        SetCodeAuthorization authorizationNonce0 = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                authority.getEcKey());

        SetCodeAuthorization authorizationNonce1 = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                chainId,
                authority.getEcKey());

        Transaction type4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverA.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(Arrays.asList(authorizationNonce0, authorizationNonce1))
                .build();
        type4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.valueOf(2),
                chainId);

        List<Transaction> txs = Arrays.asList(type4Tx, legacyDependingOnAuthority);
        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2 } : null, result.getTxEdges());
        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyDependingOnAuthority, result.getExecutedTransactions().get(1));

        assertBlockTotals(block, result, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(result, 52_000L, 21_000L);
    }

    @Test
    void parallelBlockWithWrongEdgesSplittingDependentType4AndLegacyShouldBeRejected() {
        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("wrongEdgesAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("wrongEdgesType4Sender", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("wrongEdgesReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("wrongEdgesReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        List<Transaction> txs = Arrays.asList(type4Tx, legacyDependingOnAuthority);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        txs,
                        Collections.emptyList(),
                        1,
                        null,
                        getParallelTestGasLimit(parent),
                        parent.getCoinbase(),
                        new short[] { 1, 2 });

        BlockResult result = executor.execute(
                null,
                0,
                block,
                parent.getHeader(),
                true,
                false,
                true);

        Assertions.assertSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4WithAlreadyDelegatedAuthorityShouldStillCollideWithLegacyFromAuthority(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("alreadyDelegatedAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("alreadyDelegatedType4Sender", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("alreadyDelegatedReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("alreadyDelegatedReceiverB", track, Coin.ZERO);

        track.saveCode(
                authority.getAddress(),
                org.ethereum.core.DelegationCodeResolver.createDelegatedCode(new RskAddress(new ECKey().getAddress())));
        track.initializeStorage(authority.getAddress());
        track.setDelegationAuthority(authority.getAddress());

        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        List<Transaction> txs = Arrays.asList(type4Tx, legacyDependingOnAuthority);
        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2 } : null, result.getTxEdges());
        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyDependingOnAuthority, result.getExecutedTransactions().get(1));

        assertBlockTotals(block, result, 57_500L, Coin.valueOf(57_500L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 21_000L);
    }

    @Test
    void blockWithType4FromSenderHoldingIndicatorShapedCodeWithoutTheFlagMustBeRejected() {
        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());


        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        Block block = blockWithType4FromLookalikeSender( config.getNetworkConstants().getChainId(), "rejected");

        BlockResult result = executor.execute(
                null,
                0,
                block,
                blockchain.getBestBlock().getHeader(),
                false,
                false,
                false);

        Assertions.assertSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result, "a block carrying a type 4 transaction whose sender holds non-delegated code must be invalid");
    }

    @Test
    void miningMustDropTheType4FromSenderHoldingIndicatorShapedCodeWithoutTheFlag() {
        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());


        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        Block block = blockWithType4FromLookalikeSender( config.getNetworkConstants().getChainId(), "dropped");

        BlockResult result = executor.executeAndFill(block, blockchain.getBestBlock().getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertTrue(result.getExecutedTransactions().isEmpty(), "mining must drop the transaction instead of stalling block production");
    }

    /** A block with one type 4 transaction sent from an account carrying indicator-shaped code and no flag. */
    private Block blockWithType4FromLookalikeSender(byte chainId, String seed) {
        Repository track = repository.startTracking();
        Account authority = createAccount(seed + "LookalikeAuthority", track, Coin.valueOf(1_000_000));
        Account lookalikeSender = createAccount(seed + "LookalikeSender", track, Coin.valueOf(1_000_000));
        Account receiver = createAccount(seed + "LookalikeReceiver", track, Coin.ZERO);

        // the code of a contract deployed before RSKIP-544: indicator shaped, and with no way to hold the flag
        track.saveCode(lookalikeSender.getAddress(), DelegationCodeResolver.createDelegatedCode(new RskAddress(new ECKey().getAddress())));
        track.initializeStorage(lookalikeSender.getAddress());
        track.commit();

        Assertions.assertFalse(repository.isActiveDelegatedEOA(lookalikeSender.getAddress()), "the sender must look delegated by its code alone, and not be delegated");

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                lookalikeSender,
                receiver.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        return createParallelTestBlock(parent, Collections.singletonList(type4Tx));
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void invalidType4DiscardedShouldNotForceLaterTransactionsIntoSameSublist(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account invalidType4Sender = createAccount("discardedInvalidType4Sender", track, Coin.valueOf(0));
        Account authority = createAccount("discardedInvalidAuthority", track, Coin.valueOf(1_000_000));
        Account legacySender = createAccount("legacyAfterDiscardedInvalid", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("discardedInvalidReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("discardedInvalidReceiverB", track, Coin.ZERO);
        Account receiverC = createAccount("discardedInvalidReceiverC", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction invalidType4Tx = createType4Tx(
                invalidType4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                authority.getEcKey());

        Transaction legacyFromSameAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction independentLegacyTx = createLegacyTx(
                legacySender,
                receiverC.getAddress(),
                BigInteger.ZERO,
                chainId);

        List<Transaction> txs = Arrays.asList(
                invalidType4Tx,
                legacyFromSameAuthority,
                independentLegacyTx);

        Block block = createParallelTestBlock(parent, txs);

        BlockResult result = executor.executeForMining(
                block,
                parent.getHeader(),
                true,
                false,
                true);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(2, result.getExecutedTransactions().size());

        Assertions.assertFalse(result.getExecutedTransactions().contains(invalidType4Tx));
        Assertions.assertEquals(legacyFromSameAuthority, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(independentLegacyTx, result.getExecutedTransactions().get(1));

        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 1, 2 } : null, result.getTxEdges());

        assertResultTotals(result, 42_000L, Coin.valueOf(42_000L));
        assertReceiptsGasUsedAndStatus(result, 21_000L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void validOuterType4WithInvalidAuthorizationShouldStillTrackAuthorityReadDependency(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("validOuterInvalidAuthoritySender", track, Coin.valueOf(1_000_000));
        Account authority = createAccount("invalidAuthorityForValidOuter", track, Coin.valueOf(1_000_000));
        Account independentSender = createAccount("independentAfterInvalidAuthority", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("validOuterInvalidAuthorityReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("validOuterInvalidAuthorityReceiverB", track, Coin.ZERO);
        Account receiverC = createAccount("validOuterInvalidAuthorityReceiverC", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE, // invalid authorization nonce
                authority.getEcKey());

        Transaction legacyFromAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction independentLegacyTx = createLegacyTx(
                independentSender,
                receiverC.getAddress(),
                BigInteger.ZERO,
                chainId);

        Block block = createParallelTestBlock(parent, Arrays.asList(type4Tx, legacyFromAuthority, independentLegacyTx));

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2, 3 } : null, result.getTxEdges());

        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyFromAuthority, result.getExecutedTransactions().get(1));
        Assertions.assertEquals(independentLegacyTx, result.getExecutedTransactions().get(2));

        assertBlockTotals(block, result, 88_000L, Coin.valueOf(88_000L));
        assertReceiptsGasUsedAndStatus(result, 46_000L, 21_000L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4WithValidAndInvalidAuthorizationsShouldTrackBothWriteAndReadDependencies(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("mixedAuthType4Sender", track, Coin.valueOf(2_000_000));
        Account validAuthority = createAccount("mixedAuthValidAuthority", track, Coin.valueOf(1_000_000));
        Account invalidAuthority = createAccount("mixedAuthInvalidAuthority", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("mixedAuthReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("mixedAuthReceiverB", track, Coin.ZERO);
        Account receiverC = createAccount("mixedAuthReceiverC", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        SetCodeAuthorization validAuthorization = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                validAuthority.getEcKey());

        SetCodeAuthorization invalidAuthorization = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                chainId,
                invalidAuthority.getEcKey());

        Transaction type4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverA.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(Arrays.asList(validAuthorization, invalidAuthorization))
                .build();
        type4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction legacyFromValidAuthority = createLegacyTx(
                validAuthority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction legacyFromInvalidAuthority = createLegacyTx(
                invalidAuthority,
                receiverC.getAddress(),
                BigInteger.ZERO,
                chainId);

        Block block = createParallelTestBlock(parent, Arrays.asList(
                type4Tx,
                legacyFromValidAuthority,
                legacyFromInvalidAuthority));

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 3 } : null, result.getTxEdges());

        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyFromValidAuthority, result.getExecutedTransactions().get(1));
        Assertions.assertEquals(legacyFromInvalidAuthority, result.getExecutedTransactions().get(2));

        assertBlockTotals(block, result, 103_500L, Coin.valueOf(103_500L));
        assertReceiptsGasUsedAndStatus(result, 61_500L, 21_000L, 21_000L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4DependencyGroupShouldRemainParallelAndRemascShouldRemainSequential(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("type4RemascAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("type4RemascSender", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("type4RemascReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("type4RemascReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                authority.getEcKey());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ONE,
                chainId);

        Transaction remascTx = new RemascTransaction(1L);

        Block block = createParallelTestBlock(parent, Arrays.asList(
                type4Tx,
                legacyDependingOnAuthority,
                remascTx));

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 2 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        Assertions.assertEquals(type4Tx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(legacyDependingOnAuthority, result.getExecutedTransactions().get(1));
        Assertions.assertTrue(result.getExecutedTransactions().get(2) instanceof RemascTransaction);

        assertBlockTotals(block, result, 57_500L, Coin.valueOf(57_500L));
        assertReceiptsGasUsedAndStatus(result, 36_500L, 21_000L, 0L);
    }

    @Test
    void parallelBlockWithWrongEdgesSplittingFailedAuthorizationReadDependencyShouldBeRejected() {
        doReturn(true).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("wrongEdgesInvalidAuthType4Sender", track, Coin.valueOf(1_000_000));
        Account authority = createAccount("wrongEdgesInvalidAuthAuthority", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("wrongEdgesInvalidAuthReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("wrongEdgesInvalidAuthReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                authority.getEcKey());

        Transaction legacyFromAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        Arrays.asList(type4Tx, legacyFromAuthority),
                        Collections.emptyList(),
                        1,
                        null,
                        getParallelTestGasLimit(parent),
                        parent.getCoinbase(),
                        new short[] { 1, 2 });

        BlockResult result = executor.execute(
                null,
                0,
                block,
                parent.getHeader(),
                true,
                false,
                true);

        Assertions.assertSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void parallelExecutionWithInvalidAuthorizationReadDependencyShouldMatchMiningState(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account type4Sender = createAccount("parallelInvalidAuthType4Sender", track, Coin.valueOf(1_000_000));
        Account authority = createAccount("parallelInvalidAuthAuthority", track, Coin.valueOf(1_000_000));
        Account independentSender = createAccount("parallelInvalidAuthIndependent", track, Coin.valueOf(1_000_000));
        Account receiverA = createAccount("parallelInvalidAuthReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("parallelInvalidAuthReceiverB", track, Coin.ZERO);
        Account receiverC = createAccount("parallelInvalidAuthReceiverC", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        Transaction type4Tx = createType4Tx(
                type4Sender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId,
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                authority.getEcKey());

        Transaction legacyFromAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction independentLegacyTx = createLegacyTx(
                independentSender,
                receiverC.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction remascTx = new RemascTransaction(1L);

        Block block = createParallelTestBlock(parent, Arrays.asList(
                type4Tx,
                legacyFromAuthority,
                independentLegacyTx,
                remascTx));

        BlockResult miningResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, miningResult);
        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2, 3 } : null, miningResult.getTxEdges());

        BlockResult parallelResult = executor.execute(
                null,
                0,
                block,
                parent.getHeader(),
                false,
                false,
                false);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, parallelResult);
        Assertions.assertEquals(miningResult.getExecutedTransactions(), parallelResult.getExecutedTransactions());
        Assertions.assertEquals(miningResult.getGasUsed(), parallelResult.getGasUsed());
        Assertions.assertEquals(miningResult.getPaidFees(), parallelResult.getPaidFees());

        Assertions.assertArrayEquals(
                miningResult.getFinalState().getHash().getBytes(),
                parallelResult.getFinalState().getHash().getBytes());

        assertBlockTotals(block, miningResult, 88_000L, Coin.valueOf(88_000L));
        assertReceiptsGasUsedAndStatus(miningResult, 46_000L, 21_000L, 21_000L, 0L);

        assertResultTotals(parallelResult, 88_000L, Coin.valueOf(88_000L));
        assertReceiptsGasUsedAndStatus(parallelResult, 46_000L, 21_000L, 21_000L, 0L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void parallelExecutionWithRepeatedAuthorityAuthorizationsShouldMatchMiningState(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account authority = createAccount("parallelRepeatedAuthority", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("parallelRepeatedType4Sender", track, Coin.valueOf(2_000_000));
        Account receiverA = createAccount("parallelRepeatedReceiverA", track, Coin.ZERO);
        Account receiverB = createAccount("parallelRepeatedReceiverB", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        SetCodeAuthorization authorizationNonce0 = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ZERO,
                chainId,
                authority.getEcKey());

        SetCodeAuthorization authorizationNonce1 = createValidAuthorizationTuple(
                new RskAddress(new ECKey().getAddress()),
                BigInteger.ONE,
                chainId,
                authority.getEcKey());

        Transaction type4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverA.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(Arrays.asList(authorizationNonce0, authorizationNonce1))
                .build();
        type4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction legacyDependingOnAuthority = createLegacyTx(
                authority,
                receiverB.getAddress(),
                BigInteger.valueOf(2),
                chainId);

        Transaction remascTx = new RemascTransaction(1L);

        Block block = createParallelTestBlock(parent, Arrays.asList(
                type4Tx,
                legacyDependingOnAuthority,
                remascTx));

        BlockResult miningResult = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, miningResult);
        Assertions.assertArrayEquals(activeRskip144 ? new short[] { 2 } : null, miningResult.getTxEdges());

        BlockResult parallelResult = executor.execute(
                null,
                0,
                block,
                parent.getHeader(),
                false,
                false,
                false);

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, parallelResult);
        Assertions.assertEquals(miningResult.getExecutedTransactions(), parallelResult.getExecutedTransactions());
        Assertions.assertEquals(miningResult.getGasUsed(), parallelResult.getGasUsed());
        Assertions.assertEquals(miningResult.getPaidFees(), parallelResult.getPaidFees());

        Assertions.assertArrayEquals(
                miningResult.getFinalState().getHash().getBytes(),
                parallelResult.getFinalState().getHash().getBytes());

        assertBlockTotals(block, miningResult, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(miningResult, 52_000L, 21_000L, 0L);

        assertResultTotals(parallelResult, 73_000L, Coin.valueOf(73_000L));
        assertReceiptsGasUsedAndStatus(parallelResult, 52_000L, 21_000L, 0L);
    }

    @ParameterizedTest(name = "rskip144={0}")
    @ValueSource(booleans = { true, false })
    void type4ThatDoesNotFitParallelSublistAndRemascShouldBothExecuteSequentially(boolean activeRskip144) {
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());

        byte chainId = config.getNetworkConstants().getChainId();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        Repository track = repository.startTracking();
        Account legacySender = createAccount("parallelLegacyBeforeHugeType4", track, Coin.valueOf(1_000_000));
        Account type4Sender = createAccount("hugeType4WithRemascSender", track, Coin.valueOf(10_000_000));
        Account receiverA = createAccount("parallelLegacyBeforeHugeType4Receiver", track, Coin.ZERO);
        Account receiverB = createAccount("hugeType4WithRemascReceiver", track, Coin.ZERO);
        track.commit();

        Block parent = blockchain.getBestBlock();
        parent.setStateRoot(repository.getRoot());

        byte[] gasLimit = getParallelTestGasLimit(parent);

        Block gasProbeBlock = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        Collections.emptyList(),
                        Collections.emptyList(),
                        1,
                        null,
                        gasLimit,
                        parent.getCoinbase(),
                        null);

        long parallelSublistGasLimit =
                BlockUtils.getSublistGasLimit(gasProbeBlock, false, MIN_SEQUENTIAL_SET_GAS_LIMIT);

        long sequentialSublistGasLimit =
                BlockUtils.getSublistGasLimit(gasProbeBlock, true, MIN_SEQUENTIAL_SET_GAS_LIMIT);

        Assertions.assertTrue(parallelSublistGasLimit > 0);
        Assertions.assertTrue(sequentialSublistGasLimit > parallelSublistGasLimit);

        Transaction parallelLegacyTx = createLegacyTx(
                legacySender,
                receiverA.getAddress(),
                BigInteger.ZERO,
                chainId);

        Transaction hugeType4Tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(BigInteger.ZERO)
                .gasLimit(BigInteger.valueOf(parallelSublistGasLimit + 1))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiverB.getAddress())
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(List.of(createValidAuthorizationTuple(
                        new RskAddress(new ECKey().getAddress()),
                        BigInteger.ZERO,
                        chainId,
                        new ECKey())))
                .build();
        hugeType4Tx.sign(type4Sender.getEcKey().getPrivKeyBytes());

        Transaction remascTx = new RemascTransaction(1L);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        Arrays.asList(parallelLegacyTx, hugeType4Tx, remascTx),
                        Collections.emptyList(),
                        1,
                        null,
                        gasLimit,
                        parent.getCoinbase(),
                        null);

        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertEquals(3, result.getExecutedTransactions().size());

        short[] expectedEdges = activeRskip144 ? new short[] { 1 } : null;

        Assertions.assertArrayEquals(expectedEdges, result.getTxEdges());
        Assertions.assertArrayEquals(expectedEdges, block.getHeader().getTxExecutionSublistsEdges());

        Assertions.assertEquals(parallelLegacyTx, result.getExecutedTransactions().get(0));
        Assertions.assertEquals(hugeType4Tx, result.getExecutedTransactions().get(1));
        Assertions.assertTrue(result.getExecutedTransactions().get(2) instanceof RemascTransaction);

        assertBlockTotals(block, result, 67_000L, Coin.valueOf(67_000L));
        assertReceiptsGasUsedAndStatus(result, 21_000L, 46_000L, 0L);
    }



    private Transaction createLegacyTx(Account sender, RskAddress receiver, BigInteger nonce, byte chainId) {
        Transaction tx = Transaction.builder()
                .nonce(nonce)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21_000))
                .receiveAddress(receiver)
                .chainId(chainId)
                .value(BigInteger.TEN)
                .build();

        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private Transaction createType1Tx(Account sender, RskAddress receiver, BigInteger nonce, byte chainId) {
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_1)
                .chainId(chainId)
                .nonce(nonce)
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(30_000))
                .receiveAddress(receiver)
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .accessList(TYPE1_ACCESS_LIST)
                .build();

        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private Transaction createType2Tx(Account sender, RskAddress receiver, BigInteger nonce, byte chainId) {
        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_2)
                .chainId(chainId)
                .nonce(nonce)
                .gasLimit(BigInteger.valueOf(21_000))
                .maxPriorityFeePerGas(Coin.valueOf(2))
                .maxFeePerGas(Coin.valueOf(3))
                .receiveAddress(receiver)
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .build();

        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private static void assertNonceAndBalance(Repository state, Account account, long expectedNonce, long expectedBalance) {
        Assertions.assertEquals(BigInteger.valueOf(expectedNonce), state.getNonce(account.getAddress()));
        Assertions.assertEquals(Coin.valueOf(expectedBalance), state.getBalance(account.getAddress()));
    }

    private static long[] receiptGasInExecutedOrder(BlockResult result, Transaction type1Tx) {
        return result.getExecutedTransactions().stream()
                .mapToLong(tx -> tx.equals(type1Tx) ? TYPE1_TX_GAS : 21_000L)
                .toArray();
    }

    private Transaction createType4Tx(
            Account sender,
            RskAddress receiver,
            BigInteger nonce,
            byte chainId,
            RskAddress delegatedAddress,
            BigInteger authorizationNonce,
            ECKey authorityKey) {

        Transaction tx = Transaction.builder()
                .type(TransactionType.TYPE_4)
                .chainId(chainId)
                .nonce(nonce)
                .gasLimit(BigInteger.valueOf(100_000))
                .maxPriorityFeePerGas(Coin.valueOf(1))
                .maxFeePerGas(Coin.valueOf(1))
                .receiveAddress(receiver)
                .value(BigInteger.TEN)
                .data(EMPTY_BYTE_ARRAY)
                .authorizationList(List.of(createValidAuthorizationTuple(
                        delegatedAddress,
                        authorizationNonce,
                        chainId,
                        authorityKey)))
                .build();

        tx.sign(sender.getEcKey().getPrivKeyBytes());
        return tx;
    }

    private Block createParallelTestBlock(Block parent, List<Transaction> txs) {
        byte[] gasLimit = getParallelTestGasLimit(parent);

        Block block = new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        parent,
                        txs,
                        Collections.emptyList(),
                        1,
                        null,
                        gasLimit,
                        parent.getCoinbase(),
                        null);

        Assertions.assertTrue(
                BlockUtils.getSublistGasLimit(block, false, MIN_SEQUENTIAL_SET_GAS_LIMIT) > 0,
                "Test setup must enable parallel sublists");

        return block;
    }

    private TestObjects generateBlockWithOneTransaction(Boolean activeRskip144, boolean rskip126IsActive) {
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = new MutableRepository(trieStore, new Trie(trieStore));

        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(30000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));

        track.commit();

        Assertions.assertFalse(Arrays.equals(EMPTY_TRIE_HASH, repository.getRoot()));

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, rskip126IsActive);

        Transaction tx1 = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx1.sign(account.getEcKey().getPrivKeyBytes());
        Transaction tx = tx1;
        List<Transaction> txs = Collections.singletonList(tx);

        List<BlockHeader> uncles = new ArrayList<>();

        // getGenesisBlock() modifies the repository, adding some pre-mined accounts
        // Not nice for a getter, but it is what it is :(
        Block genesis = BlockChainImplTest.getGenesisBlock(trieStore);
        genesis.setStateRoot(repository.getRoot());

        // Returns the root state prior block execution but after loading
        // some sample accounts (account/account2) and the premined accounts
        // in genesis.
        byte[] rootPriorExecution = repository.getRoot();

        Block block = new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(genesis, txs, uncles,
                1, null);

        executor.executeAndFill(block, genesis.getHeader());
        repository.save();

        return new TestObjects(trieStore, block, genesis, tx, account, rootPriorExecution);
    }

    private Block getBlockWithOneTransaction() {
        // first we modify the best block to have two accounts with balance
        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(30000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));

        track.commit();

        Block bestBlock = blockchain.getBestBlock();
        bestBlock.setStateRoot(repository.getRoot());

        // then we create the new block to connect
        Transaction tx = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx.sign(account.getEcKey().getPrivKeyBytes());
        List<Transaction> txs = Collections.singletonList(
                tx);

        List<BlockHeader> uncles = new ArrayList<>();
        return new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(bestBlock, txs, uncles, 1,
                null);
    }

    private Block getBlockWithTwoTransactions() {
        // first we modify the best block to have two accounts with balance
        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(60000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));

        track.commit();

        Assertions.assertFalse(Arrays.equals(EMPTY_TRIE_HASH, repository.getRoot()));

        Block bestBlock = blockchain.getBestBlock();
        bestBlock.setStateRoot(repository.getRoot());

        // then we create the new block to connect
        Transaction tx = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()).add(BigInteger.ONE))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx.sign(account.getEcKey().getPrivKeyBytes());
        Transaction tx1 = Transaction
                .builder()
                .nonce(repository.getNonce(account.getAddress()))
                .gasPrice(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21000))
                .receiveAddress(account2.getAddress())
                .chainId(config.getNetworkConstants().getChainId())
                .value(BigInteger.TEN)
                .build();
        tx1.sign(account.getEcKey().getPrivKeyBytes());
        List<Transaction> txs = Arrays.asList(
                tx1,
                tx);

        List<BlockHeader> uncles = new ArrayList<>();
        return new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(bestBlock, txs, uncles, 1,
                null);
    }

    private Block getBlockWithTwoDependentTransactions(short[] edges) {
        int nTxs = 2;

        Repository track = repository.startTracking();
        List<Account> accounts = new LinkedList<>();

        for (int i = 0; i < nTxs; i++) {
            accounts.add(createAccount("accounttest" + i, track, Coin.valueOf(60000)));
        }
        track.commit();
        Block bestBlock = blockchain.getBestBlock();
        bestBlock.setStateRoot(repository.getRoot());

        List<Transaction> txs = new LinkedList<>();

        for (int i = 0; i < nTxs; i++) {
            Transaction tx = Transaction.builder()
                    .nonce(BigInteger.ZERO)
                    .gasPrice(BigInteger.ONE)
                    .gasLimit(BigInteger.valueOf(21000))
                    .receiveAddress(accounts.get((i + 1) % 2).getAddress())
                    .chainId(config.getNetworkConstants().getChainId())
                    .value(BigInteger.TEN)
                    .build();
            tx.sign(accounts.get(i).getEcKey().getPrivKeyBytes());
            txs.add(tx);
        }
        List<BlockHeader> uncles = new ArrayList<>();
        byte[] gasLimit = getParallelTestGasLimit(bestBlock);

        return new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        bestBlock,
                        txs,
                        uncles,
                        1,
                        null,
                        gasLimit,
                        bestBlock.getCoinbase(),
                        edges);
    }

    // Testing strange Txs
    private Block getBlockWithTenTransactions(short[] edges) {
        int nTxs = 10;
        int nAccounts = nTxs * 2;
        Repository track = repository.startTracking();
        List<Account> accounts = new LinkedList<>();

        for (int i = 0; i < nAccounts; i++) {
            accounts.add(createAccount("accounttest" + i, track, Coin.valueOf(60000)));
        }
        track.commit();
        Block bestBlock = blockchain.getBestBlock();
        bestBlock.setStateRoot(repository.getRoot());

        List<Transaction> txs = new LinkedList<>();

        for (int i = 0; i < nTxs; i++) {
            Transaction tx = Transaction.builder()
                    .nonce(BigInteger.ZERO)
                    .gasPrice(BigInteger.ONE)
                    .gasLimit(BigInteger.valueOf(21000))
                    .receiveAddress(accounts.get(i + nTxs).getAddress())
                    .chainId(config.getNetworkConstants().getChainId())
                    .value(BigInteger.TEN)
                    .build();
            tx.sign(accounts.get(i).getEcKey().getPrivKeyBytes());
            txs.add(tx);
        }
        List<BlockHeader> uncles = new ArrayList<>();
        byte[] gasLimit = getParallelTestGasLimit(bestBlock);

        return new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        bestBlock,
                        txs,
                        uncles,
                        1,
                        null,
                        gasLimit,
                        bestBlock.getCoinbase(),
                        edges);
    }

    private byte[] getParallelTestGasLimit(Block parent) {
        long parentGasLimit = GasCost.toGas(parent.getGasLimit());
        long desiredGasLimit = parentGasLimit;
        if (desiredGasLimit <= MIN_SEQUENTIAL_SET_GAS_LIMIT) {
            desiredGasLimit = MIN_SEQUENTIAL_SET_GAS_LIMIT + 1_000_000L;
        }
        return BigInteger.valueOf(desiredGasLimit).toByteArray();
    }

    private short[] expectedEdgesForIndependentTransactions(Block block, int txCount, long txGasLimit) {
        long parallelSublistGasLimit = BlockUtils.getSublistGasLimit(block, false, MIN_SEQUENTIAL_SET_GAS_LIMIT);
        int sublistCount = Constants.getTransactionExecutionThreads();

        if (parallelSublistGasLimit <= 0 || txCount <= 0 || txGasLimit <= 0) {
            return new short[0];
        }

        long[] gasUsedBySublist = new long[sublistCount];
        int[] txsBySublist = new int[sublistCount];

        for (int i = 0; i < txCount; i++) {
            int candidate = -1;
            long lowestGasUsed = Long.MAX_VALUE;

            for (int sublistIndex = 0; sublistIndex < sublistCount; sublistIndex++) {
                long updatedGasUsed = gasUsedBySublist[sublistIndex] + txGasLimit;
                if (updatedGasUsed <= parallelSublistGasLimit && gasUsedBySublist[sublistIndex] < lowestGasUsed) {
                    candidate = sublistIndex;
                    lowestGasUsed = gasUsedBySublist[sublistIndex];
                }
            }

            if (candidate == -1) {
                break;
            }

            gasUsedBySublist[candidate] += txGasLimit;
            txsBySublist[candidate]++;
        }

        List<Short> edges = new ArrayList<>();
        short cumulative = 0;
        for (int count : txsBySublist) {
            if (count == 0) {
                continue;
            }
            cumulative += (short) count;
            edges.add(cumulative);
        }

        short[] result = new short[edges.size()];
        for (int i = 0; i < edges.size(); i++) {
            result[i] = edges.get(i);
        }
        return result;
    }

    private short[] expectedEdgesForIndependentTransactions(Block block) {
        if (block.getTransactionsList().isEmpty()) {
            return new short[0];
        }

        long txGasLimit = GasCost.toGas(block.getTransactionsList().get(0).getGasLimit());
        return expectedEdgesForIndependentTransactions(block, block.getTransactionsList().size(), txGasLimit);
    }

    private Block getBlockWithNIndependentTransactions(int numberOfTxs, BigInteger txGasLimit, boolean withRemasc) {
        int nAccounts = numberOfTxs * 2;
        Repository track = repository.startTracking();
        List<Account> accounts = new LinkedList<>();

        for (int i = 0; i < nAccounts; i++) {
            accounts.add(createAccount("accounttest" + i, track, Coin.valueOf(600000)));
        }
        track.commit();
        Block bestBlock = blockchain.getBestBlock();
        bestBlock.setStateRoot(repository.getRoot());

        List<Transaction> txs = new LinkedList<>();

        for (int i = 0; i < numberOfTxs; i++) {
            Transaction tx = Transaction.builder()
                    .nonce(BigInteger.ZERO)
                    .gasPrice(BigInteger.ONE)
                    .gasLimit(txGasLimit)
                    .receiveAddress(accounts.get(i + numberOfTxs).getAddress())
                    .chainId(config.getNetworkConstants().getChainId())
                    .value(BigInteger.TEN)
                    .build();
            tx.sign(accounts.get(i).getEcKey().getPrivKeyBytes());
            txs.add(tx);
        }

        if (withRemasc) {
            txs.add(new RemascTransaction(1L));
        }

        List<BlockHeader> uncles = new ArrayList<>();

        return new BlockGenerator(Constants.regtest(), activationConfig)
                .createChildBlockUsingCoinbase(
                        bestBlock,
                        txs,
                        uncles,
                        1,
                        null,
                        bestBlock.getGasLimit(),
                        bestBlock.getCoinbase(),
                        null);
    }

    /// //////////////////////////////////////////
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlocksWithOneStrangeTransactions1(Boolean activeRskip144) {
        // will fail to create an address that is not 20 bytes long
        Assertions.assertThrows(RuntimeException.class,
                () -> generateBlockWithOneStrangeTransaction(0, activeRskip144));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlocksWithOneStrangeTransactions2(Boolean activeRskip144) {
        // will fail to create an address that is not 20 bytes long
        Assertions.assertThrows(RuntimeException.class,
                () -> generateBlockWithOneStrangeTransaction(1, activeRskip144));
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlocksWithOneStrangeTransactions3(Boolean activeRskip144) {
        // the wrongly-encoded value parameter will be re-encoded with the correct
        // serialization and won't fail
        executeBlockWithOneStrangeTransaction(false, false, generateBlockWithOneStrangeTransaction(2, activeRskip144),
                activeRskip144);
    }

    private void executeBlockWithOneStrangeTransaction(
            boolean mustFailValidation,
            boolean mustFailExecution,
            TestObjects objects,
            Boolean activeRskip144) {
        Block parent = objects.getParent();
        Block block = objects.getBlock();
        TrieStore trieStore = objects.getTrieStore();
        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);
        Repository repository = new MutableRepository(trieStore,
                trieStore.retrieve(objects.getParent().getStateRoot()).get());
        Transaction tx = objects.getTransaction();
        Account account = objects.getAccount();

        BlockValidatorBuilder validatorBuilder = new BlockValidatorBuilder();

        // Only adding one rule
        validatorBuilder.addBlockTxsFieldsValidationRule();
        BlockValidatorImpl validator = validatorBuilder.build();

        Assertions.assertEquals(validator.isValid(block), !mustFailValidation);
        if (mustFailValidation) {
            // If it fails validation, is it important if it fails or not execution? I don't
            // think so.
            return;
        }

        BlockResult result = executor.executeForMining(block, parent.getHeader(), false, false, true);

        Assertions.assertNotNull(result);
        if (mustFailExecution) {
            Assertions.assertEquals(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
            return;
        }

        Assertions.assertNotNull(result.getTransactionReceipts());
        Assertions.assertFalse(result.getTransactionReceipts().isEmpty());
        Assertions.assertEquals(1, result.getTransactionReceipts().size());

        TransactionReceipt receipt = result.getTransactionReceipts().get(0);
        Assertions.assertEquals(tx, receipt.getTransaction());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getGasUsed()).longValue());
        Assertions.assertEquals(21000, new BigInteger(1, receipt.getCumulativeGas()).longValue());

        Assertions.assertEquals(21000, result.getGasUsed());
        Assertions.assertEquals(Coin.valueOf(21000), result.getPaidFees());

        Assertions.assertFalse(Arrays.equals(repository.getRoot(), result.getFinalState().getHash().getBytes()));

        byte[] calculatedLogsBloom = BlockExecutor.calculateLogsBloom(result.getTransactionReceipts());
        Assertions.assertEquals(256, calculatedLogsBloom.length);
        Assertions.assertArrayEquals(new byte[256], calculatedLogsBloom);

        AccountState accountState = repository.getAccountState(account.getAddress());

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000), accountState.getBalance().asBigInteger());

        Repository finalRepository = new MutableRepository(trieStore,
                trieStore.retrieve(result.getFinalState().getHash().getBytes()).get());

        accountState = finalRepository.getAccountState(account.getAddress());

        Assertions.assertNotNull(accountState);
        Assertions.assertEquals(BigInteger.valueOf(30000 - 21000 - 10), accountState.getBalance().asBigInteger());
    }

    public TestObjects generateBlockWithOneStrangeTransaction(int strangeTransactionType, Boolean activeRskip144) {
        TrieStore trieStore = new TrieStoreImpl(new HashMapDB());
        Repository repository = new MutableRepository(trieStore, new Trie(trieStore));
        Repository track = repository.startTracking();

        Account account = createAccount("acctest1", track, Coin.valueOf(30000));
        Account account2 = createAccount("acctest2", track, Coin.valueOf(10L));

        track.commit();

        Assertions.assertFalse(Arrays.equals(EMPTY_TRIE_HASH, repository.getRoot()));

        BlockExecutor executor = buildBlockExecutor(trieStore, activeRskip144, RSKIP_126_IS_ACTIVE);

        List<Transaction> txs = new ArrayList<>();
        Transaction tx = createStrangeTransaction(
                account,
                account2,
                BigInteger.TEN,
                repository.getNonce(account.getAddress()),
                strangeTransactionType);
        txs.add(tx);

        List<BlockHeader> uncles = new ArrayList<>();

        Block genesis = BlockChainImplTest.getGenesisBlock(trieStore);
        genesis.setStateRoot(repository.getRoot());
        Block block = new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(genesis, txs, uncles,
                1, null);

        executor.executeAndFillReal(block, genesis.getHeader()); // Forces all transactions included
        repository.save();

        return new TestObjects(trieStore, block, genesis, tx, account);
    }

    private byte[] calculateTxTrieRoot(List<Transaction> transactions, long blockNumber) {
        return BlockHashesHelper.getTxTrieRoot(
                transactions,
                config.getActivationConfig().isActive(ConsensusRule.RSKIP126, blockNumber));
    }

    private BlockExecutor buildBlockExecutor(TrieStore store, Boolean activeRskip144, boolean rskip126IsActive) {
        return buildBlockExecutor(store, config, activeRskip144, rskip126IsActive);
    }

    private BlockExecutor buildBlockExecutor(TrieStore store, RskSystemProperties config, Boolean activeRskip144,
                                             Boolean activeRskip126) {
        RskSystemProperties cfg = spy(config);
        doReturn(activationConfig).when(cfg).getActivationConfig();
        doReturn(activeRskip144).when(activationConfig).isActive(eq(RSKIP144), anyLong());
        doReturn(activeRskip126).when(activationConfig).isActive(eq(RSKIP126), anyLong());

        StateRootHandler stateRootHandler = new StateRootHandler(cfg.getActivationConfig(),
                new StateRootsStoreImpl(new HashMapDB()));

        Factory btcBlockStoreFactory = new RepositoryBtcBlockStoreWithCache.Factory(
                cfg.getNetworkConstants().getBridgeConstants().getBtcParams());

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                btcBlockStoreFactory, cfg.getNetworkConstants().getBridgeConstants(), cfg.getActivationConfig(),
                new BlockTxSignatureCache(new ReceivedTxSignatureCache()));

        BlockTxSignatureCache signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());

        return new BlockExecutor(
                new RepositoryLocator(store, stateRootHandler),
                new TransactionExecutorFactory(
                        cfg,
                        null,
                        null,
                        BLOCK_FACTORY,
                        new ProgramInvokeFactoryImpl(),
                        new PrecompiledContracts(cfg, bridgeSupportFactory, signatureCache),
                        signatureCache),
                cfg);
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithContractEmittingLogsUsingDsl(boolean isRSKIP144Activated) throws Exception {
        TestSystemProperties config = new TestSystemProperties(
                rawConfig -> rawConfig.withValue("blockchain.config.consensusRules.rskip144",
                        ConfigValueFactory.fromAnyRef(isRSKIP144Activated ? 1 : -1)));

        // Use DSL to set up the blockchain with log-emitting contract
        DslParser parser = DslParser.fromResource("dsl/log_indexes_pte.txt");
        World world = new World(config);
        WorldDslProcessor processor = new WorldDslProcessor(world);
        processor.processCommands(parser);

        // Get the blocks created by DSL
        Block deployBlock = world.getBlockByName("b01");
        Block callBlock = world.getBlockByName("b02"); // Now contains all three transactions

        Assertions.assertNotNull(deployBlock);
        Assertions.assertNotNull(callBlock);

        // Verify the deployment transaction was successful
        TransactionReceipt deployReceipt = world.getTransactionReceiptByName("txDeploy");
        Assertions.assertNotNull(deployReceipt);
        Assertions.assertTrue(deployReceipt.isSuccessful());

        // Verify all three transactions are in the same block
        Assertions.assertEquals(3, callBlock.getTransactionsList().size(), "Block b02 should contain 3 transactions");

        // Verify the first function call transaction and its logs
        TransactionReceipt callReceipt = world.getTransactionReceiptByName("txCallEmit");
        Assertions.assertNotNull(callReceipt);
        Assertions.assertTrue(callReceipt.isSuccessful());

        // Most importantly: verify that logs were emitted
        Assertions.assertNotNull(callReceipt.getLogInfoList());
        Assertions.assertFalse(callReceipt.getLogInfoList().isEmpty());
        Assertions.assertEquals(2, callReceipt.getLogInfoList().size(), "Should emit exactly 2 logs");

        // Verify the second function call transaction and its logs
        TransactionReceipt callReceipt2 = world.getTransactionReceiptByName("txCallEmit2");
        Assertions.assertNotNull(callReceipt2);
        Assertions.assertTrue(callReceipt2.isSuccessful());
        Assertions.assertNotNull(callReceipt2.getLogInfoList());
        Assertions.assertFalse(callReceipt2.getLogInfoList().isEmpty());
        Assertions.assertEquals(2, callReceipt2.getLogInfoList().size(), "Second call should emit exactly 2 logs");

        // Verify the third function call transaction and its logs
        TransactionReceipt callReceipt3 = world.getTransactionReceiptByName("txCallEmit3");
        Assertions.assertNotNull(callReceipt3);
        Assertions.assertTrue(callReceipt3.isSuccessful());
        Assertions.assertNotNull(callReceipt3.getLogInfoList());
        Assertions.assertFalse(callReceipt3.getLogInfoList().isEmpty());
        Assertions.assertEquals(2, callReceipt3.getLogInfoList().size(), "Third call should emit exactly 2 logs");

        // Verify logs from first call contain the expected contract address
        org.ethereum.vm.LogInfo logInfo1 = callReceipt.getLogInfoList().get(0);
        org.ethereum.vm.LogInfo logInfo2 = callReceipt.getLogInfoList().get(1);

        // Verify logs from second call contain the expected contract address
        org.ethereum.vm.LogInfo logInfo3 = callReceipt2.getLogInfoList().get(0);
        org.ethereum.vm.LogInfo logInfo4 = callReceipt2.getLogInfoList().get(1);

        // Verify logs from third call contain the expected contract address
        org.ethereum.vm.LogInfo logInfo5 = callReceipt3.getLogInfoList().get(0);
        org.ethereum.vm.LogInfo logInfo6 = callReceipt3.getLogInfoList().get(1);

        // Verify that all logs from the same block have correct sequential log indexes
        // Since all transactions are in the same block, log indexes should be
        // sequential across all transactions:
        // Transaction 1 (txCallEmit) should have logs at indexes 0, 1
        // Transaction 2 (txCallEmit2) should have logs at indexes 2, 3
        // Transaction 3 (txCallEmit3) should have logs at indexes 4, 5
        Assertions.assertEquals(0, logInfo1.getLogIndex(), "First log should have index 0");
        Assertions.assertEquals(1, logInfo2.getLogIndex(), "Second log should have index 1");
        Assertions.assertEquals(2, logInfo3.getLogIndex(), "Third log should have index 2");
        Assertions.assertEquals(3, logInfo4.getLogIndex(), "Fourth log should have index 3");
        Assertions.assertEquals(4, logInfo5.getLogIndex(), "Fifth log should have index 4");
        Assertions.assertEquals(5, logInfo6.getLogIndex(), "Sixth log should have index 5");
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithLogEmittingContractAndVerifyLogIndexes(boolean isRSKIP144Activated) throws Exception {
        TestSystemProperties config = new TestSystemProperties(
                rawConfig -> rawConfig.withValue("blockchain.config.consensusRules.rskip144",
                        ConfigValueFactory.fromAnyRef(isRSKIP144Activated ? 1 : -1)));

        // Now use DSL to create a block with log-emitting contract for log index
        // verification
        DslParser parser = DslParser.fromResource("dsl/log_indexes_pte.txt");
        World world = new World(config);
        WorldDslProcessor processor = new WorldDslProcessor(world);
        processor.processCommands(parser);

        // Get the blocks created by DSL
        Block deployBlock = world.getBlockByName("b01");
        Block callBlock1 = world.getBlockByName("b02");
        Block callBlock2 = world.getBlockByName("b03");

        Assertions.assertNotNull(deployBlock);
        Assertions.assertNotNull(callBlock1);
        Assertions.assertNotNull(callBlock2);

        BlockResult result = world.getBlockExecutor().execute(null, 0, callBlock2, callBlock1.getHeader(), false, false,
                false);

        List<TransactionReceipt> transactionReceipts = result.getTransactionReceipts();

        Assertions.assertNotNull(transactionReceipts);

        Assertions.assertEquals(0, transactionReceipts.get(0).getLogInfoList().get(0).getLogIndex(),
                "First log should have index 0");
        Assertions.assertEquals(1, transactionReceipts.get(0).getLogInfoList().get(1).getLogIndex(),
                "Second log should have index 1");
        Assertions.assertEquals(2, transactionReceipts.get(1).getLogInfoList().get(0).getLogIndex(),
                "Third log should have index 2");
        Assertions.assertEquals(3, transactionReceipts.get(1).getLogInfoList().get(1).getLogIndex(),
                "Fourth log should have index 3");
        Assertions.assertEquals(4, transactionReceipts.get(2).getLogInfoList().get(0).getLogIndex(),
                "Fifth log should have index 4");
        Assertions.assertEquals(5, transactionReceipts.get(2).getLogInfoList().get(1).getLogIndex(),
                "Sixth log should have index 5");
    }

    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void executeBlockWithBaseEventFromRepository(boolean activeRskip535) {
        // given
        doReturn(activeRskip535).when(activationConfig).isActive(eq(ConsensusRule.RSKIP535), anyLong());

        Block parent = blockchain.getBestBlock();
        Block block = new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(parent);

        // Only test BlockHeaderV2 when RSKIP535 is active, as that's when it's created
        if (activeRskip535) {
            // Ensure we have a BlockHeaderV2
            Assertions.assertInstanceOf(BlockHeaderV2.class, block.getHeader(),
                    "Block should have BlockHeaderV2 header when RSKIP535 is active");

            // Create a real repository with the expected baseEvent value
            byte[] expectedBaseEvent = new byte[] { 0x01, 0x02, 0x03, 0x04, 0x05 };
            Repository repository = new MutableRepository(trieStore, new Trie(trieStore));
            repository.startTracking();

            // Set the baseEvent in the repository at the bridge address
            RskAddress bridgeAddress = PrecompiledContracts.BRIDGE_ADDR;
            DataWord baseEventKey = UnionBridgeStorageIndexKey.BASE_EVENT.getKey();
            repository.addStorageBytes(bridgeAddress, baseEventKey, expectedBaseEvent);
            repository.commit();

            // Update the parent block's state root to include our repository changes
            parent.setStateRoot(repository.getRoot());

            // when
            BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

            // then
            BlockResult result = executor.executeAndFill(block, parent.getHeader());
            Assertions.assertNotNull(result);
            Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
            Assertions.assertArrayEquals(expectedBaseEvent, result.getBlock().getBaseEvent(),
                    "BaseEvent should be set from repository when RSKIP535 is active");
        } else {
            // when RSKIP535 is not active, we should have a different header type
            Assertions.assertFalse(block.getHeader() instanceof BlockHeaderV2,
                    "Block should not have BlockHeaderV2 header when RSKIP535 is not active");

            BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);
            BlockResult result = executor.executeAndFill(block, parent.getHeader());

            // then
            Assertions.assertNotNull(result);
            Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
            Assertions.assertNull(result.getBlock().getBaseEvent());
        }
    }

    @Test
    void executeBlockWithBaseEventFromRepository_WhenRepositoryIsNull() {
        // given
        // Create a block with BlockHeaderV2
        Block parent = blockchain.getBestBlock();
        Block block = new BlockGenerator(Constants.regtest(), activationConfig).createChildBlock(parent);

        // Create a real repository but don't set any baseEvent
        Repository repository = new MutableRepository(trieStore, new Trie(trieStore));
        repository.startTracking();
        repository.commit();
        parent.setStateRoot(repository.getRoot());

        BlockExecutor executor = buildBlockExecutor(trieStore, true, RSKIP_126_IS_ACTIVE);

        // when
        BlockResult result = executor.executeAndFill(block, parent.getHeader());

        // then
        Assertions.assertNotNull(result);
        Assertions.assertNotSame(BlockResult.INTERRUPTED_EXECUTION_BLOCK_RESULT, result);
        Assertions.assertArrayEquals(EMPTY_BYTE_ARRAY, result.getBlock().getBaseEvent(),
                "BaseEvent should be set to empty array when repository has no baseEvent");
    }

    public static class TestObjects {
        private final TrieStore trieStore;
        private final Block block;
        private final Block parent;
        private final Transaction transaction;
        private final Account account;
        byte[] rootPriorExecution;

        public TestObjects(TrieStore trieStore, Block block, Block parent, Transaction transaction, Account account) {
            this.trieStore = trieStore;
            this.block = block;
            this.parent = parent;
            this.transaction = transaction;
            this.account = account;
        }

        public TestObjects(
                TrieStore trieStore,
                Block block,
                Block parent,
                Transaction transaction,
                Account account,
                byte[] rootPriorExecution) {
            this.trieStore = trieStore;
            this.block = block;
            this.parent = parent;
            this.transaction = transaction;
            this.account = account;
            this.rootPriorExecution = rootPriorExecution;
        }

        public TrieStore getTrieStore() {
            return this.trieStore;
        }

        public Block getBlock() {
            return this.block;
        }

        public Block getParent() {
            return this.parent;
        }

        public Transaction getTransaction() {
            return this.transaction;
        }

        public Account getAccount() {
            return this.account;
        }
    }

    protected SetCodeAuthorization createValidAuthorizationTuple(
            RskAddress delegatedAddress,
            BigInteger nonce,
            byte chainId,
            ECKey authorityKey
    ) {
        byte[] nonceBytes = CommonParsingUtils.unsignedBytes(nonce);
        byte[] rlpEncoded = RLP.encodeList(
                RLP.encodeBigInteger(BigInteger.valueOf(chainId)),
                RLP.encodeElement(delegatedAddress.getBytes()),
                RLP.encodeElement(nonceBytes)
        );

        byte[] payload = new byte[1 + rlpEncoded.length];
        payload[0] = 0x05;

        System.arraycopy(rlpEncoded, 0, payload, 1, rlpEncoded.length);

        ECDSASignature signature =
                ECDSASignature.fromSignature(authorityKey.sign(HashUtil.keccak256(payload)));

        return new SetCodeAuthorization(
                BigInteger.valueOf(chainId),
                delegatedAddress,
                nonceBytes,
                signature
        );
    }

    public static class SimpleEthereumListener extends TestCompositeEthereumListener {
        private Block latestBlock;
        private Block bestBlock;

        @Override
        public void trace(String output) {
        }

        @Override
        public void onNodeDiscovered(Node node) {

        }

        @Override
        public void onHandShakePeer(Channel channel, HelloMessage helloMessage) {

        }

        @Override
        public void onEthStatusUpdated(Channel channel, StatusMessage status) {

        }

        @Override
        public void onRecvMessage(Channel channel, Message message) {

        }

        @Override
        public void onBestBlock(Block block, List<TransactionReceipt> receipts) {
            bestBlock = block;
        }

        public Block getBestBlock() {
            return bestBlock;
        }

        @Override
        public void onBlock(Block block, List<TransactionReceipt> receipts) {
            latestBlock = block;
        }

        public Block getLatestBlock() {
            return latestBlock;
        }

        @Override
        public void onPeerDisconnect(String host, long port) {

        }

        @Override
        public void onPendingTransactionsReceived(List<Transaction> transactions) {

        }

        @Override
        public void onTransactionPoolChanged(TransactionPool transactionPool) {

        }

        @Override
        public void onNoConnections() {

        }

        @Override
        public void onPeerAddedToSyncPool(Channel peer) {

        }

        @Override
        public void onLongSyncDone() {

        }

        @Override
        public void onLongSyncStarted() {

        }
    }

    private static void assertResultTotals(BlockResult result, long expectedGasUsed, Coin expectedPaidFees) {
        Assertions.assertEquals(expectedGasUsed, result.getGasUsed());
        Assertions.assertEquals(expectedPaidFees, result.getPaidFees());
    }

    private static void assertBlockTotals(Block block, BlockResult result, long expectedGasUsed, Coin expectedPaidFees) {
        Assertions.assertEquals(expectedGasUsed, result.getGasUsed());
        Assertions.assertEquals(expectedPaidFees, result.getPaidFees());

        Assertions.assertEquals(expectedGasUsed, block.getGasUsed());
        Assertions.assertEquals(expectedPaidFees, block.getFeesPaidToMiner());
    }


    private static void assertReceiptsGasUsedAndStatus(BlockResult result, long... expectedGasUsedPerReceipt) {
        List<TransactionReceipt> receipts = result.getTransactionReceipts();
        Assertions.assertEquals(expectedGasUsedPerReceipt.length, receipts.size(), "unexpected receipt count");

        for (int i = 0; i < receipts.size(); i++) {
            TransactionReceipt receipt = receipts.get(i);
            Assertions.assertEquals(expectedGasUsedPerReceipt[i], ByteUtil.byteArrayToLong(receipt.getGasUsed()), "unexpected gas used on receipt " + i);
            Assertions.assertTrue(receipt.isSuccessful(), "unexpected status on receipt " + i);
        }
    }

}
