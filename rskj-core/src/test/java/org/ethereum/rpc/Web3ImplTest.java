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
package org.ethereum.rpc;

import co.rsk.Flusher;
import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.config.RskSystemProperties;
import co.rsk.config.TestSystemProperties;
import co.rsk.core.Coin;
import co.rsk.core.ReversibleTransactionExecutor;
import co.rsk.core.RskAddress;
import co.rsk.core.TransactionExecutorFactory;
import co.rsk.core.Wallet;
import co.rsk.core.WalletFactory;
import co.rsk.core.bc.BlockChainImpl;
import co.rsk.core.bc.TransactionPoolImpl;
import co.rsk.crypto.Keccak256;
import co.rsk.db.RepositoryLocator;
import co.rsk.logfilter.BlocksBloomStore;
import co.rsk.metrics.HashRateCalculator;
import co.rsk.mine.MinerClient;
import co.rsk.mine.MinerServer;
import co.rsk.net.BlockProcessor;
import co.rsk.net.SyncProcessor;
import co.rsk.net.TransactionGateway;
import co.rsk.net.handler.quota.TxQuotaChecker;
import co.rsk.net.simples.SimpleBlockProcessor;
import co.rsk.peg.BridgeSupportFactory;
import co.rsk.rpc.ExecutionBlockRetriever;
import co.rsk.rpc.Web3InformationRetriever;
import co.rsk.rpc.Web3RskImpl;
import co.rsk.rpc.netty.JsonRpcCustomServer;
import co.rsk.rpc.modules.debug.DebugModule;
import co.rsk.rpc.modules.debug.DebugModuleImpl;
import co.rsk.rpc.modules.debug.trace.DebugTracer;
import co.rsk.rpc.modules.debug.trace.RskTracer;
import co.rsk.rpc.modules.debug.trace.TraceProvider;
import co.rsk.rpc.modules.eth.EthModule;
import co.rsk.rpc.modules.eth.EthModuleTransactionBase;
import co.rsk.rpc.modules.eth.EthModuleWalletEnabled;
import co.rsk.rpc.modules.evm.EvmModule;
import co.rsk.rpc.modules.mnr.MnrModule;
import co.rsk.rpc.modules.personal.PersonalModule;
import co.rsk.rpc.modules.personal.PersonalModuleWalletDisabled;
import co.rsk.rpc.modules.personal.PersonalModuleWalletEnabled;
import co.rsk.rpc.modules.rsk.RskModule;
import co.rsk.rpc.modules.rsk.RskModuleImpl;
import co.rsk.rpc.modules.trace.TraceModule;
import co.rsk.rpc.modules.txpool.TxPoolModule;
import co.rsk.rpc.modules.txpool.TxPoolModuleImpl;
import co.rsk.scoring.PeerScoringManager;
import co.rsk.test.World;
import co.rsk.test.builders.AccountBuilder;
import co.rsk.test.builders.BlockBuilder;
import co.rsk.test.builders.TransactionBuilder;
import co.rsk.util.HexUtils;
import co.rsk.util.NodeStopper;
import co.rsk.util.TestContract;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.googlecode.jsonrpc4j.AnnotationsErrorResolver;
import com.googlecode.jsonrpc4j.DefaultErrorResolver;
import com.googlecode.jsonrpc4j.MultipleErrorResolver;
import com.typesafe.config.ConfigValueFactory;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.TestUtils;
import org.ethereum.core.Account;
import org.ethereum.core.Block;
import org.ethereum.core.BlockFactory;
import org.ethereum.core.BlockHeader;
import org.ethereum.core.BlockHeaderBuilder;
import org.ethereum.core.BlockTxSignatureCache;
import org.ethereum.core.Blockchain;
import org.ethereum.core.CallTransaction;
import org.ethereum.core.ImportResult;
import org.ethereum.core.ReceivedTxSignatureCache;
import org.ethereum.core.SignatureCache;
import org.ethereum.core.Transaction;
import org.ethereum.core.TransactionPool;
import org.ethereum.core.TransactionPoolAddResult;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.genesis.BlockTag;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.Keccak256Helper;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.datasource.HashMapDB;
import org.ethereum.db.BlockStore;
import org.ethereum.db.ReceiptStore;
import org.ethereum.db.ReceiptStoreImpl;
import org.ethereum.db.TransactionInfo;
import org.ethereum.facade.Ethereum;
import org.ethereum.listener.GasPriceTracker;
import org.ethereum.net.client.ConfigCapabilities;
import org.ethereum.net.server.ChannelManager;
import org.ethereum.net.server.PeerServer;
import org.ethereum.rpc.Simples.SimpleChannelManager;
import org.ethereum.rpc.Simples.SimpleConfigCapabilities;
import org.ethereum.rpc.Simples.SimpleEthereum;
import org.ethereum.rpc.Simples.SimpleMinerClient;
import org.ethereum.rpc.Simples.SimplePeerServer;
import org.ethereum.rpc.dto.BlockResultDTO;
import org.ethereum.rpc.dto.TransactionReceiptDTO;
import org.ethereum.rpc.dto.TransactionResultDTO;
import org.ethereum.rpc.exception.RskErrorResolver;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.rpc.parameters.BlockHashParam;
import org.ethereum.rpc.parameters.BlockIdentifierParam;
import org.ethereum.rpc.parameters.BlockRefParam;
import org.ethereum.rpc.parameters.CallArgumentsParam;
import org.ethereum.rpc.parameters.HexAddressParam;
import org.ethereum.rpc.parameters.HexDataParam;
import org.ethereum.rpc.parameters.HexDurationParam;
import org.ethereum.rpc.parameters.HexIndexParam;
import org.ethereum.rpc.parameters.HexKeyParam;
import org.ethereum.rpc.parameters.HexNumberParam;
import org.ethereum.rpc.parameters.TxHashParam;
import org.ethereum.util.BuildInfo;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.TransactionFactoryHelper;
import org.ethereum.vm.PrecompiledContracts;
import org.ethereum.vm.program.ProgramResult;
import org.ethereum.vm.program.invoke.ProgramInvokeFactoryImpl;
import org.hamcrest.MatcherAssert;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.ethereum.core.Bloom;
import org.ethereum.core.TransactionReceipt;
import org.ethereum.core.TransactionTypePrefix;

import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Created by Ruben Altman on 09/06/2016.
 */
class Web3ImplTest {
    private static final String BALANCE_10K_HEX = "0x2710"; //10.000
    private static final String CALL_RESPOND = "0x0000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000";
    private static final String NON_EXISTING_KEY_RESPONSE = "0x0000000000000000000000000000000000000000000000000000000000000000";

    private final TestSystemProperties config = new TestSystemProperties();
    private final BlockFactory blockFactory = new BlockFactory(config.getActivationConfig());
    private final SyncProcessor syncProcessor = mock(SyncProcessor.class);

    private Wallet wallet;

    private SignatureCache signatureCache;

    @BeforeEach
    public void setup() {
        signatureCache = new BlockTxSignatureCache(new ReceivedTxSignatureCache());
    }

    @Test
    void web3_clientVersion() {
        Web3 web3 = createWeb3();

        String clientVersion = web3.web3_clientVersion();

        assertTrue(clientVersion.toLowerCase().contains("rsk"), "client version is not including rsk!");
    }

    @Test
    void web3_clientVersion_ShouldIncludeJava8() {
        System.setProperty("java.specification.version", "1.8");

        Web3 web3 = createWeb3();

        String clientVersion = web3.web3_clientVersion();

        assertTrue(clientVersion.contains("Java8"), "Java version is not Java8");
    }

    @Test
    void web3_clientVersion_ShouldIncludeJava17() {
        System.setProperty("java.specification.version", "17");

        Web3 web3 = createWeb3();

        String clientVersion = web3.web3_clientVersion();

        assertTrue(clientVersion.contains("Java17"), "Java version is not Java17");
    }

    @Test
    void net_version() {
        Web3Impl web3 = createWeb3();

        String netVersion = web3.net_version();

        assertEquals(0, netVersion.compareTo(Byte.toString(config.getNetworkConstants().getChainId())), "RSK net version different than expected");
    }

    @Test
    void eth_protocolVersion() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        String netVersion = web3.eth_protocolVersion();

        assertEquals(0, netVersion.compareTo("0x1"), "RSK net version different than one");
    }

    @Test
    void net_peerCount() {
        Web3Impl web3 = createWeb3();

        String peerCount = web3.net_peerCount();

        assertEquals("0x0", peerCount, "Different number of peers than expected");
    }

    @Test
    void web3_sha3() throws Exception {

        String toHashInHex = "0x696e7465726e6574"; // 'internet' in hexa

        Web3 web3 = createWeb3();

        String resultFromHex = web3.web3_sha3(toHashInHex);

        // Function must apply the Keccak-256 algorithm
        // Result taken from https://emn178.github.io/online-tools/keccak_256.html
        assertEquals("0x2949b355406e040cb594c48726db3cf34bd8f963605e2c39a6b0b862e46825a5", resultFromHex, "hash does not match");

    }

    @Test
    void web3_sha3_expect_exception() {
        Web3 web3 = createWeb3();

        Assertions.assertThrows(RskJsonRpcRequestException.class, () -> web3.web3_sha3("internet"));
    }

    @Test
    void eth_syncing_returnFalseWhenNotSyncing() {
        World world = new World();
        SimpleBlockProcessor nodeProcessor = new SimpleBlockProcessor();
        nodeProcessor.lastKnownBlockNumber = 0;
        Web3Impl web3 = createWeb3(world, nodeProcessor, null);

        Object result = web3.eth_syncing();

        assertFalse((boolean) result, "Node is not syncing, must return false");
    }

    @Test
    void eth_syncing_returnSyncingResultWhenSyncing() {
        World world = new World();
        SimpleBlockProcessor nodeProcessor = new SimpleBlockProcessor();
        Web3Impl web3 = createWeb3(world, nodeProcessor, null);

        doReturn(true).when(syncProcessor).isSyncing();
        doReturn(5L).when(syncProcessor).getHighestBlockNumber();

        Object result = web3.eth_syncing();

        assertInstanceOf(SyncingResult.class, result, "Node is syncing, must return sync manager");
        assertEquals(0, ((SyncingResult) result).getHighestBlock().compareTo("0x5"), "Highest block is 5");
        assertEquals(0, ((SyncingResult) result).getCurrentBlock().compareTo("0x0"), "Simple blockchain starts from genesis block");
    }

    @Test
    void getBalanceWithAccount() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();

        Web3Impl web3 = createWeb3(world);

        assertEquals(BALANCE_10K_HEX, web3.eth_getBalance(new HexAddressParam(ByteUtil.toHexString(acc1.getAddress().getBytes()))));
    }

    @Test
    void getBalanceWithAccountAndLatestBlock() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();

        Web3Impl web3 = createWeb3(world);

        assertEquals(BALANCE_10K_HEX, web3.eth_getBalance(
                new HexAddressParam(ByteUtil.toHexString(acc1.getAddress().getBytes())),
                new BlockRefParam("latest")));
    }

    @Test
    void getBalanceWithAccountAndGenesisBlock() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();

        Web3Impl web3 = createWeb3(world);

        String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        assertEquals(BALANCE_10K_HEX, web3.eth_getBalance(new HexAddressParam(accountAddress), new BlockRefParam("0x0")));
    }

    @Test
    void getBalanceWithAccountAndBlock() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();
        createChainWithOneBlock(world);

        Web3Impl web3 = createWeb3(world);

        String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        assertEquals(BALANCE_10K_HEX, web3.eth_getBalance(new HexAddressParam(accountAddress), new BlockRefParam("0x1")));
    }

    @Test
        //[ "0x<address>", { "blockNumber": "0x0" } -> return balance at given address in genesis block
    void getBalanceWithAccountAndBlockNumber() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockNumber(BALANCE_10K_HEX, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "invalidInput": "0x0" } -> throw RskJsonRpcRequestException
    void getBalanceWithAccountAndInvalidInputThrowsException() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertInvalidInput(blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return balance at given address in genesis block
    void getBalanceWithAccountAndBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockHash(BALANCE_10K_HEX, chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void getBalanceWithAccountAndNonExistentBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonExistentBlockHash(blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": true } -> raise block-not-found error
    void getBalanceWithAccountAndNonExistentBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenCanonical(blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }


    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": false } -> raise block-not-found error
    void getBalanceWithAccountAndNonExistentBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenIsNotCanonical(blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void getBalanceWithAccountAndNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenCanonical(chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }


    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": true } -> return balance at given address in genesis block
    void getBalanceWithAccountAndCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenCanonical(BALANCE_10K_HEX, chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": false } -> return balance at given address in genesis block
    void getBalanceWithAccountAndCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenNotCanonical(BALANCE_10K_HEX, chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": false } -> return balance at given address in specified block
    void getBalanceWithAccountAndNonCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenNotCanonical(BALANCE_10K_HEX, chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>" } -> return balance at given address in specified bloc
    void getBalanceWithAccountAndNonCanonicalBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHash(BALANCE_10K_HEX, chain.block, blockRef -> chain.web3.eth_getBalance(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
    void getBalanceWithAccountAndBlockWithTransaction() {
        World world = new World();
        BlockChainImpl blockChain = world.getBlockChain();
        TransactionPool transactionPool = world.getTransactionPool();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000000)).build();
        Account acc2 = new AccountBuilder(world).name("acc2").build();
        Block genesis = world.getBlockByName("g00");

        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(10000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        assertEquals(ImportResult.IMPORTED_BEST, blockChain.tryToConnect(block1));

        Web3Impl web3 = createWeb3(world, transactionPool, null);

        String accountAddress = ByteUtil.toHexString(acc2.getAddress().getBytes());
        String balanceString = BALANCE_10K_HEX;

        assertEquals("0x0", web3.eth_getBalance(new HexAddressParam(accountAddress), new BlockRefParam("0x0")));
        assertEquals(balanceString, web3.eth_getBalance(new HexAddressParam(accountAddress), new BlockRefParam("0x1")));
        assertEquals(balanceString, web3.eth_getBalance(new HexAddressParam(accountAddress), new BlockRefParam("pending")));
    }

    @Test
        //[ "0x<address>", { "blockNumber": "0x0" } -> return storage at given address in genesis block
    void getStorageAtAccountAndBlockNumber() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockNumber(NON_EXISTING_KEY_RESPONSE, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return storage at given address in genesis block
    void getStorageAtAccountAndBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockHash(NON_EXISTING_KEY_RESPONSE, chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>",  "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" -> return storage at given address in genesis block
    void getStorageAtAccountAndBlockHashWithSingleIdentifier() {
        //given
        final ChainParams chain = chainWithAccount10kBalance(false);
        // when
        String result = chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam("0x" + chain.block.getPrintableHash()));
        // then
        assertEquals(NON_EXISTING_KEY_RESPONSE, result);
    }

    @Test
        //[ "0x<address>",  "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" -> return storage at given address in genesis block
    void getStorageAtAccountAndBlockHashWithSingleIdentifier_whenItsAInvalidHash() {
        //given
        String invalidBlockIdentifier = "0x00011231234123";
        final ChainParams chain = chainWithAccount10kBalance(false);
        //when-then
        Exception ex = assertThrows(RskJsonRpcRequestException.class, () -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(invalidBlockIdentifier)));
        assertEquals("Block " + invalidBlockIdentifier + " not found", ex.getMessage());
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void getStorageAtAccountAndNonExistentBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonExistentBlockHash(blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }


    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": true } -> raise block-not-found error
    void getStorageAtAccountAndNonExistentBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenCanonical(blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": false } -> raise block-not-found error
    void getStorageAtAccountAndNonExistentBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenIsNotCanonical(blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void getStorageAtAccountAndNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenCanonical(chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": true } -> return storage at given address in genesis block
    void getStorageAtAccountAndCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenCanonical(NON_EXISTING_KEY_RESPONSE, chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": false } -> return storage at given address in genesis block
    void getStorageAtAccountAndCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenNotCanonical(NON_EXISTING_KEY_RESPONSE, chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": false } -> return storage at given address in specified block
    void getStorageAtAccountAndNonCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenNotCanonical(NON_EXISTING_KEY_RESPONSE, chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>" } -> return storage at given address in specified bloc
    void getStorageAtAccountAndNonCanonicalBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHash(NON_EXISTING_KEY_RESPONSE, chain.block, blockRef -> chain.web3.eth_getStorageAt(
                new HexAddressParam(chain.accountAddress),
                new HexNumberParam("0x0"),
                new BlockRefParam(blockRef)));

    }

    @Test
        //[ "0x<address>", { "blockNumber": "0x0" } -> return code at given address in genesis block
    void getCodeAtAccountAndBlockNumber() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertByBlockNumber("0x010203", blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return code at given address in genesis block
    void getCodeAtAccountAndBlockHash() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertByBlockHash("0x010203", chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void getCodeAtAccountAndNonExistentBlockHash() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertNonExistentBlockHash(blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": true } -> raise block-not-found error
    void getCodeAtAccountAndNonExistentBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertNonBlockHashWhenCanonical(blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": false } -> raise block-not-found error
    void getCodeAtAccountAndNonExistentBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertNonBlockHashWhenIsNotCanonical(blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void getCodeAtAccountAndNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithAContractCode(true);
        assertNonCanonicalBlockHashWhenCanonical(chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": true } -> return code at given address in genesis block
    void getCodeAtAccountAndCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertCanonicalBlockHashWhenCanonical("0x010203", chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": false } -> return code at given address in genesis block
    void getCodeAtAccountAndCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithAContractCode(false);
        assertCanonicalBlockHashWhenNotCanonical("0x010203", chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": false } -> return code at given address in specified block
    void getCodeAtAccountAndNonCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithAContractCode(true);
        assertNonCanonicalBlockHashWhenNotCanonical("0x010203", chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>" } -> return code at given address in specified bloc
    void getCodeAtAccountAndNonCanonicalBlockHash() {
        final ChainParams chain = createChainWithAContractCode(true);
        assertNonCanonicalBlockHash("0x010203", chain.block, blockRef -> chain.web3.eth_getCode(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"%s\"",
            "{\"blockHash\": \"%s\"}",
            "{\"blockHash\": \"%s\", \"requireCanonical\": \"false\"}"
    })
    void getCodeOverJsonRpc_byBlockHash_returnsCodeAtThatBlock(String blockParamFormat) throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String blockParam = String.format(blockParamFormat, chain.block.getHashJsonString());
        String params = String.format("[\"0x%s\", %s]", chain.accountAddress, blockParam);

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertEquals("0x010203", response.path("result").asText(), response.toString());
    }

    @Test
    void getCodeOverJsonRpc_byBareBlockHashForAccountWithoutCode_returnsEmptyBytes() throws IOException {
        final ChainParams chain = createChainWithATransaction(false);
        String params = String.format("[\"0x%s\", \"%s\"]", chain.accountAddress, chain.block.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertEquals("0x", response.path("result").asText(), response.toString());
    }

    @Test
    void getBalanceOverJsonRpc_byUnknownHashShapedLikeABlockNumber_returnsError() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String unknownHash = String.format("0x%064x", chain.block.getNumber());
        String params = String.format("[\"0x%s\", \"%s\"]", chain.accountAddress, unknownHash);

        JsonNode response = overJsonRpc(chain.web3, "eth_getBalance", params);

        assertEquals(-32600, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void getCodeOverJsonRpc_byUnknownHashShapedLikeABlockNumber_returnsError() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String unknownHash = String.format("0x%064x", chain.block.getNumber());
        String params = String.format("[\"0x%s\", \"%s\"]", chain.accountAddress, unknownHash);

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertEquals(-32600, response.path("error").path("code").asInt(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void getCodeOverJsonRpc_byBlockHashWithBooleanRequireCanonical_returnsCode(boolean requireCanonical) throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockHash\": \"%s\", \"requireCanonical\": %s}]",
                chain.accountAddress, chain.block.getHashJsonString(), requireCanonical);

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertEquals("0x010203", response.path("result").asText(), response.toString());
    }

    @Test
    void getCodeOverJsonRpc_byBlockHashWithNullRequireCanonical_returnsInvalidParams() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockHash\": \"%s\", \"requireCanonical\": null}]",
                chain.accountAddress, chain.block.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertInvalidType(response, "requireCanonical");
    }

    @Test
    void getCodeOverJsonRpc_byBlockNumberObjectWithJsonNumber_returnsInvalidParams() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockNumber\": %d}]", chain.accountAddress, chain.block.getNumber());

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertInvalidType(response, "blockNumber");
    }

    @Test
    void getCodeOverJsonRpc_byBlockNumberObjectWithJsonBoolean_returnsInvalidParams() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockNumber\": true}]", chain.accountAddress);

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertInvalidType(response, "blockNumber");
    }

    @Test
    void getCodeOverJsonRpc_byBlockHashObjectWithNonStringUnknownKey_returnsInvalidParams() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockHash\": \"%s\", \"foo\": 1}]",
                chain.accountAddress, chain.block.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertInvalidType(response, "foo");
    }

    @Test
    void getCodeOverJsonRpc_byBlockHashObjectWithLongUnknownKey_echoesATrimmedKey() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", {\"blockHash\": \"%s\", \"%s\": 1}]",
                chain.accountAddress, chain.block.getHashJsonString(), "k".repeat(100_000));

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertInvalidType(response, "k".repeat(66) + "...");
    }

    private static void assertInvalidType(JsonNode response, String key) {
        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
        assertEquals("Invalid input: " + key + " has an invalid type",
                response.path("error").path("message").asText(), response.toString());
    }

    @Test
    void callOverJsonRpc_byBlockHashObject_returnsCallResult() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, {\"blockHash\": \"%s\"}]", callArgsJson(chain.argsForCall), chain.block.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_call", params);

        assertEquals(CALL_RESPOND, response.path("result").asText(), response.toString());
    }

    @Test
    void callOverJsonRpc_byBareBlockHash_returnsCallResult() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, \"%s\"]", callArgsJson(chain.argsForCall), chain.block.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_call", params);

        assertEquals(CALL_RESPOND, response.path("result").asText(), response.toString());
    }

    @Test
    void callOverJsonRpc_byUnknownHashShapedLikeABlockNumber_returnsSameErrorAsBlockHashObject() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String args = callArgsJson(chain.argsForCall);
        String unknownHash = String.format("0x%064x", chain.block.getNumber());
        int objectErrorCode = overJsonRpc(chain.web3, "eth_call",
                String.format("[%s, {\"blockHash\": \"%s\"}]", args, unknownHash)).path("error").path("code").asInt();

        JsonNode response = overJsonRpc(chain.web3, "eth_call", String.format("[%s, \"%s\"]", args, unknownHash));

        assertEquals(-32600, objectErrorCode);
        assertEquals(objectErrorCode, response.path("error").path("code").asInt(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"eth_call", "eth_estimateGas"})
    void executionOverJsonRpc_byBlockNumberTooLargeForALong_returnsInvalidParams(String method) throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, \"0x%s\"]", callArgsJson(chain.argsForCall), "f".repeat(20));

        JsonNode response = overJsonRpc(chain.web3, method, params);

        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
    }

    // Genesis predates the contract, so an empty call there is a plain transfer: 21000 gas (0x5208, Yellow Paper G_transaction).
    private static final String PLAIN_TRANSFER_GAS = "0x5208";
    // At the latest block the contract exists and reverts on empty calldata.
    private static final int EXECUTION_REVERTED_CODE = -32015;

    @Test
    void estimateGasOverJsonRpc_byBlockNumber_executesAtThatBlock() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, \"0x0\"]", emptyCallArgsJson(chain.argsForCall));

        JsonNode response = overJsonRpc(chain.web3, "eth_estimateGas", params);

        assertEquals(PLAIN_TRANSFER_GAS, response.path("result").asText(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"[%s]", "[%s, null]"})
    void estimateGasOverJsonRpc_withoutBlock_executesAtLatest(String paramsTemplate) throws IOException {
        final ChainParams chain = createChainWithACall(false);

        JsonNode response = overJsonRpc(chain.web3, "eth_estimateGas", String.format(paramsTemplate, emptyCallArgsJson(chain.argsForCall)));

        assertEquals(EXECUTION_REVERTED_CODE, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void estimateGasOverJsonRpc_byBareBlockHash_executesAtThatBlock() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, \"%s\"]", emptyCallArgsJson(chain.argsForCall), chain.block.getParentHash().toJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_estimateGas", params);

        assertEquals(PLAIN_TRANSFER_GAS, response.path("result").asText(), response.toString());
    }

    @Test
    void estimateGasOverJsonRpc_byBlockHashObject_executesAtThatBlock() throws IOException {
        final ChainParams chain = createChainWithACall(false);
        String params = String.format("[%s, {\"blockHash\": \"%s\"}]", emptyCallArgsJson(chain.argsForCall), chain.block.getParentHash().toJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_estimateGas", params);

        assertEquals(PLAIN_TRANSFER_GAS, response.path("result").asText(), response.toString());
    }

    @Test
    void getBalanceOverJsonRpc_byNonExistentBlockNumber_returnsError() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", \"0x64\"]", chain.accountAddress);

        JsonNode response = overJsonRpc(chain.web3, "eth_getBalance", params);

        assertEquals(-32600, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void getCodeOverJsonRpc_byNonExistentBlockNumber_returnsError() throws IOException {
        final ChainParams chain = createChainWithAContractCode(false);
        String params = String.format("[\"0x%s\", \"0x64\"]", chain.accountAddress);

        JsonNode response = overJsonRpc(chain.web3, "eth_getCode", params);

        assertEquals(-32600, response.path("error").path("code").asInt(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"%s\"", "{\"blockHash\": \"%s\"}", "{\"blockHash\": \"%s\", \"requireCanonical\": false}"})
    void getBalanceOverJsonRpc_byNonCanonicalBlockHash_returnsStateOfThatBlock(String blockRefTemplate) throws IOException {
        final NonCanonicalTransfer chain = createNonCanonicalTransfer();
        String recipient = HexUtils.toJsonHex(chain.recipient.getBytes());
        String canonicalAtSameHeight = overJsonRpc(chain.web3, "eth_getBalance",
                String.format("[\"%s\", \"0x1\"]", recipient)).path("result").asText();
        String blockRef = String.format(blockRefTemplate, chain.nonCanonicalBlock.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_getBalance", String.format("[\"%s\", %s]", recipient, blockRef));

        assertEquals("0x0", canonicalAtSameHeight);
        assertEquals(HexUtils.toQuantityJsonHex(NON_CANONICAL_TRANSFER_VALUE), response.path("result").asText(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"true", "\"true\""})
    void getBalanceOverJsonRpc_byNonCanonicalBlockHashRequiringCanonical_returnsError(String requireCanonical) throws IOException {
        final NonCanonicalTransfer chain = createNonCanonicalTransfer();
        String params = String.format("[\"%s\", {\"blockHash\": \"%s\", \"requireCanonical\": %s}]",
                HexUtils.toJsonHex(chain.recipient.getBytes()), chain.nonCanonicalBlock.getHashJsonString(), requireCanonical);

        JsonNode response = overJsonRpc(chain.web3, "eth_getBalance", params);

        assertEquals(-32600, response.path("error").path("code").asInt(), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"blockNumber\": \"%s\"}", "{\"blockNumber\": \"%s\", \"requireCanonical\": true}"})
    void getBalanceOverJsonRpc_byBlockNumberHoldingABlockHash_returnsInvalidParams(String blockRefTemplate) throws IOException {
        final NonCanonicalTransfer chain = createNonCanonicalTransfer();
        String blockRef = String.format(blockRefTemplate, chain.nonCanonicalBlock.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_getBalance",
                String.format("[\"%s\", %s]", HexUtils.toJsonHex(chain.recipient.getBytes()), blockRef));

        assertEquals(-32602, response.path("error").path("code").asInt(), response.toString());
    }

    // Init code that returns the recipient's balance: PUSH20 recipient, BALANCE, MSTORE at 0, RETURN 32 bytes.
    private static String returnBalanceOfCallJson(RskAddress account) {
        return String.format("{\"data\": \"0x73%s3160005260206000f3\"}", account.toHexString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"%s\"", "{\"blockHash\": \"%s\"}"})
    void callOverJsonRpc_byNonCanonicalBlockHash_executesAtThatBlock(String blockRefTemplate) throws IOException {
        final NonCanonicalTransfer chain = createNonCanonicalTransfer();
        String call = returnBalanceOfCallJson(chain.recipient);
        String canonicalAtSameHeight = overJsonRpc(chain.web3, "eth_call",
                String.format("[%s, \"0x1\"]", call)).path("result").asText();
        String blockRef = String.format(blockRefTemplate, chain.nonCanonicalBlock.getHashJsonString());

        JsonNode response = overJsonRpc(chain.web3, "eth_call", String.format("[%s, %s]", call, blockRef));

        assertEquals(String.format("0x%064x", 0), canonicalAtSameHeight);
        assertEquals(String.format("0x%064x", NON_CANONICAL_TRANSFER_VALUE), response.path("result").asText(), response.toString());
    }

    @Test
        //[ {argsForCall}, { "blockNumber": "0x0" } -> return contract call respond at given args for call in genesis block
    void callByBlockNumber() {
        final ChainParams chain = createChainWithACall(false);
        assertByBlockNumberRefParam(CALL_RESPOND, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return  contract call respond at given address in genesis block
    void callByBlockHash() {
        final ChainParams chain = createChainWithACall(false);
        assertByBlockHashByBlockRefParam(CALL_RESPOND, chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void callByNonExistentBlockHash() {
        final ChainParams chain = createChainWithACall(false);
        assertNonExistentBlockHashRefParam(blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": true } -> raise block-not-found error
    void callByNonExistentBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithACall(false);
        assertNonBlockHashByBlockRefWhenCanonical(blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": false } -> raise block-not-found error
    void callByNonExistentBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithACall(false);
        assertNonBlockHashByBlockRefParamWhenIsNotCanonical(blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        // [ {argsForCall} { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void callByNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithACall(true);
        assertNonCanonicalBlockHashByBlockRefParamWhenCanonical(chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": true } -> return  contract call respond at given address in genesis block
    void callByCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithACall(false);
        assertCanonicalBlockHashByBlockRefParamWhenCanonical(CALL_RESPOND, chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ {argsForCall}, { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": false } -> return  contract call respond at given address in genesis block
    void callByCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithACall(false);
        assertCanonicalBlockHashByBlockRefParamWhenNotCanonical(CALL_RESPOND, chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        // [ {argsForCall}, { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": false } -> return  contract call respond at given address in specified block
    void callByNonCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = createChainWithACall(true);
        assertNonCanonicalBlockHashByBlockRefParamWhenNotCanonical(CALL_RESPOND, chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        // [ {argsForCall}, { "blockHash": "0x<non-canonical-block-hash>" } -> return  contract call respond at given address in specified bloc
    void callByNonCanonicalBlockHash() {
        final ChainParams chain = createChainWithACall(true);
        assertNonCanonicalBlockHashByBlockRefParam(CALL_RESPOND, chain.block, blockRef -> chain.web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(chain.argsForCall), blockRef));
    }

    @Test
        //[ "0x<address>", { "blockNumber": "0x0" } -> return code at given address in genesis block
    void invokeByBlockNumber() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockNumber("0x1", blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "invalidInput": "0x0" } -> throw RskJsonRpcRequestException
    void invokeByInvalidInputThrowsException() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertInvalidInput(blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return data at given address in genesis block
    void invokeByBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertByBlockHash(chain.block.getHashJsonString(), chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void invokeByNonExistentBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonExistentBlockHash(blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": true } -> raise block-not-found error
    void invokeByNonExistentBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenCanonical(blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>", "requireCanonical": false } -> raise block-not-found error
    void invokeByNonExistentBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonBlockHashWhenIsNotCanonical(blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void invokeByNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenCanonical(chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": true } -> return data at given address in genesis block
    void invokeCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenCanonical(chain.block.getHashJsonString(), chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3", "requireCanonical": false } -> return data at given address in genesis block
    void invokeByCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertCanonicalBlockHashWhenNotCanonical(chain.block.getHashJsonString(), chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": false } -> return data at given address in specified block
    void invokeByNonCanonicalBlockHashWhenCanonicalIsNotRequired() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHashWhenNotCanonical(chain.block.getHashJsonString(), chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>" } -> return data at given address in specified block
    void invokeByNonCanonicalBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(true);
        assertNonCanonicalBlockHash(chain.block.getHashJsonString(), chain.block, blockRef -> chain.web3.invokeByBlockRef(blockRef, b -> b));
    }

    @Test
    void eth_mining() {
        Ethereum ethMock = Web3Mocks.getMockEthereum();
        Blockchain blockchain = Web3Mocks.getMockBlockchain();
        BlockStore blockStore = Web3Mocks.getMockBlockStore();
        RskSystemProperties mockProperties = Web3Mocks.getMockProperties();
        MinerClient minerClient = new SimpleMinerClient();
        PersonalModule personalModule = new PersonalModuleWalletDisabled();
        TxPoolModule txPoolModule = new TxPoolModuleImpl(Web3Mocks.getMockTransactionPool(), signatureCache);
        DebugTracer debugTracer = new RskTracer(null, null, null, null);
        TraceProvider traceProvider = new TraceProvider(List.of(debugTracer));
        DebugModule debugModule = new DebugModuleImpl(traceProvider, Web3Mocks.getMockMessageHandler(), null);
        Web3 web3 = new Web3Impl(
                ethMock,
                blockchain,
                blockStore,
                null,
                mockProperties,
                minerClient,
                null,
                personalModule,
                null,
                null,
                txPoolModule,
                null,
                debugModule,
                null, null,
                Web3Mocks.getMockChannelManager(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                mock(Web3InformationRetriever.class),
                null,
                signatureCache);

        assertFalse(web3.eth_mining(), "Node is not mining");
        try {
            minerClient.start();

            assertTrue(web3.eth_mining(), "Node is mining");
        } finally {
            minerClient.stop();
        }

        assertFalse(web3.eth_mining(), "Node is not mining");
    }

    @Test
    void getGasPrice() {
        Web3Impl web3 = createWeb3();
        web3.setEth(new SimpleEthereum());
        String expectedValue = ByteUtil.toHexString(new BigInteger("20000000000").toByteArray());
        expectedValue = "0x" + (expectedValue.startsWith("0") ? expectedValue.substring(1) : expectedValue);
        assertEquals(expectedValue, web3.eth_gasPrice());
    }

    @Test
    void getUnknownTransactionReceipt() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);
        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder().name("acc1").build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();

        String hashString = tx.getHash().toHexString();

        Assertions.assertNull(web3.eth_getTransactionReceipt(new TxHashParam(hashString)));
        Assertions.assertNull(web3.rsk_getRawTransactionReceiptByHash(hashString));
    }

    @Test
    void getTransactionReceipt() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);
        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = createCanonicalBlock(world, txs);

        String hashString = tx.getHash().toHexString();

        TransactionReceiptDTO tr = web3.eth_getTransactionReceipt(new TxHashParam(hashString));

        assertNotNull(tr);
        assertEquals("0x" + hashString, tr.getTransactionHash());
        String trxFrom = HexUtils.toJsonHex(tx.getSender().getBytes());
        assertEquals(trxFrom, tr.getFrom());
        String trxTo = HexUtils.toJsonHex(tx.getReceiveAddress().getBytes());
        assertEquals(trxTo, tr.getTo());

        String blockHashString = "0x" + block1.getHash();
        assertEquals(blockHashString, tr.getBlockHash());

        String blockNumberAsHex = "0x" + Long.toHexString(block1.getNumber());
        assertEquals(blockNumberAsHex, tr.getBlockNumber());

        String effectiveGasPrice = "0x" + tx.getGasPrice().asBigInteger();
        assertEquals(effectiveGasPrice, tr.getEffectiveGasPrice());

        String rawTransactionReceipt = web3.rsk_getRawTransactionReceiptByHash(hashString);
        String expectedRawTxReceipt = "0xf9010c01825208b9010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000c082520801";
        assertEquals(expectedRawTxReceipt, rawTransactionReceipt);

        String[] transactionReceiptNodes = web3.rsk_getTransactionReceiptNodesByHash(blockHashString, hashString);
        ArrayList<String> expectedRawTxReceiptNodes = new ArrayList<>();
        expectedRawTxReceiptNodes.add("0x70078048ee76b19fc451dba9dbee8b3e73084f79ea540d3940b3b36b128e8024e9302500010f");
        assertEquals(1, transactionReceiptNodes.length);
        assertEquals(expectedRawTxReceiptNodes.get(0), transactionReceiptNodes[0]);
    }

    @Test
    void getTransactionReceiptNotInMainBlockchain() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);
        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).difficulty(3L).transactions(txs).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));
        Block block1b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis)
                .difficulty(block1.getDifficulty().asBigInteger().longValue() - 1).build();
        Block block2b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(2).parent(block1b).build();
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2b));

        String hashString = tx.getHash().toHexString();

        TransactionReceiptDTO tr = web3.eth_getTransactionReceipt(new TxHashParam(hashString));

        Assertions.assertNull(tr);
    }

    @Test
    void getTransactionByHash() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);

        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = createCanonicalBlock(world, txs);

        String hashString = tx.getHash().toHexString();
        TxHashParam txHashParam = new TxHashParam(hashString);
        TransactionResultDTO tr = web3.eth_getTransactionByHash(txHashParam);

        assertNotNull(tr);
        assertEquals("0x" + hashString, tr.getHash());

        String blockHashString = "0x" + block1.getHash();
        assertEquals(blockHashString, tr.getBlockHash());

        assertEquals("0x", tr.getInput());
        assertEquals("0x" + ByteUtil.toHexString(tx.getReceiveAddress().getBytes()), tr.getTo());

        // Check the v value used to encode the transaction
        // NOT the v value used in signature
        // the encoded value includes chain id
        Assertions.assertArrayEquals(new byte[]{tx.getEncodedV()}, HexUtils.stringHexToByteArray(tr.getV()));
        MatcherAssert.assertThat(HexUtils.stringHexToBigInteger(tr.getS()), is(tx.getSignature().getS()));
        MatcherAssert.assertThat(HexUtils.stringHexToBigInteger(tr.getR()), is(tx.getSignature().getR()));
    }

    @Test
    void getPendingTransactionByHash() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);

        BlockChainImpl blockChain = world.getBlockChain();
        BlockStore blockStore = world.getBlockStore();
        TransactionExecutorFactory transactionExecutorFactory = buildTransactionExecutorFactory(blockStore, world.getBlockTxSignatureCache());
        TransactionPool transactionPool = new TransactionPoolImpl(config, world.getRepositoryLocator(), blockStore, blockFactory, null, transactionExecutorFactory, world.getReceivedTxSignatureCache(), 10, 100, Mockito.mock(TxQuotaChecker.class), Mockito.mock(GasPriceTracker.class));
        transactionPool.processBest(blockChain.getBestBlock());
        Web3Impl web3 = createWeb3(world, transactionPool, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        transactionPool.addTransaction(tx);

        String hashString = tx.getHash().toHexString();
        TxHashParam txHashParam = new TxHashParam(hashString);
        TransactionResultDTO tr = web3.eth_getTransactionByHash(txHashParam);

        assertNotNull(tr);

        assertEquals("0x" + hashString, tr.getHash());
        assertEquals("0x0", tr.getNonce());
        assertNull(tr.getBlockHash());
        assertNull(tr.getTransactionIndex());
        assertEquals("0x", tr.getInput());
        assertEquals("0x" + ByteUtil.toHexString(tx.getReceiveAddress().getBytes()), tr.getTo());
    }

    @Test
    void getTransactionByHashNotInMainBlockchain() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);

        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(10).parent(genesis).transactions(txs).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));
        Block block1b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(block1.getDifficulty().asBigInteger().longValue() - 1).parent(genesis).build();
        Block block2b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(block1.getDifficulty().asBigInteger().longValue() + 1).parent(block1b).build();
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2b));

        String hashString = tx.getHash().toHexString();
        TxHashParam txHashParam = new TxHashParam(hashString);
        TransactionResultDTO tr = web3.eth_getTransactionByHash(txHashParam);

        Assertions.assertNull(tr);
    }

    @Test
    void getTransactionByBlockHashAndIndex() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = createCanonicalBlock(world, txs);

        String hashString = tx.getHash().toHexString();
        String blockHashString = block1.getHash().toHexString();
        BlockHashParam blockHashParam = new BlockHashParam(blockHashString);
        HexIndexParam hexIndexParam = new HexIndexParam("0x0");
        TransactionResultDTO tr = web3.eth_getTransactionByBlockHashAndIndex(blockHashParam, hexIndexParam);

        assertNotNull(tr);
        assertEquals("0x" + hashString, tr.getHash());

        assertEquals("0x" + blockHashString, tr.getBlockHash());
    }

    @Test
    void getUnknownTransactionByBlockHashAndIndex() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String blockHashString = block1.getHash().toString();
        BlockHashParam blockHashParam = new BlockHashParam(blockHashString);
        HexIndexParam hexIndexParam = new HexIndexParam("0x0");
        TransactionResultDTO tr = web3.eth_getTransactionByBlockHashAndIndex(blockHashParam, hexIndexParam);

        Assertions.assertNull(tr);
    }

    @Test
    void getTransactionByBlockNumberAndIndex() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = createCanonicalBlock(world, txs);

        String hashString = tx.getHash().toHexString();
        String blockHashString = block1.getHash().toHexString();

        TransactionResultDTO tr = web3.eth_getTransactionByBlockNumberAndIndex(new BlockIdentifierParam("0x01"), new HexIndexParam("0x0"));

        assertNotNull(tr);
        assertEquals("0x" + hashString, tr.getHash());

        assertEquals("0x" + blockHashString, tr.getBlockHash());
    }

    @Test
    void getUnknownTransactionByBlockNumberAndIndex() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        TransactionResultDTO tr = web3.eth_getTransactionByBlockNumberAndIndex(new BlockIdentifierParam("0x1"), new HexIndexParam("0x0"));

        Assertions.assertNull(tr);
    }

    @Test
    void getTransactionCount() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        createCanonicalBlock(world, txs);

        String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        String count = web3.eth_getTransactionCount(new HexAddressParam(accountAddress), new BlockRefParam("0x1"));

        assertNotNull(count);
        assertEquals("0x1", count);

        count = web3.eth_getTransactionCount(new HexAddressParam(accountAddress), new BlockRefParam("0x0"));

        assertNotNull(count);
        assertEquals("0x0", count);
    }

    @Test
        //[ "0x<address>", { "blockNumber": "0x0" } -> return tx count at given address in genesis block
    void getTransactionCountByBlockNumber() {
        final ChainParams chain = createChainWithATransaction(false);
        assertByBlockNumber("0x1", blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "invalidInput": "0x0" } -> throw RskJsonRpcRequestException
    void getTransactionCountAndInvalidInputThrowsException() {
        final ChainParams chain = createChainWithATransaction(false);
        assertInvalidInput(blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0xd4e56740f876aef8c010b86a40d5f56745a118d0906a34e69aec8c0db1cb8fa3" } -> return tx count at given address in genesis block
    void getTransactionCountByBlockHash() {
        final ChainParams chain = createChainWithATransaction(false);
        assertByBlockHash("0x1", chain.block, blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        //[ "0x<address>", { "blockHash": "0x<non-existent-block-hash>" } -> raise block-not-found error
    void getTransactionCountByNonExistentBlockHash() {
        final ChainParams chain = chainWithAccount10kBalance(false);
        assertNonExistentBlockHash(blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>", "requireCanonical": true } -> raise block-not-canonical error
    void getTransactionCountByNonCanonicalBlockHashWhenCanonicalIsRequired() {
        final ChainParams chain = createChainWithATransaction(true);
        assertNonCanonicalBlockHashWhenCanonical(chain.block, blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
        // [ "0x<address>", { "blockHash": "0x<non-canonical-block-hash>" } -> return tx count at given address in specified bloc
    void getTransactionCountByNonCanonicalBlockHash() {
        final ChainParams chain = createChainWithATransaction(true);
        assertNonCanonicalBlockHash("0x1", chain.block, blockRef -> chain.web3.eth_getTransactionCount(new HexAddressParam(chain.accountAddress), new BlockRefParam(blockRef)));
    }

    @Test
    void pendingTransactionsNoTxShouldReturnEmptyList() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        TransactionResultDTO[] tr = web3.eth_pendingTransactions();

        List<TransactionResultDTO> trList = Arrays.asList(tr);

        assertNotNull(trList);
        assertEquals(0, trList.size());
    }

    @Test
    void pendingTransactionsReturnsFilteredList() {
        EthModule ethModuleMock = mock(EthModule.class);

        Web3Impl web3 = createWeb3WithMocks(ethModuleMock);

        Transaction mockTransaction1 = mockTransactionFrom("0x63a15ed8c3b83efc744f2e0a7824a00846c21860");
        Transaction mockTransaction2 = mockTransactionFrom("0xa3a15ed8c3b83efc744f2e0a7824a00846c21860");
        Transaction mockTransaction3 = mockTransactionFrom("0xb3a15ed8c3b83efc744f2e0a7824a00846c21860");
        List<Transaction> allTransactions = Arrays.asList(mockTransaction1, mockTransaction2, mockTransaction3);

        when(ethModuleMock.ethPendingTransactions()).thenReturn(allTransactions);

        TransactionResultDTO[] result = web3.eth_pendingTransactions();

        assertEquals(3, result.length, "Expected all transactions");
    }

    @Test
    void pendingTransactionsReturnsCorrectTransaction() {
        EthModule ethModuleMock = mock(EthModule.class);

        Web3Impl web3 = createWeb3WithMocks(ethModuleMock);

        Transaction mockTransaction1 = mockTransactionFrom("0x63a15ed8c3b83efc744f2e0a7824a00846c21860");
        List<Transaction> allTransactions = List.of(mockTransaction1);

        when(ethModuleMock.ethPendingTransactions()).thenReturn(allTransactions);

        TransactionResultDTO[] result = web3.eth_pendingTransactions();

        assertEquals(1, result.length, "Expected only one transaction");
        assertEquals("0x63a15ed8c3b83efc744f2e0a7824a00846c21860", result[0].getFrom());
    }

    private Transaction mockTransactionFrom(String senderAddress) {
        Transaction transaction = mock(Transaction.class);
        RskAddress address = new RskAddress(senderAddress);
        when(transaction.getSender(any(SignatureCache.class))).thenReturn(address);

        byte[] mockHashBytes = new byte[32];
        Arrays.fill(mockHashBytes, (byte) 1);
        Keccak256 mockHash = new Keccak256(mockHashBytes);
        when(transaction.getHash()).thenReturn(mockHash);
        when(transaction.getReceiveAddress()).thenReturn(address);
        when(transaction.getNonce()).thenReturn(BigInteger.ZERO.toByteArray());
        when(transaction.getGasLimit()).thenReturn(BigInteger.valueOf(21000).toByteArray());
        // these are pending transactions, so the DTO reports the cap rather than an effective price
        when(transaction.getGasPrice()).thenReturn(Coin.valueOf(50_000_000_000L));
        when(transaction.getValue()).thenReturn(Coin.ZERO);
        when(transaction.getData()).thenReturn(new byte[0]);
        ECDSASignature mockSignature = new ECDSASignature(BigInteger.ONE, BigInteger.ONE);
        when(transaction.getSignature()).thenReturn(mockSignature);
        when(transaction.getEncodedV()).thenReturn((byte) 1);
        when(transaction.getType()).thenReturn(TransactionType.LEGACY);

        return transaction;
    }

    private Web3Impl createWeb3WithMocks(EthModule ethModule) {
        Ethereum eth = mock(Ethereum.class);
        Blockchain blockchain = mock(Blockchain.class);
        BlockStore blockStore = mock(BlockStore.class);
        ReceiptStore receiptStore = mock(ReceiptStore.class);
        MinerClient minerClient = mock(MinerClient.class);
        MinerServer minerServer = mock(MinerServer.class);
        EvmModule evmModule = mock(EvmModule.class);
        TxPoolModule txPoolModule = mock(TxPoolModule.class);
        MnrModule mnrModule = mock(MnrModule.class);
        DebugModule debugModule = mock(DebugModule.class);
        TraceModule traceModule = mock(TraceModule.class);
        RskModule rskModule = mock(RskModule.class);
        ChannelManager channelManager = mock(ChannelManager.class);
        PeerScoringManager peerScoringManager = mock(PeerScoringManager.class);
        PeerServer peerServer = mock(PeerServer.class);
        BlockProcessor nodeBlockProcessor = mock(BlockProcessor.class);
        HashRateCalculator hashRateCalculator = mock(HashRateCalculator.class);
        ConfigCapabilities configCapabilities = mock(ConfigCapabilities.class);
        BuildInfo buildInfo = mock(BuildInfo.class);
        BlocksBloomStore blocksBloomStore = mock(BlocksBloomStore.class);
        SyncProcessor syncProcessor = mock(SyncProcessor.class);
        SignatureCache signatureCache = mock(SignatureCache.class);
        Web3InformationRetriever web3InformationRetriever = mock(Web3InformationRetriever.class);
        PersonalModule personalModule = mock(PersonalModule.class);

        // Create Web3Impl with the mocked dependencies
        return new Web3Impl(eth, blockchain, blockStore, receiptStore, config, minerClient, minerServer,
                personalModule, ethModule, evmModule, txPoolModule, mnrModule, debugModule,
                traceModule, rskModule, channelManager, peerScoringManager, peerServer,
                nodeBlockProcessor, hashRateCalculator, configCapabilities, buildInfo,
                blocksBloomStore, web3InformationRetriever, syncProcessor, signatureCache);
    }

    private BlockBuilder createBlockBuilder(World world) {
        return new BlockBuilder(
                world.getBlockChain(),
                world.getBridgeSupportFactory(),
                world.getBlockStore(),
                new BlockGenerator(world.getConfig().getNetworkConstants(), world.getConfig().getActivationConfig()));
    }

    void testBlockByNumber(RskSystemProperties config) {
        World world = new World(config);
        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = createBlockBuilder(world)
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build(config);

        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        Block block1b = createBlockBuilder(world)
                .trieStore(world.getTrieStore()).difficulty(2).parent(genesis).build(config);
        block1b.setBitcoinMergedMiningHeader(new byte[]{0x01});

        Block block2b = createBlockBuilder(world)
                .trieStore(world.getTrieStore()).difficulty(11).parent(block1b).build(config);
        block2b.setBitcoinMergedMiningHeader(new byte[]{0x02});

        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2b));

        BlockResultDTO bresult = web3.eth_getBlockByNumber(new BlockIdentifierParam("0x1"), false);
        assertNotNull(bresult);

        String blockHash = "0x" + block1b.getHash();
        assertEquals(blockHash, bresult.getHash());

        String bnOrId = "0x2";
        bresult = web3.eth_getBlockByNumber(new BlockIdentifierParam("0x2"), true);
        assertNotNull(bresult);

        blockHash = "0x" + block2b.getHash();
        assertEquals(blockHash, bresult.getHash());

        String hexString = web3.rsk_getRawBlockHeaderByNumber(bnOrId).replace("0x", "");
        assertArrayEquals(block2b.getHeader().getEncoded(), Hex.decode(hexString));
    }

    @Test
    void getBlockByNumberWithoutFingerroot500() {
        testBlockByNumber(new TestSystemProperties(rawConfig ->
                rawConfig.withValue("blockchain.config.hardforkActivationHeights.fingerroot500", ConfigValueFactory.fromAnyRef(2))
        ));
    }

    @Test
    void getBlockByNumber() {
        testBlockByNumber(new TestSystemProperties());
    }

    @Test
    void getBlocksByNumber() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));
        Block block1b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(block1.getDifficulty().asBigInteger().longValue() - 1).parent(genesis).build();
        block1b.setBitcoinMergedMiningHeader(new byte[]{0x01});
        Block block2b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).difficulty(2).parent(block1b).build();
        block2b.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2b));

        BlockInformationResult[] bresult = web3.eth_getBlocksByNumber("0x1");

        String hashBlock1String = block1.getHashJsonString();
        String hashBlock1bString = block1b.getHashJsonString();

        assertNotNull(bresult);

        assertEquals(2, bresult.length);
        assertEquals(hashBlock1String, bresult[0].getHash());
        assertEquals(hashBlock1bString, bresult[1].getHash());
    }

    @Test
    void getBlockByNumberRetrieveLatestBlock() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();

        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        BlockResultDTO blockResult = web3.eth_getBlockByNumber(new BlockIdentifierParam("latest"), false);

        assertNotNull(blockResult);
        String blockHash = HexUtils.toJsonHex(block1.getHash().toString());
        assertEquals(blockHash, blockResult.getHash());
    }

    @Test
    void getBlockByNumberRetrieveEarliestBlock() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();

        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String bnOrId = "earliest";
        BlockResultDTO blockResult = web3.eth_getBlockByNumber(new BlockIdentifierParam(bnOrId), false);

        assertNotNull(blockResult);

        String blockHash = genesis.getHashJsonString();
        assertEquals(blockHash, blockResult.getHash());

        String hexString = web3.rsk_getRawBlockHeaderByNumber(bnOrId).replace("0x", "");
        Keccak256 obtainedBlockHash = new Keccak256(HashUtil.keccak256(Hex.decode(hexString)));
        assertEquals(blockHash, obtainedBlockHash.toJsonString());
    }

    @Test
    void getBlockByNumberBlockDoesNotExists() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        String bnOrId = "0x1234";
        BlockResultDTO blockResult = web3.eth_getBlockByNumber(new BlockIdentifierParam(bnOrId), false);

        Assertions.assertNull(blockResult);

        String hexString = web3.rsk_getRawBlockHeaderByNumber(bnOrId);
        Assertions.assertNull(hexString);
    }

    @Test
    void flush() {
        Flusher flusher = mock(Flusher.class);

        Web3Impl web3 = createWeb3(
                Web3Mocks.getMockEthereum(), Web3Mocks.getMockBlockchain(), Web3Mocks.getMockRepositoryLocator(), Web3Mocks.getMockTransactionPool(),
                Web3Mocks.getMockBlockStore(), null, null, null, signatureCache, flusher, Web3Mocks.getMockNodeStopper()
        );

        web3.rsk_flush();

        verify(flusher, times(1)).forceFlush();
    }

    @Test
    void getBlockByNumberWhenNumberIsInvalidThrowsException() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        String bnOrId = "991234";

        Assertions.assertThrows(org.ethereum.rpc.exception.RskJsonRpcRequestException.class, () -> web3.eth_getBlockByNumber(new BlockIdentifierParam(bnOrId), false));
    }

    @Test
    void shutdownExitsWithZeroStatusCode() {
        NodeStopper stopperMock = mock(NodeStopper.class);

        Web3Impl web3 = createWeb3WithStopper(stopperMock);

        web3.rsk_shutdown();

        verify(stopperMock).stop(0);
    }

    void testGetBlockByHash() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();

        Block block1 = createBlockBuilder(world).trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        Block block1b = createBlockBuilder(world).trieStore(world.getTrieStore()).difficulty(block1.getDifficulty().asBigInteger().longValue() - 1).parent(genesis).build();
        block1b.setBitcoinMergedMiningHeader(new byte[]{0x01});

        Block block2b = createBlockBuilder(world).trieStore(world.getTrieStore()).difficulty(2).parent(block1b).build();
        block2b.setBitcoinMergedMiningHeader(new byte[]{0x02});

        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2b));

        String block1HashString = "0x" + block1.getHash();
        String block1bHashString = "0x" + block1b.getHash();
        String block2bHashString = "0x" + block2b.getHash();
        BlockHashParam blockHashParam1 = new BlockHashParam(block1HashString);
        BlockHashParam blockHashParam1b = new BlockHashParam(block1bHashString);
        BlockHashParam blockHashParam2 = new BlockHashParam(block2bHashString);

        BlockResultDTO bresult = web3.eth_getBlockByHash(blockHashParam1, false);

        assertNotNull(bresult);
        assertEquals(block1HashString, bresult.getHash());
        assertEquals("0x", bresult.getExtraData());
        assertEquals(0, bresult.getTransactions().size());
        assertEquals(0, bresult.getUncles().size());
        assertEquals("0xa", bresult.getDifficulty());
        assertEquals("0xb", bresult.getTotalDifficulty());
        bresult = web3.eth_getBlockByHash(blockHashParam1b, true);

        assertNotNull(bresult);
        assertEquals(block1bHashString, bresult.getHash());

        String hexString = web3.rsk_getRawBlockHeaderByHash(block1bHashString).replace("0x", "");
        assertArrayEquals(block1b.getHeader().getEncoded(), Hex.decode(hexString));

        bresult = web3.eth_getBlockByHash(blockHashParam2, true);

        assertNotNull(bresult);
        assertEquals(block2bHashString, bresult.getHash());

        hexString = web3.rsk_getRawBlockHeaderByHash(block2bHashString).replace("0x", "");
        assertArrayEquals(block2b.getHeader().getEncoded(), Hex.decode(hexString));
    }

    @Test
    void getBlockByHashWithoutFingerroot500() {
        testGetBlockByHash();
    }

    @Test
    void getBlockByHash() {
        testGetBlockByHash();
    }

    @Test
    void getBlockByHashWithFullTransactionsAsResult() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(220000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(0)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String block1HashString = block1.getHashJsonString();
        BlockHashParam blockHashParam = new BlockHashParam(block1HashString);
        BlockResultDTO bresult = web3.eth_getBlockByHash(blockHashParam, true);

        assertNotNull(bresult);
        assertEquals(block1HashString, bresult.getHash());
        assertEquals(1, bresult.getTransactions().size());
        assertEquals(block1HashString, ((TransactionResultDTO) bresult.getTransactions().get(0)).getBlockHash());
        assertEquals(0, bresult.getUncles().size());
        assertEquals("0x0", ((TransactionResultDTO) bresult.getTransactions().get(0)).getValue());
    }

    @Test
    void getBlockByHashWithTransactionsHashAsResult() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(220000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(0)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String block1HashString = block1.getHashJsonString();
        BlockHashParam blockHashParam = new BlockHashParam(block1HashString);

        BlockResultDTO bresult = web3.eth_getBlockByHash(blockHashParam, false);

        assertNotNull(bresult);
        assertEquals(block1HashString, bresult.getHash());
        assertEquals(1, bresult.getTransactions().size());
        assertEquals(tx.getHash().toJsonString(), bresult.getTransactions().get(0));
        assertEquals(0, bresult.getUncles().size());
    }

    @Test
    void getBlockByHashBlockDoesNotExists() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        String blockHash = "0x1234000000000000000000000000000000000000000000000000000000000000";
        BlockHashParam blockHashParam = new BlockHashParam(blockHash);

        BlockResultDTO blockResult = web3.eth_getBlockByHash(blockHashParam, false);

        Assertions.assertNull(blockResult);

        String hexString = web3.rsk_getRawBlockHeaderByHash(blockHash);
        Assertions.assertNull(hexString);
    }

    @Test
    void getBlockByHashBlockWithUncles() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(20)
                .parent(genesis)
                .build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        Block block1b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(genesis)
                .build();
        block1b.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));

        Block block1c = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(genesis)
                .build();
        block1c.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1c));

        ArrayList<BlockHeader> uncles = new ArrayList<>();
        uncles.add(block1b.getHeader());
        uncles.add(block1c.getHeader());

        Block block2 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(block1)
                .uncles(uncles)
                .build();
        block2.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2));

        String block1HashString = "0x" + block1.getHash();
        String block1bHashString = "0x" + block1b.getHash();
        String block1cHashString = "0x" + block1c.getHash();
        String block2HashString = "0x" + block2.getHash();
        BlockHashParam block2HashStringParam = new BlockHashParam(block2HashString);
        BlockResultDTO result = web3.eth_getBlockByHash(block2HashStringParam, false);

        assertEquals(block2HashString, result.getHash());
        assertEquals(block1HashString, result.getParentHash());
        assertTrue(result.getUncles().contains(block1bHashString));
        assertTrue(result.getUncles().contains(block1cHashString));
        assertEquals(HexUtils.toQuantityJsonHex(30), result.getCumulativeDifficulty());
    }

    @Test
    void getBlockByNumberBlockWithUncles() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(20)
                .parent(genesis)
                .build();
        block1.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        Block block1b = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(genesis)
                .build();
        block1b.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1b));

        Block block1c = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(genesis)
                .build();
        block1c.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(block1c));

        ArrayList<BlockHeader> uncles = new ArrayList<>();
        uncles.add(block1b.getHeader());
        uncles.add(block1c.getHeader());

        Block block2 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore())
                .difficulty(10)
                .parent(block1)
                .uncles(uncles)
                .build();
        block2.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2));

        String block1HashString = "0x" + block1.getHash();
        String block1bHashString = "0x" + block1b.getHash();
        String block1cHashString = "0x" + block1c.getHash();
        String block2HashString = "0x" + block2.getHash();

        BlockResultDTO result = web3.eth_getBlockByNumber(new BlockIdentifierParam("0x02"), false);

        assertEquals(block2HashString, result.getHash());
        assertEquals(block1HashString, result.getParentHash());
        assertTrue(result.getUncles().contains(block1bHashString));
        assertTrue(result.getUncles().contains(block1cHashString));
        assertEquals(HexUtils.toQuantityJsonHex(30), result.getCumulativeDifficulty());
    }

    @Test
    void getUncleByBlockHashAndIndexBlockWithUncles() {
        /* Structure:
         *    Genesis
         * |     |     |
         * A     B     C
         * | \  / ____/
         * D  E
         * | /
         * F
         *
         * A-D-F mainchain
         * B and C uncles of E
         * E uncle of F
         * */
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block blockA = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockA.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockA));

        Block blockB = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockB.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockB));

        Block blockC = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockC.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockC));

        // block D must have a higher difficulty than block E and its uncles so it doesn't fall behind due to a reorg
        Block blockD = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(100).parent(blockA).build();
        blockD.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockD));

        List<BlockHeader> blockEUncles = Arrays.asList(blockB.getHeader(), blockC.getHeader());
        Block blockE = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockA).uncles(blockEUncles).build();
        blockE.setBitcoinMergedMiningHeader(new byte[]{0x05});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockE));

        List<BlockHeader> blockFUncles = Collections.singletonList(blockE.getHeader());
        Block blockF = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockD).uncles(blockFUncles).build();
        blockF.setBitcoinMergedMiningHeader(new byte[]{0x06});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockF));

        String blockFhash = "0x" + blockF.getHash();
        String blockEhash = "0x" + blockE.getHash();
        String blockBhash = "0x" + blockB.getHash();
        String blockChash = "0x" + blockC.getHash();
        BlockHashParam blockFhashParam = new BlockHashParam(blockFhash);
        HexIndexParam hexIndexParam = new HexIndexParam("0x00");

        BlockResultDTO result = web3.eth_getUncleByBlockHashAndIndex(blockFhashParam, hexIndexParam);

        assertEquals(blockEhash, result.getHash());
        assertEquals(2, result.getUncles().size());
        assertTrue(result.getUncles().contains(blockBhash));
        assertTrue(result.getUncles().contains(blockChash));
        assertEquals(HexUtils.toQuantityJsonHex(30), result.getCumulativeDifficulty());
    }

    @Test
    void getUncleByBlockHashAndIndexBlockWithUnclesCorrespondingToAnUnknownBlock() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block blockA = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockA.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockA));

        Block blockB = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockB.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockB));

        Block blockC = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockC.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockC));

        // block D must have a higher difficulty than block E and its uncles so it doesn't fall behind due to a reorg
        Block blockD = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(100).parent(blockA).build();
        blockD.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockD));

        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(100000))
                .gasPrice(BigInteger.ONE)
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);

        List<BlockHeader> blockEUncles = Arrays.asList(blockB.getHeader(), blockC.getHeader());
        Block blockE = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockA).uncles(blockEUncles)
                .transactions(txs).buildWithoutExecution();

        blockE.setBitcoinMergedMiningHeader(new byte[]{0x05});

        assertEquals(1, blockE.getTransactionsList().size());
        Assertions.assertFalse(Arrays.equals(blockC.getTxTrieRoot(), blockE.getTxTrieRoot()));

        List<BlockHeader> blockFUncles = Collections.singletonList(blockE.getHeader());
        Block blockF = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockD).uncles(blockFUncles).build();
        blockF.setBitcoinMergedMiningHeader(new byte[]{0x06});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockF));

        String blockFhash = "0x" + blockF.getHash();
        String blockEhash = "0x" + blockE.getHash();
        BlockHashParam blockFhashParam = new BlockHashParam(blockFhash);
        HexIndexParam hexIndexParam = new HexIndexParam("0x00");

        BlockResultDTO result = web3.eth_getUncleByBlockHashAndIndex(blockFhashParam, hexIndexParam);

        assertEquals(blockEhash, result.getHash());
        assertEquals(0, result.getUncles().size());
        assertEquals(0, result.getTransactions().size());
        assertEquals("0x" + ByteUtil.toHexString(blockE.getTxTrieRoot()), result.getTransactionsRoot());
    }

    @Test
    void getUncleByBlockNumberAndIndexBlockWithUncles() {
        /* Structure:
         *    Genesis
         * |     |     |
         * A     B     C
         * | \  / ____/
         * D  E
         * | /
         * F
         *
         * A-D-F mainchain
         * B and C uncles of E
         * E uncle of F
         * */
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block blockA = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockA.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockA));

        Block blockB = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockB.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockB));

        Block blockC = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockC.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockC));

        // block D must have a higher difficulty than block E and its uncles so it doesn't fall behind due to a reorg
        Block blockD = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(100).parent(blockA).build();
        blockD.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockD));

        List<BlockHeader> blockEUncles = Arrays.asList(blockB.getHeader(), blockC.getHeader());
        Block blockE = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockA).uncles(blockEUncles).build();
        blockE.setBitcoinMergedMiningHeader(new byte[]{0x05});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockE));

        List<BlockHeader> blockFUncles = Collections.singletonList(blockE.getHeader());
        Block blockF = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockD).uncles(blockFUncles).build();
        blockF.setBitcoinMergedMiningHeader(new byte[]{0x06});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockF));

        String blockEhash = "0x" + blockE.getHash();
        String blockBhash = "0x" + blockB.getHash();
        String blockChash = "0x" + blockC.getHash();

        BlockResultDTO result = web3.eth_getUncleByBlockNumberAndIndex(new BlockIdentifierParam("0x03"), new HexIndexParam("0x00"));

        assertEquals(blockEhash, result.getHash());
        assertEquals(2, result.getUncles().size());
        assertTrue(result.getUncles().contains(blockBhash));
        assertTrue(result.getUncles().contains(blockChash));
        assertEquals(HexUtils.toQuantityJsonHex(30), result.getCumulativeDifficulty());
    }

    @Test
    void getUncleByBlockNumberAndIndexBlockWithUnclesCorrespondingToAnUnknownBlock() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();

        Web3Impl web3 = createWeb3(world);

        Block genesis = world.getBlockChain().getBestBlock();
        Block blockA = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockA.setBitcoinMergedMiningHeader(new byte[]{0x01});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockA));

        Block blockB = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockB.setBitcoinMergedMiningHeader(new byte[]{0x02});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockB));

        Block blockC = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(genesis).build();
        blockC.setBitcoinMergedMiningHeader(new byte[]{0x03});
        assertEquals(ImportResult.IMPORTED_NOT_BEST, world.getBlockChain().tryToConnect(blockC));

        // block D must have a higher difficulty than block E and its uncles so it doesn't fall behind due to a reorg
        Block blockD = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(100).parent(blockA).build();
        blockD.setBitcoinMergedMiningHeader(new byte[]{0x04});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockD));

        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(100000))
                .gasPrice(BigInteger.ONE)
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);

        List<BlockHeader> blockEUncles = Arrays.asList(blockB.getHeader(), blockC.getHeader());
        Block blockE = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockA).uncles(blockEUncles)
                .transactions(txs).buildWithoutExecution();

        blockE.setBitcoinMergedMiningHeader(new byte[]{0x05});

        assertEquals(1, blockE.getTransactionsList().size());
        Assertions.assertFalse(Arrays.equals(blockC.getTxTrieRoot(), blockE.getTxTrieRoot()));

        List<BlockHeader> blockFUncles = Collections.singletonList(blockE.getHeader());
        Block blockF = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore()).difficulty(10).parent(blockD).uncles(blockFUncles).build();
        blockF.setBitcoinMergedMiningHeader(new byte[]{0x06});
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(blockF));

        String blockEhash = "0x" + blockE.getHash();

        BlockResultDTO result = web3.eth_getUncleByBlockNumberAndIndex(new BlockIdentifierParam("0x" + blockF.getNumber()), new HexIndexParam("0x00"));

        assertEquals(blockEhash, result.getHash());
        assertEquals(0, result.getUncles().size());
        assertEquals(0, result.getTransactions().size());
        assertEquals("0x" + ByteUtil.toHexString(blockE.getTxTrieRoot()), result.getTransactionsRoot());
    }

    @Test
    void getCode() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        byte[] code = new byte[]{0x01, 0x02, 0x03};
        world.getRepository().saveCode(acc1.getAddress(), code);
        Block genesis = world.getBlockChain().getBestBlock();
        genesis.setStateRoot(world.getRepository().getRoot());
        genesis.flushRLP();
        world.getBlockStore().saveBlock(genesis, genesis.getCumulativeDifficulty(), true);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        String scode = web3.eth_getCode(new HexAddressParam(accountAddress), new BlockRefParam("0x1"));

        assertNotNull(scode);
        assertEquals("0x" + ByteUtil.toHexString(code), scode);
    }

    @Test
    void callFromDefaultAddressInWallet() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("default").balance(Coin.valueOf(10000000)).build();

        Block genesis = world.getBlockByName("g00");

        /* contract compiled in data attribute of tx
        contract Greeter {
            address owner;

            function greeter() public {
                owner = msg.sender;
            }

            function greet(string memory param) public pure returns (string memory) {
                return param;
            }
        }
        */

        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(500000))
                .gasPrice(BigInteger.ONE)
                .data("608060405234801561001057600080fd5b506101fa806100206000396000f3fe608060405234801561001057600080fd5b50600436106100365760003560e01c80631c8499e51461003b578063ead710c414610045575b600080fd5b610043610179565b005b6100fe6004803603602081101561005b57600080fd5b810190808035906020019064010000000081111561007857600080fd5b82018360208201111561008a57600080fd5b803590602001918460018302840111640100000000831117156100ac57600080fd5b91908080601f016020809104026020016040519081016040528093929190818152602001838380828437600081840152601f19601f8201169050808301925050505050505091929192905050506101bb565b6040518080602001828103825283818151815260200191508051906020019080838360005b8381101561013e578082015181840152602081019050610123565b50505050905090810190601f16801561016b5780820380516001836020036101000a031916815260200191505b509250505060405180910390f35b336000806101000a81548173ffffffffffffffffffffffffffffffffffffffff021916908373ffffffffffffffffffffffffffffffffffffffff160217905550565b606081905091905056fea265627a7a723158207cbf5ab8312143442836de7909c83aec5160dae50224ecc7c16d7f35a306901e64736f6c63430005100032")
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        assertTrue(world.getBlockChain().tryToConnect(block1).isSuccessful());

        Web3Impl web3 = createWeb3Mocked(world);

        CallArguments argsForCall = new CallArguments();
        argsForCall.setTo(HexUtils.toJsonHex(tx.getContractAddress().getBytes()));
        argsForCall.setData("0xead710c40000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000");

        String result = web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(argsForCall), new BlockRefParam("latest"));

        assertEquals("0x0000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000", result);
    }

    @Test
    void callFromAddressInWallet() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("notDefault").balance(Coin.valueOf(10000000)).build();

        Block genesis = world.getBlockByName("g00");

        /* contract compiled in data attribute of tx
        contract Greeter {
            address owner;

            function greeter() public {
                owner = msg.sender;
            }

            function greet(string memory param) public pure returns (string memory) {
                return param;
            }
        }
        */
        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(500000))
                .gasPrice(BigInteger.ONE)
                .data("608060405234801561001057600080fd5b506101fa806100206000396000f3fe608060405234801561001057600080fd5b50600436106100365760003560e01c80631c8499e51461003b578063ead710c414610045575b600080fd5b610043610179565b005b6100fe6004803603602081101561005b57600080fd5b810190808035906020019064010000000081111561007857600080fd5b82018360208201111561008a57600080fd5b803590602001918460018302840111640100000000831117156100ac57600080fd5b91908080601f016020809104026020016040519081016040528093929190818152602001838380828437600081840152601f19601f8201169050808301925050505050505091929192905050506101bb565b6040518080602001828103825283818151815260200191508051906020019080838360005b8381101561013e578082015181840152602081019050610123565b50505050905090810190601f16801561016b5780820380516001836020036101000a031916815260200191505b509250505060405180910390f35b336000806101000a81548173ffffffffffffffffffffffffffffffffffffffff021916908373ffffffffffffffffffffffffffffffffffffffff160217905550565b606081905091905056fea265627a7a723158207cbf5ab8312143442836de7909c83aec5160dae50224ecc7c16d7f35a306901e64736f6c63430005100032")
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        assertTrue(world.getBlockChain().tryToConnect(block1).isSuccessful());

        Web3Impl web3 = createWeb3Mocked(world);

        web3.personal_newAccountWithSeed("default");
        web3.personal_newAccountWithSeed("notDefault");

        CallArguments argsForCall = new CallArguments();
        argsForCall.setFrom(HexUtils.toJsonHex(acc1.getAddress().getBytes()));
        argsForCall.setTo(HexUtils.toJsonHex(tx.getContractAddress().getBytes()));
        argsForCall.setData("0xead710c40000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000");

        String result = web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(argsForCall), new BlockRefParam("latest"));

        assertEquals("0x0000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000", result);
    }

    @Test
    void callNoneContractReturn() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("default").balance(Coin.valueOf(10000000)).build();

        Block genesis = world.getBlockByName("g00");

        TestContract contract = TestContract.noReturn();

        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(500000))
                .gasPrice(BigInteger.ONE)
                .data(Hex.decode(contract.bytecode))
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        assertTrue(world.getBlockChain().tryToConnect(block1).isSuccessful());

        Web3Impl web3 = createWeb3Mocked(world);

        CallTransaction.Function func = contract.functions.get("noreturn");
        CallArguments argsForCall = new CallArguments();
        argsForCall.setTo(HexUtils.toUnformattedJsonHex(tx.getContractAddress().getBytes()));
        argsForCall.setData(HexUtils.toUnformattedJsonHex(func.encode()));

        String result = web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(argsForCall), new BlockRefParam("latest"));

        assertEquals("0x", result);
    }

    @Test
    void getCodeBlockDoesNotExist() {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        byte[] code = new byte[]{0x01, 0x02, 0x03};
        world.getRepository().saveCode(acc1.getAddress(), code);

        String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        HexAddressParam addressParam = new HexAddressParam(accountAddress);
        BlockRefParam blockRefParam = new BlockRefParam("0x100");

        RskJsonRpcRequestException exception = assertThrows(RskJsonRpcRequestException.class,
                () -> web3.eth_getCode(addressParam, blockRefParam));
        assertEquals(-32600, exception.getCode());
    }

    @Test
    void net_listening() {
        World world = new World();

        SimpleEthereum eth = new SimpleEthereum(world.getBlockChain());
        SimplePeerServer peerServer = new SimplePeerServer();

        Web3Impl web3 = createWeb3(eth, peerServer);

        assertFalse(web3.net_listening(), "Node is not listening");

        peerServer.isListening = true;
        assertTrue(web3.net_listening(), "Node is listening");
    }

    @Test
    void eth_coinbase() {
        String originalCoinbase = "1dcc4de8dec75d7aab85b513f0a142fd40d49347";
        MinerServer minerServerMock = mock(MinerServer.class);
        when(minerServerMock.getCoinbaseAddress()).thenReturn(new RskAddress(originalCoinbase));

        Ethereum ethMock = Web3Mocks.getMockEthereum();
        Blockchain blockchain = Web3Mocks.getMockBlockchain();
        TransactionPool transactionPool = Web3Mocks.getMockTransactionPool();
        BlockStore blockStore = Web3Mocks.getMockBlockStore();
        RskSystemProperties mockProperties = Web3Mocks.getMockProperties();
        PersonalModule personalModule = new PersonalModuleWalletDisabled();
        Web3 web3 = new Web3Impl(
                ethMock,
                blockchain,
                blockStore,
                null,
                mockProperties,
                null,
                minerServerMock,
                personalModule,
                null,
                null,
                null,
                null,
                null,
                null, null,
                Web3Mocks.getMockChannelManager(),
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                mock(Web3InformationRetriever.class),
                null,
                signatureCache);

        assertEquals("0x" + originalCoinbase, web3.eth_coinbase());
        verify(minerServerMock, times(1)).getCoinbaseAddress();
    }

    @Test
    void eth_accounts() {
        Web3Impl web3 = createWeb3();
        int originalAccounts = web3.personal_listAccounts().length;

        String addr1 = web3.personal_newAccountWithSeed("sampleSeed1");
        String addr2 = web3.personal_newAccountWithSeed("sampleSeed2");

        Set<String> accounts = Arrays.stream(web3.eth_accounts()).collect(Collectors.toSet());

        assertEquals(originalAccounts + 2, accounts.size(), "Not all accounts are being retrieved");

        assertTrue(accounts.contains(addr1));
        assertTrue(accounts.contains(addr2));
    }

    @Test
    void eth_sign() {
        Web3Impl web3 = createWeb3();

        String addr1 = web3.personal_newAccountWithSeed("sampleSeed1");

        byte[] hash = Keccak256Helper.keccak256("this is the data to hash".getBytes());

        String signature = web3.eth_sign(new HexAddressParam(addr1), new HexDataParam("0x" + ByteUtil.toHexString(hash)));

        MatcherAssert.assertThat(
                signature,
                is("0xc8be87722c6452172a02a62fdea70c8b25cfc9613d28647bf2aeb3c7d1faa1a91b861fccc05bb61e25ff4300502812750706ca8df189a0b8163540b9bccabc9f1b")
        );
    }

    @Test
    void eth_sign_testSignatureGenerationToBeAlways32BytesLength() {
        try (MockedStatic<ECDSASignature> ecdsaSignatureMocked = mockStatic(ECDSASignature.class)) {
            ecdsaSignatureMocked.when(() -> ECDSASignature.fromSignature(any()))
                    .thenReturn(new ECDSASignature(
                            new BigInteger("90799205472826917840242505107457993089603477280876640922171931138596850540969"),
                            new BigInteger("12449423892652054473462673837036123325448979032544381124854758290795038162079")
                    )).thenReturn(new ECDSASignature(
                            new BigInteger("1"),
                            new BigInteger("1")
                    ));

            Web3Impl web3 = createWeb3();

            String addr1 = web3.personal_newAccountWithSeed("sampleSeed1");

            byte[] hash = Keccak256Helper.keccak256("this is the data to hash".getBytes());

            String signature = web3.eth_sign(new HexAddressParam(addr1), new HexDataParam("0x" + ByteUtil.toHexString(hash)));

            MatcherAssert.assertThat(
                    signature,
                    is("0x0000000000000000000000000000000000000000000000000000000000000001000000000000000000000000000000000000000000000000000000000000000100")
            );
        }
    }

    @Test
    void createNewAccount() {
        Web3Impl web3 = createWeb3();

        String addr = web3.personal_newAccount("passphrase1");

        Account account = null;

        try {
            account = wallet.getAccount(new RskAddress(addr), "passphrase1");
        } catch (Exception e) {
            e.printStackTrace();
            return;
        }

        assertNotNull(account);
        assertEquals(addr, "0x" + ByteUtil.toHexString(account.getAddress().getBytes()));
    }

    @Test
    void listAccounts() {
        Web3Impl web3 = createWeb3();
        int originalAccounts = web3.personal_listAccounts().length;

        String addr1 = web3.personal_newAccount("passphrase1");
        String addr2 = web3.personal_newAccount("passphrase2");

        Set<String> addresses = Arrays.stream(web3.personal_listAccounts()).collect(Collectors.toSet());

        assertNotNull(addresses);
        assertEquals(originalAccounts + 2, addresses.size());
        assertTrue(addresses.contains(addr1));
        assertTrue(addresses.contains(addr2));
    }

    @Test
    void importAccountUsingRawKey() {
        Web3Impl web3 = createWeb3();

        ECKey eckey = new ECKey();

        byte[] privKeyBytes = eckey.getPrivKeyBytes();

        ECKey privKey = ECKey.fromPrivate(privKeyBytes);

        RskAddress addr = new RskAddress(privKey.getAddress());

        Account account = wallet.getAccount(addr);

        assertNull(account);

        HexKeyParam hexKeyParam = new HexKeyParam(ByteUtil.toHexString(privKeyBytes));

        String address = web3.personal_importRawKey(hexKeyParam, "passphrase1");

        assertNotNull(address);

        account = wallet.getAccount(addr);

        assertNotNull(account);
        assertEquals(address, "0x" + ByteUtil.toHexString(account.getAddress().getBytes()));
        assertArrayEquals(privKeyBytes, account.getEcKey().getPrivKeyBytes());
    }

    @Test
    void importAccountUsingRawKeyContaining0xPrefix() {
        Web3Impl web3 = createWeb3();

        ECKey eckey = new ECKey();

        byte[] privKeyBytes = eckey.getPrivKeyBytes();

        ECKey privKey = ECKey.fromPrivate(privKeyBytes);

        RskAddress addr = new RskAddress(privKey.getAddress());

        Account account = wallet.getAccount(addr);

        assertNull(account);

        HexKeyParam hexKeyParam = new HexKeyParam(String.format("0x%s", ByteUtil.toHexString(privKeyBytes)));

        String address = web3.personal_importRawKey(hexKeyParam, "passphrase1");

        assertNotNull(address);

        account = wallet.getAccount(addr);

        assertNotNull(account);
        assertEquals(address, "0x" + ByteUtil.toHexString(account.getAddress().getBytes()));
        assertArrayEquals(privKeyBytes, account.getEcKey().getPrivKeyBytes());
    }

    @Test
    void dumpRawKey() throws Exception {
        Web3Impl web3 = createWeb3();

        ECKey eckey = new ECKey();

        HexKeyParam hexKeyParam = new HexKeyParam(ByteUtil.toHexString(eckey.getPrivKeyBytes()));

        String address = web3.personal_importRawKey(hexKeyParam, "passphrase1");
        HexAddressParam hexAddressParam = new HexAddressParam(address);

        assertTrue(web3.personal_unlockAccount(hexAddressParam, "passphrase1", new HexDurationParam("")));

        String rawKey = web3.personal_dumpRawKey(hexAddressParam).substring(2);

        assertArrayEquals(eckey.getPrivKeyBytes(), Hex.decode(rawKey));
    }

    @Test
    void dumpRawKeyContaining0xPrefix() throws Exception {
        Web3Impl web3 = createWeb3();

        ECKey eckey = new ECKey();

        HexKeyParam hexKeyParam = new HexKeyParam(String.format("0x%s", ByteUtil.toHexString(eckey.getPrivKeyBytes())));

        String address = web3.personal_importRawKey(hexKeyParam, "passphrase1");
        HexAddressParam hexAddressParam = new HexAddressParam(address);

        assertTrue(web3.personal_unlockAccount(hexAddressParam, "passphrase1", new HexDurationParam("")));

        String rawKey = web3.personal_dumpRawKey(hexAddressParam).substring(2);

        assertArrayEquals(eckey.getPrivKeyBytes(), Hex.decode(rawKey));
    }

    @Test
    void sendPersonalTransaction() throws Exception {

        // **** Initializes data ******************
        Ethereum ethereumMock = Web3Mocks.getMockEthereum();
        Web3Impl web3 = createWeb3(ethereumMock);
        TransactionPoolAddResult pendingTransactionResult = TransactionPoolAddResult.okPendingTransaction(Mockito.mock(Transaction.class));

        String fromAddress = web3.personal_newAccount("passphrase1");
        String toAddress = web3.personal_newAccount("passphrase2");
        BigInteger value = BigInteger.valueOf(7);
        BigInteger gasPrice = BigInteger.valueOf(8);
        BigInteger gasLimit = BigInteger.valueOf(9);
        String data = "0xff";
        BigInteger nonce = BigInteger.ONE;
        byte chainId = config.getNetworkConstants().getChainId();

        CallArguments args = new CallArguments();
        args.setFrom(fromAddress);
        args.setTo(toAddress);
        args.setData(data);
        args.setGas(HexUtils.toQuantityJsonHex(gasLimit));
        args.setGasPrice(HexUtils.toQuantityJsonHex(gasPrice));
        args.setValue(value.toString());
        args.setNonce(nonce.toString());
        args.setChainId(HexUtils.toJsonHex(new byte[]{chainId}));

        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        // ***** Verifies tx hash
        Transaction expectedTx = Transaction
                .builder()
                .receiveAddress(toAddress.substring(2))
                .value(value)
                .nonce(nonce)
                .gasPrice(gasPrice)
                .gasLimit(gasLimit)
                .data(args.getData().substring(2))
                .chainId(config.getNetworkConstants().getChainId())
                .build();

        Account account = wallet.getAccount(new RskAddress(fromAddress), "passphrase1");
        expectedTx.sign(account.getEcKey().getPrivKeyBytes());
        String expectedHash = expectedTx.getHash().toJsonString();

        when(ethereumMock.submitTransaction(expectedTx)).thenReturn(pendingTransactionResult);

        // ***** Executes the transaction *******************
        String txHash = web3.personal_sendTransaction(argsParam, "passphrase1");


        // ***** Checking expected result *******************
        assertEquals(0, expectedHash.compareTo(txHash), "Method is not creating the expected transaction");
    }

    @Test
    void sendPersonalTransactionFailsIfTransactionIsNotQueued() {

        Ethereum ethereumMock = Web3Mocks.getMockEthereum();
        Web3Impl web3 = createWeb3(ethereumMock);
        TransactionPoolAddResult pendingTransactionResult = TransactionPoolAddResult.withError("Testing error");

        String fromAddress = web3.personal_newAccount("passphrase1");
        String toAddress = web3.personal_newAccount("passphrase2");
        BigInteger value = BigInteger.valueOf(7);
        BigInteger gasPrice = BigInteger.valueOf(8);
        BigInteger gasLimit = BigInteger.valueOf(9);
        String data = "0xff";
        BigInteger nonce = BigInteger.ONE;

        CallArguments args = new CallArguments();
        args.setFrom(fromAddress);
        args.setTo(toAddress);
        args.setData(data);
        args.setGas(HexUtils.toQuantityJsonHex(gasLimit));
        args.setGasPrice(HexUtils.toQuantityJsonHex(gasPrice));
        args.setValue(value.toString());
        args.setNonce(nonce.toString());

        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        Transaction expectedTx = Transaction
                .builder()
                .receiveAddress(toAddress.substring(2))
                .value(value)
                .nonce(nonce)
                .gasPrice(gasPrice)
                .gasLimit(gasLimit)
                .data(args.getData().substring(2))
                .chainId(config.getNetworkConstants().getChainId())
                .build();

        Account account = wallet.getAccount(new RskAddress(fromAddress), "passphrase1");
        expectedTx.sign(account.getEcKey().getPrivKeyBytes());

        when(ethereumMock.submitTransaction(expectedTx)).thenReturn(pendingTransactionResult);

        // ***** Executes the transaction *******************
        RskJsonRpcRequestException thrownEx = Assertions.assertThrows(RskJsonRpcRequestException.class, () -> {
            web3.personal_sendTransaction(argsParam, "passphrase1");
        });

        assertEquals(-32010, thrownEx.getCode(), "Unexpected exception code");
        assertEquals(pendingTransactionResult.getErrorMessage(), thrownEx.getMessage(), "Exception message should be the same as the one from add transaction result.");

    }

    @Test
    void unlockAccount() {
        Web3Impl web3 = createWeb3();

        String addr = web3.personal_newAccount("passphrase1");

        HexAddressParam hexAddressParam = new HexAddressParam(addr);

        web3.personal_lockAccount(hexAddressParam);

        assertTrue(web3.personal_unlockAccount(hexAddressParam, "passphrase1", new HexDurationParam("")));

        Account account = wallet.getAccount(new RskAddress(addr));

        assertNotNull(account);
    }

    @Test
    void unlockAccountInvalidDuration() {
        Web3Impl web3 = createWeb3();

        String addr = web3.personal_newAccount("passphrase1");

        HexAddressParam hexAddressParam = new HexAddressParam(addr);

        web3.personal_lockAccount(hexAddressParam);

        RskJsonRpcRequestException e = TestUtils.assertThrows(RskJsonRpcRequestException.class,
                () -> web3.personal_unlockAccount(hexAddressParam, "passphrase1", new HexDurationParam("K")));
        assertEquals(-32602, (int) e.getCode());
    }

    @Test
    void lockAccount() {
        Web3Impl web3 = createWeb3();

        String addr = web3.personal_newAccount("passphrase1");

        Account account = wallet.getAccount(new RskAddress(addr));

        assertNotNull(account);

        HexAddressParam hexAddressParam = new HexAddressParam(addr);

        assertTrue(web3.personal_lockAccount(hexAddressParam));

        Account account1 = wallet.getAccount(new RskAddress(addr));

        assertNull(account1);
    }

    @Test
    void eth_sendTransactionWithValidChainId() {
        checkSendTransaction(config.getNetworkConstants().getChainId());
    }

    @Test
    void eth_sendTransactionWithZeroChainId() {
        checkSendTransaction((byte) 0);
    }

    @Test
    void eth_sendTransactionWithNoChainId() {
        checkSendTransaction(null);
    }

    @Test
    void eth_sendTransactionWithInvalidChainId() {
        Assertions.assertThrows(RskJsonRpcRequestException.class, () -> {
            checkSendTransaction((byte) 1); // chain id of Ethereum Mainnet
        });
    }

    @Test
    void createNewAccountWithoutDuplicates() {
        Web3Impl web3 = createWeb3();
        int originalAccountSize = wallet.getAccountAddresses().size();
        String testAccountAddress = web3.personal_newAccountWithSeed("testAccount");

        assertEquals(originalAccountSize + 1, wallet.getAccountAddresses().size(), "The number of accounts was not increased");

        web3.personal_newAccountWithSeed("testAccount");

        assertEquals(originalAccountSize + 1, wallet.getAccountAddresses().size(), "The number of accounts was increased");
    }

    @Test
    void estimateGasWithNoBlock() {
        CallArgumentsParam args = Mockito.mock(CallArgumentsParam.class);
        Web3TestBuilder builder = new Web3TestBuilder();
        Web3Impl web3 = builder.build();
        EthModule ethModule = builder.getEthModule();
        String estimatedCost = "0x5c";
        ArgumentCaptor<BlockIdentifierParam> blockCaptor = ArgumentCaptor.forClass(BlockIdentifierParam.class);

        when(ethModule.estimateGas(eq(args), blockCaptor.capture())).thenReturn(estimatedCost);
        String result = web3.eth_estimateGas(args);
        BlockIdentifierParam capturedBlock = blockCaptor.getValue();
        assertEquals(BlockTag.LATEST.getTag(), capturedBlock.getIdentifier());
        assertEquals(estimatedCost, result);
    }

    @Test
    void eth_call_whenOnlyMaxPriorityFeePerGas_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxPriorityFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_call(argsParam, new BlockRefParam("latest")));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxPriorityFeePerGas requires maxFeePerGas", ex.getMessage());
    }

    @Test
    void eth_estimateGas_whenOnlyMaxPriorityFeePerGas_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxPriorityFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_estimateGas(argsParam));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxPriorityFeePerGas requires maxFeePerGas", ex.getMessage());
    }

    @Test
    void eth_call_whenOnlyMaxFeePerGas_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_call(argsParam, new BlockRefParam("latest")));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxFeePerGas requires maxPriorityFeePerGas", ex.getMessage());
    }

    @Test
    void eth_estimateGas_whenOnlyMaxFeePerGas_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_estimateGas(argsParam));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxFeePerGas requires maxPriorityFeePerGas", ex.getMessage());
    }

    @Test
    void eth_call_whenMaxPriorityFeeExceedsMaxFee_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxFeePerGas("0x1");
        args.setMaxPriorityFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_call(argsParam, new BlockRefParam("latest")));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxPriorityFeePerGas (100) must not exceed maxFeePerGas (1)", ex.getMessage());
    }

    @Test
    void eth_estimateGas_whenMaxPriorityFeeExceedsMaxFee_returnsInvalidParams() {
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        CallArguments args = new CallArguments();
        args.setTo("0x0000000000000000000000000000000000000001");
        args.setMaxFeePerGas("0x1");
        args.setMaxPriorityFeePerGas("0x64");
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        RskJsonRpcRequestException ex = Assertions.assertThrows(
                RskJsonRpcRequestException.class,
                () -> web3.eth_estimateGas(argsParam));

        assertEquals(-32602, ex.getCode());
        assertEquals("maxPriorityFeePerGas (100) must not exceed maxFeePerGas (1)", ex.getMessage());
    }

    private void checkSendTransaction(Byte chainId) {
        BigInteger nonce = BigInteger.ONE;
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);
        BlockChainImpl blockChain = world.getBlockChain();
        BlockStore blockStore = world.getBlockStore();
        TransactionExecutorFactory transactionExecutorFactory = buildTransactionExecutorFactory(blockStore, world.getBlockTxSignatureCache());
        TransactionPool transactionPool = new TransactionPoolImpl(config, world.getRepositoryLocator(), blockStore, blockFactory, null, transactionExecutorFactory, world.getReceivedTxSignatureCache(), 10, 100, Mockito.mock(TxQuotaChecker.class), Mockito.mock(GasPriceTracker.class));
        Web3Impl web3 = createWeb3(world, transactionPool, receiptStore);

        // **** Initializes data ******************
        String[] accounts = web3.personal_listAccounts();
        String addr1 = accounts[0];
        String addr2 = accounts[1];
        transactionPool.processBest(blockChain.getBestBlock());

        String toAddress = addr2;
        BigInteger value = BigInteger.valueOf(7);
        BigInteger gasPrice = BigInteger.valueOf(8);
        BigInteger gasLimit = BigInteger.valueOf(300000);
        String data = "0xff";

        // ***** Executes the transaction *******************
        CallArguments args = new CallArguments();
        args.setFrom(addr1);
        args.setTo(addr2);
        args.setData(data);
        args.setGas(HexUtils.toQuantityJsonHex(gasLimit));
        args.setGasPrice(HexUtils.toQuantityJsonHex(gasPrice));
        args.setValue(value.toString());
        args.setNonce(nonce.toString());
        if (chainId != null) {
            args.setChainId(HexUtils.toJsonHex(new byte[]{chainId}));
        }
        CallArgumentsParam argsParam = TransactionFactoryHelper.toCallArgumentsParam(args);

        String txHash = web3.eth_sendTransaction(argsParam);

        // ***** Verifies tx hash
        String to = toAddress.substring(2);
        Transaction tx = Transaction
                .builder()
                .nonce(nonce)
                .gasPrice(gasPrice)
                .gasLimit(gasLimit)
                .receiveAddress(Hex.decode(to))
                .data(args.getData() == null ? null : Hex.decode(args.getData().substring(2)))
                .chainId(config.getNetworkConstants().getChainId())
                .value(value)
                .build();
        tx.sign(wallet.getAccount(new RskAddress(addr1)).getEcKey().getPrivKeyBytes());

        String expectedHash = tx.getHash().toJsonString();

        assertEquals(0, expectedHash.compareTo(txHash), "Method is not creating the expected transaction");
    }

    @Test
    void getNoCode() throws Exception {
        World world = new World();

        Web3Impl web3 = createWeb3(world);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        Block genesis = world.getBlockChain().getBestBlock();
        genesis.setStateRoot(world.getRepository().getRoot());
        genesis.flushRLP();
        world.getBlockStore().saveBlock(genesis, genesis.getCumulativeDifficulty(), true);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
        Assertions.assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1));

        String accountAddress = Hex.toHexString(acc1.getAddress().getBytes());

        String scode = web3.eth_getCode(new HexAddressParam(accountAddress), new BlockRefParam("0x1"));

        assertNotNull(scode);
        Assertions.assertEquals("0x", scode);
    }

    @Test
    void callWithoutReturn() {
        World world = new World();
        Account acc1 = new AccountBuilder(world).name("default").balance(Coin.valueOf(10000000)).build();

        Block genesis = world.getBlockByName("g00");
        TestContract noreturn = TestContract.noreturn();
        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(100000))
                .gasPrice(BigInteger.ONE)
                .data(noreturn.bytecode)
                .build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        Block block1 = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        world.getBlockChain().tryToConnect(block1);

        Web3Impl web3 = createWeb3MockedCallNoReturn(world);

        CallArguments argsForCall = new CallArguments();
        argsForCall.setTo(HexUtils.toJsonHex(tx.getContractAddress().getBytes()));
        argsForCall.setData(HexUtils.toJsonHex(noreturn.functions.get("noreturn").encodeSignature()));

        String result = web3.eth_call(TransactionFactoryHelper.toCallArgumentsParam(argsForCall), new BlockRefParam("latest"));

        Assertions.assertEquals("0x", result);
    }

    @Test
    void whenEthGetFilterChanges_throwFilterNotFoundException() {
        RskSystemProperties config = mock(RskSystemProperties.class);

        when(config.isMinerClientEnabled()).thenReturn(false);
        when(config.minerClientAutoMine()).thenReturn(false);

        RskJsonRpcRequestException expectedException = RskJsonRpcRequestException.filterNotFound("filter not found");

        Web3RskImpl web3 = (Web3RskImpl) createWeb3();

        final var hexIndexParam = new HexDataParam(HexUtils.generateRandomUUIDToHexString());

        RskJsonRpcRequestException exception = Assertions.assertThrowsExactly(
                expectedException.getClass(),
                () -> web3.eth_getFilterChanges(hexIndexParam),
                "filter not found"
        );

        assertEquals(expectedException.getCode(), exception.getCode());
    }

    @Test
    void whenEthGetFilterLogs_throwFilterNotFoundException() {
        RskSystemProperties config = mock(RskSystemProperties.class);

        when(config.isMinerClientEnabled()).thenReturn(false);
        when(config.minerClientAutoMine()).thenReturn(false);

        RskJsonRpcRequestException expectedException = RskJsonRpcRequestException.filterNotFound("filter not found");

        Web3RskImpl web3 = (Web3RskImpl) createWeb3();

        HexDataParam hexIndexParam = new HexDataParam(HexUtils.generateRandomUUIDToHexString());

        RskJsonRpcRequestException exception = Assertions.assertThrowsExactly(
                expectedException.getClass(),
                () -> web3.eth_getFilterLogs(hexIndexParam),
                "filter not found"
        );

        assertEquals(expectedException.getCode(), exception.getCode());
    }

    private Web3Impl createWeb3() {
        return createWeb3(
                Web3Mocks.getMockEthereum(), Web3Mocks.getMockBlockchain(), Web3Mocks.getMockRepositoryLocator(), Web3Mocks.getMockTransactionPool(),
                Web3Mocks.getMockBlockStore(), null, null, null, signatureCache, Web3Mocks.getMockFlusher(), Web3Mocks.getMockNodeStopper()
        );
    }

    private Web3Impl createWeb3WithStopper(NodeStopper stopper) {
        return createWeb3(
                Web3Mocks.getMockEthereum(), Web3Mocks.getMockBlockchain(), Web3Mocks.getMockRepositoryLocator(), Web3Mocks.getMockTransactionPool(),
                Web3Mocks.getMockBlockStore(), null, null, null, signatureCache, Web3Mocks.getMockFlusher(), stopper
        );
    }

    private Web3Impl createWeb3(Ethereum ethereum) {
        return createWeb3(
                ethereum, Web3Mocks.getMockBlockchain(), Web3Mocks.getMockRepositoryLocator(), Web3Mocks.getMockTransactionPool(),
                Web3Mocks.getMockBlockStore(), null, null, null, signatureCache, Web3Mocks.getMockFlusher(), Web3Mocks.getMockNodeStopper()
        );
    }

    private Web3Impl createWeb3(World world) {
        return createWeb3(world, null);
    }

    private Web3Impl createWeb3(World world, ReceiptStore receiptStore) {
        return createWeb3(Web3Mocks.getMockEthereum(), world, Web3Mocks.getMockTransactionPool(), receiptStore);
    }

    private Web3Impl createWeb3Mocked(World world) {
        Ethereum ethMock = mock(Ethereum.class);
        return createWeb3(ethMock, world, null);
    }

    private Web3Impl createWeb3MockedCallNoReturn(World world) {
        Ethereum ethMock = mock(Ethereum.class);
        return createWeb3CallNoReturn(ethMock, world, null);
    }

    private Web3Impl createWeb3(World world, TransactionPool transactionPool, ReceiptStore receiptStore) {
        return createWeb3(Web3Mocks.getMockEthereum(), world, transactionPool, receiptStore);
    }

    private Web3Impl createWeb3(SimpleEthereum eth, PeerServer peerServer) {
        wallet = WalletFactory.createWallet();
        Blockchain blockchain = Web3Mocks.getMockBlockchain();
        TransactionPool transactionPool = Web3Mocks.getMockTransactionPool();
        PersonalModuleWalletEnabled personalModule = new PersonalModuleWalletEnabled(config, eth, wallet, null);
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(null,
                config.getNetworkConstants().getBridgeConstants(), config.getActivationConfig(), signatureCache);
        EthModule ethModule = new EthModule(
                config.getNetworkConstants().getBridgeConstants(), config.getNetworkConstants().getChainId(), blockchain,
                null, new ExecutionBlockRetriever(blockchain, null, null),
                null, new EthModuleWalletEnabled(wallet, transactionPool, signatureCache), null,
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null
        );
        TxPoolModule txPoolModule = new TxPoolModuleImpl(Web3Mocks.getMockTransactionPool(), signatureCache);
        DebugTracer debugTracer = new RskTracer(null, null, null, null);
        TraceProvider traceProvider = new TraceProvider(List.of(debugTracer));
        DebugModule debugModule = new DebugModuleImpl(traceProvider, Web3Mocks.getMockMessageHandler(), null);
        MinerClient minerClient = new SimpleMinerClient();
        ChannelManager channelManager = new SimpleChannelManager();
        return new Web3RskImpl(
                eth,
                blockchain,
                config,
                minerClient,
                Web3Mocks.getMockMinerServer(),
                personalModule,
                ethModule,
                null,
                txPoolModule,
                null,
                debugModule,
                null, null,
                channelManager,
                null,
                null,
                null,
                null,
                peerServer,
                null,
                null,
                null,
                null,
                null,
                new Web3InformationRetriever(
                        transactionPool,
                        blockchain,
                        mock(RepositoryLocator.class),
                        mock(ExecutionBlockRetriever.class)),
                null,
                null);
    }

    private Web3Impl createWeb3(Ethereum eth, World world, ReceiptStore receiptStore) {
        BlockStore blockStore = world.getBlockStore();
        TransactionExecutorFactory transactionExecutorFactory = buildTransactionExecutorFactory(blockStore, world.getBlockTxSignatureCache());
        TransactionPool transactionPool = new TransactionPoolImpl(config, world.getRepositoryLocator(), blockStore,
                blockFactory, null, transactionExecutorFactory, world.getReceivedTxSignatureCache(), 10, 100, Mockito.mock(TxQuotaChecker.class), Mockito.mock(GasPriceTracker.class));
        return createWeb3(eth, world, transactionPool, receiptStore);
    }

    private Web3Impl createWeb3CallNoReturn(Ethereum eth, World world, ReceiptStore receiptStore) {
        BlockStore blockStore = world.getBlockStore();
        TransactionExecutorFactory transactionExecutorFactory = buildTransactionExecutorFactory(blockStore, null);
        TransactionPool transactionPool = new TransactionPoolImpl(config, world.getRepositoryLocator(), blockStore,
                blockFactory, null, transactionExecutorFactory, null, 10, 100, Mockito.mock(TxQuotaChecker.class), Mockito.mock(GasPriceTracker.class));
        return createWeb3CallNoReturn(eth, world, transactionPool, receiptStore);
    }

    private Web3Impl createWeb3(Ethereum eth, World world, TransactionPool transactionPool, ReceiptStore receiptStore) {
        RepositoryLocator repositoryLocator = world.getRepositoryLocator();
        return createWeb3(
                eth, world.getBlockChain(), repositoryLocator, transactionPool, world.getBlockStore(),
                null, new SimpleConfigCapabilities(), receiptStore, signatureCache, Web3Mocks.getMockFlusher(), Web3Mocks.getMockNodeStopper()
        );
    }

    private Web3Impl createWeb3CallNoReturn(Ethereum eth, World world, TransactionPool transactionPool, ReceiptStore receiptStore) {
        RepositoryLocator repositoryLocator = world.getRepositoryLocator();
        return createWeb3CallNoReturn(
                eth, world.getBlockChain(), repositoryLocator, transactionPool, world.getBlockStore(),
                null, new SimpleConfigCapabilities(), receiptStore, signatureCache
        );
    }

    private Web3Impl createWeb3(World world, BlockProcessor blockProcessor, ReceiptStore receiptStore) {
        BlockChainImpl blockChain = world.getBlockChain();
        BlockStore blockStore = world.getBlockStore();
        TransactionExecutorFactory transactionExecutorFactory = buildTransactionExecutorFactory(blockStore, world.getBlockTxSignatureCache());
        TransactionPool transactionPool = new TransactionPoolImpl(config, world.getRepositoryLocator(),
                blockStore, blockFactory, null, transactionExecutorFactory, world.getReceivedTxSignatureCache(), 10, 100, Mockito.mock(TxQuotaChecker.class), Mockito.mock(GasPriceTracker.class));
        RepositoryLocator repositoryLocator = new RepositoryLocator(world.getTrieStore(), world.getStateRootHandler());
        return createWeb3(
                Web3Mocks.getMockEthereum(), blockChain, repositoryLocator, transactionPool,
                blockStore, blockProcessor,
                new SimpleConfigCapabilities(), receiptStore,
                signatureCache,
                Web3Mocks.getMockFlusher(),
                Web3Mocks.getMockNodeStopper()
        );
    }

    private Web3Impl createWeb3(
            Ethereum eth,
            Blockchain blockchain,
            RepositoryLocator repositoryLocator,
            TransactionPool transactionPool,
            BlockStore blockStore,
            BlockProcessor nodeBlockProcessor,
            ConfigCapabilities configCapabilities,
            ReceiptStore receiptStore,
            SignatureCache signatureCache,
            Flusher flusher,
            NodeStopper nodeStopper) {
        ExecutionBlockRetriever executionBlockRetriever = mock(ExecutionBlockRetriever.class);
        wallet = WalletFactory.createWallet();
        PersonalModuleWalletEnabled personalModule = new PersonalModuleWalletEnabled(config, eth, wallet, transactionPool);

        ReversibleTransactionExecutor executor = new ReversibleTransactionExecutor(
                repositoryLocator,
                buildTransactionExecutorFactory(blockStore, null),
                null
        );

        Web3InformationRetriever retriever = new Web3InformationRetriever(transactionPool, blockchain, repositoryLocator, executionBlockRetriever);
        TransactionGateway transactionGateway = new TransactionGateway(new SimpleChannelManager(), transactionPool);

        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                null, config.getNetworkConstants().getBridgeConstants(), config.getActivationConfig(), signatureCache);

        EthModule ethModule = new EthModule(
                config.getNetworkConstants().getBridgeConstants(), config.getNetworkConstants().getChainId(), blockchain,executor,
                new ExecutionBlockRetriever(blockchain, null, null), repositoryLocator, new EthModuleWalletEnabled(wallet, transactionPool, signatureCache),
                new EthModuleTransactionBase(config.getNetworkConstants(), wallet, transactionPool, transactionGateway),
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null
        );
        TxPoolModule txPoolModule = new TxPoolModuleImpl(transactionPool, signatureCache);
        DebugTracer debugTracer = new RskTracer(null, null, null, null);
        TraceProvider traceProvider = new TraceProvider(List.of(debugTracer));
        DebugModule debugModule = new DebugModuleImpl(traceProvider, Web3Mocks.getMockMessageHandler(), null);
        RskModule rskModule = new RskModuleImpl(blockchain, blockStore, receiptStore, retriever, flusher, nodeStopper);
        MinerClient minerClient = new SimpleMinerClient();
        ChannelManager channelManager = new SimpleChannelManager();
        return new Web3RskImpl(
                eth,
                blockchain,
                config,
                minerClient,
                Web3Mocks.getMockMinerServer(),
                personalModule,
                ethModule,
                null,
                txPoolModule,
                null,
                debugModule,
                null,
                rskModule,
                channelManager,
                null,
                null,
                blockStore,
                receiptStore,
                null,
                nodeBlockProcessor,
                null,
                configCapabilities,
                new BuildInfo("test", "test"),
                null,
                retriever,
                syncProcessor,
                signatureCache
        );
    }

    private Web3Impl createWeb3CallNoReturn(
            Ethereum eth,
            Blockchain blockchain,
            RepositoryLocator repositoryLocator,
            TransactionPool transactionPool,
            BlockStore blockStore,
            BlockProcessor nodeBlockProcessor,
            ConfigCapabilities configCapabilities,
            ReceiptStore receiptStore,
            SignatureCache signatureCache) {
        ExecutionBlockRetriever executionBlockRetriever = mock(ExecutionBlockRetriever.class);
        wallet = WalletFactory.createWallet();
        PersonalModuleWalletEnabled personalModule = new PersonalModuleWalletEnabled(config, eth, wallet, transactionPool);
        ReversibleTransactionExecutor executor = mock(ReversibleTransactionExecutor.class);
        ProgramResult res = new ProgramResult();
        res.setHReturn(new byte[0]);
        when(executor.executeTransactionAtBlock(any(Block.class), any(), any())).thenReturn(res);
        Web3InformationRetriever retriever = new Web3InformationRetriever(transactionPool, blockchain, repositoryLocator, executionBlockRetriever);
        BridgeSupportFactory bridgeSupportFactory = new BridgeSupportFactory(
                null, config.getNetworkConstants().getBridgeConstants(), config.getActivationConfig(), signatureCache);
        EthModule ethModule = new EthModule(
                config.getNetworkConstants().getBridgeConstants(), config.getNetworkConstants().getChainId(), blockchain,executor,
                new ExecutionBlockRetriever(blockchain, null, null), repositoryLocator,
                new EthModuleWalletEnabled(wallet, transactionPool, signatureCache),
                new EthModuleTransactionBase(config.getNetworkConstants(), wallet, transactionPool, null),
                bridgeSupportFactory,
                config.getGasEstimationCap(),
                config.getCallGasCap(),
                config.getActivationConfig(),
                new PrecompiledContracts(config, bridgeSupportFactory, signatureCache),
                false,
                null);
        TxPoolModule txPoolModule = new TxPoolModuleImpl(transactionPool, signatureCache);
        DebugTracer debugTracer = new RskTracer(null, null, null, null);
        TraceProvider traceProvider = new TraceProvider(List.of(debugTracer));
        DebugModule debugModule = new DebugModuleImpl(traceProvider, Web3Mocks.getMockMessageHandler(), null);
        RskModule rskModule = new RskModuleImpl(blockchain, blockStore, receiptStore, retriever, mock(Flusher.class));
        MinerClient minerClient = new SimpleMinerClient();
        ChannelManager channelManager = new SimpleChannelManager();
        return new Web3RskImpl(
                eth,
                blockchain,
                config,
                minerClient,
                Web3Mocks.getMockMinerServer(),
                personalModule,
                ethModule,
                null,
                txPoolModule,
                null,
                debugModule,
                null,
                rskModule,
                channelManager,
                null,
                null,
                blockStore,
                receiptStore,
                null,
                nodeBlockProcessor,
                null,
                configCapabilities,
                new BuildInfo("test", "test"),
                null,
                retriever,
                null,
                signatureCache);
    }

    private TransactionExecutorFactory buildTransactionExecutorFactory(
            BlockStore blockStore, BlockTxSignatureCache blockTxSignatureCache) {
        return new TransactionExecutorFactory(
                config,
                blockStore,
                null,
                blockFactory,
                new ProgramInvokeFactoryImpl(),
                new PrecompiledContracts(config, null, signatureCache),
                blockTxSignatureCache);
    }

    private Block createChainWithOneBlock(World world) {
        Block genesis = world.getBlockByName("g00");

        Block block1 = new BlockBuilder(null, null, null).parent(genesis).build();
        world.getBlockChain().tryToConnect(block1);
        return block1;
    }

    private Block createChainWithNonCanonicalBlock(World world) {
        Block genesis = world.getBlockByName("g00");

        final BlockBuilder blockBuilder = new BlockBuilder(null, null, null);
        Block block1Canonical = blockBuilder.parent(genesis).build();
        Block block1NotCanonical = blockBuilder.parent(genesis).build();
        Block block2Canonical = blockBuilder.parent(block1Canonical).build();

        world.getBlockChain().tryToConnect(genesis);
        world.getBlockChain().tryToConnect(block1Canonical);
        world.getBlockChain().tryToConnect(block1NotCanonical);
        world.getBlockChain().tryToConnect(block2Canonical);
        return block1NotCanonical;
    }

    private String createAccountWith10KBalance(World world) {
        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(10000)).build();
        return ByteUtil.toHexString(acc1.getAddress().getBytes());
    }

    /// / Block Reference - EIP-1898 - Assertions - https://github.com/ethereum/EIPs/blob/master/EIPS/eip-1898.md
    private void assertByBlockNumber(String expected, Function<Map, String> toInvoke) {
        final Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockNumber", "0x1");
            }
        };
        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertByBlockNumberRefParam(String expected, Function<BlockRefParam, String> toInvoke) {
        BlockRefParam blockRefParam = new BlockRefParam(Map.of("blockNumber", "0x1"));
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertByBlockHash(String expected, Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
            }
        };
        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertByBlockHashByBlockRefParam(String expected, Block block, Function<BlockRefParam, String> toInvoke) {
        BlockRefParam blockRefParam = new BlockRefParam(Map.of("blockHash", "0x" + block.getPrintableHash()));
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertNonExistentBlockHash(final Function<Map, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        final Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", nonExistentBlockHash);
            }
        };
        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRef));
    }

    private void assertNonExistentBlockHashRefParam(final Function<BlockRefParam, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        BlockRefParam blockRefParam = new BlockRefParam(Map.of("blockHash", nonExistentBlockHash));
        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRefParam));
    }

    private void assertNonBlockHashWhenCanonical(Function<Map, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", nonExistentBlockHash);
                put("requireCanonical", "true");
            }
        };

        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRef));
    }

    private void assertNonBlockHashByBlockRefWhenCanonical(Function<BlockRefParam, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", nonExistentBlockHash);
                put("requireCanonical", "true");
            }
        };
        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRefParam));
    }

    private void assertNonBlockHashWhenIsNotCanonical(Function<Map, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", nonExistentBlockHash);
                put("requireCanonical", "false");
            }
        };

        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRef));
    }

    private void assertNonBlockHashByBlockRefParamWhenIsNotCanonical(Function<BlockRefParam, String> toInvoke) {
        final String nonExistentBlockHash = "0x" + String.join("", Collections.nCopies(64, "1")); // "0x1111..."
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", nonExistentBlockHash);
                put("requireCanonical", "false");
            }
        };
        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRefParam));
    }

    private void assertNonCanonicalBlockHashWhenCanonical(Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "true");
            }
        };

        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRef));
    }

    private void assertNonCanonicalBlockHashByBlockRefParamWhenCanonical(Block block, Function<BlockRefParam, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "true");
            }
        };
        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRefParam));
    }

    private void assertCanonicalBlockHashWhenCanonical(String expected, Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "true");
            }
        };

        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertCanonicalBlockHashByBlockRefParamWhenCanonical(String expected, Block block, Function<BlockRefParam, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "true");
            }
        };
        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertNonCanonicalBlockHashWhenNotCanonical(String expected, Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "false");
            }
        };

        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertNonCanonicalBlockHashByBlockRefParamWhenNotCanonical(String expected, Block block, Function<BlockRefParam, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "false");
            }
        };

        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertCanonicalBlockHashWhenNotCanonical(String expected, Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "false");
            }
        };

        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertCanonicalBlockHashByBlockRefParamWhenNotCanonical(String expected, Block block, Function<BlockRefParam, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("blockHash", "0x" + block.getPrintableHash());
                put("requireCanonical", "false");
            }
        };

        BlockRefParam blockRefParam = new BlockRefParam(blockRef);
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertNonCanonicalBlockHash(String expected, Block block, Function<Map, String> toInvoke) {
        Map<String, String> blockRef = Map.of("blockHash", "0x" + block.getPrintableHash());
        assertEquals(expected, toInvoke.apply(blockRef));
    }

    private void assertNonCanonicalBlockHashByBlockRefParam(String expected, Block block, Function<BlockRefParam, String> toInvoke) {
        BlockRefParam blockRefParam = new BlockRefParam(Map.of("blockHash", "0x" + block.getPrintableHash()));
        assertEquals(expected, toInvoke.apply(blockRefParam));
    }

    private void assertInvalidInput(Function<Map, String> toInvoke) {
        Map<String, String> blockRef = new HashMap<String, String>() {
            {
                put("invalidInput", "0x1");
            }
        };

        TestUtils.assertThrows(RskJsonRpcRequestException.class, () -> toInvoke.apply(blockRef));
    }

    private ChainParams chainWithAccount10kBalance(boolean isCanonicalBlock) {
        final World world = new World();
        final String accountAddress = createAccountWith10KBalance(world);
        final Block block = isCanonicalBlock ? createChainWithNonCanonicalBlock(world) : createChainWithOneBlock(world);
        return new ChainParams(world, accountAddress, block);
    }

    private ChainParams createChainWithATransaction(boolean isCanonicalBlock) {
        final World world = new World();

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        final String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        final Block block = isCanonicalBlock ? createNonCanonicalBlock(world, txs) : createCanonicalBlock(world, txs);

        return new ChainParams(world, accountAddress, block);
    }

    private ChainParams createChainWithAContractCode(boolean isCanonicalBlock) {
        final World world = new World();

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(100000000)).build();
        byte[] code = new byte[]{0x01, 0x02, 0x03};
        world.getRepository().saveCode(acc1.getAddress(), code);
        final String accountAddress = ByteUtil.toHexString(acc1.getAddress().getBytes());

        final Block block;
        if (isCanonicalBlock) {
            final Block genesis = world.getBlockChain().getBestBlock();
            genesis.setStateRoot(world.getRepository().getRoot());
            genesis.flushRLP();
            world.getBlockStore().saveBlock(genesis, genesis.getCumulativeDifficulty(), true);

            final BlockBuilder blockBuilder = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore());
            final Block block1Canonical = blockBuilder.trieStore(world.getTrieStore()).parent(genesis).build();
            block = blockBuilder.trieStore(world.getTrieStore()).parent(genesis).build();
            final Block block2Canonical = blockBuilder.parent(block1Canonical).build();

            world.getBlockChain().tryToConnect(genesis);
            world.getBlockChain().tryToConnect(block1Canonical);
            world.getBlockChain().tryToConnect(block);
            world.getBlockChain().tryToConnect(block2Canonical);
        } else {
            final Block genesis = world.getBlockChain().getBestBlock();
            genesis.setStateRoot(world.getRepository().getRoot());
            genesis.flushRLP();
            world.getBlockStore().saveBlock(genesis, genesis.getCumulativeDifficulty(), true);
            block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                    world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).build();
            assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        }
        return new ChainParams(world, accountAddress, block);
    }

    private ChainParams createChainWithACall(boolean isCanonicalBlock) {
        World world = new World();

        Account acc1 = new AccountBuilder(world).name("notDefault").balance(Coin.valueOf(10000000)).build();

    /* contract compiled in data attribute of tx
    contract Greeter {
        address owner;

        function greeter() public {
            owner = msg.sender;
        }

        function greet(string memory param) public pure returns (string memory) {
            return param;
        }
    }
    */
        Transaction tx = new TransactionBuilder()
                .sender(acc1)
                .gasLimit(BigInteger.valueOf(500000))
                .gasPrice(BigInteger.ONE)
                .data("608060405234801561001057600080fd5b506101fa806100206000396000f3fe608060405234801561001057600080fd5b50600436106100365760003560e01c80631c8499e51461003b578063ead710c414610045575b600080fd5b610043610179565b005b6100fe6004803603602081101561005b57600080fd5b810190808035906020019064010000000081111561007857600080fd5b82018360208201111561008a57600080fd5b803590602001918460018302840111640100000000831117156100ac57600080fd5b91908080601f016020809104026020016040519081016040528093929190818152602001838380828437600081840152601f19601f8201169050808301925050505050505091929192905050506101bb565b6040518080602001828103825283818151815260200191508051906020019080838360005b8381101561013e578082015181840152602081019050610123565b50505050905090810190601f16801561016b5780820380516001836020036101000a031916815260200191505b509250505060405180910390f35b336000806101000a81548173ffffffffffffffffffffffffffffffffffffffff021916908373ffffffffffffffffffffffffffffffffffffffff160217905550565b606081905091905056fea265627a7a723158207cbf5ab8312143442836de7909c83aec5160dae50224ecc7c16d7f35a306901e64736f6c63430005100032")
                .build();
        final String contractAddress = HexUtils.toJsonHex(tx.getContractAddress().getBytes());
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);

        final Block block = isCanonicalBlock ? createNonCanonicalBlock(world, txs) : createCanonicalBlock(world, txs);

        CallArguments argsForCall = new CallArguments();
        argsForCall.setFrom(HexUtils.toJsonHex(acc1.getAddress().getBytes()));
        argsForCall.setTo(contractAddress);
        argsForCall.setData("0xead710c40000000000000000000000000000000000000000000000000000000000000020000000000000000000000000000000000000000000000000000000000000000568656c6c6f000000000000000000000000000000000000000000000000000000");

        return new ChainParams(world, contractAddress, block, argsForCall);
    }

    private static final long NON_CANONICAL_TRANSFER_VALUE = 1_000_000L;

    // Genesis -> 1a -> 2a is canonical; sibling 1b alone carries a transfer, so its state differs from 1a's.
    private NonCanonicalTransfer createNonCanonicalTransfer() {
        final World world = new World();
        Account sender = new AccountBuilder(world).name("sender").balance(Coin.valueOf(100000000)).build();
        Account recipient = new AccountBuilder().name("recipient").build();
        Transaction tx = new TransactionBuilder().sender(sender).receiver(recipient)
                .value(BigInteger.valueOf(NON_CANONICAL_TRANSFER_VALUE)).build();

        final Block genesis = world.getBlockChain().getBestBlock();
        final BlockBuilder blockBuilder = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore())
                .trieStore(world.getTrieStore());
        final Block block1a = blockBuilder.parent(genesis).transactions(new ArrayList<>()).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block1a));
        final Block block1b = blockBuilder.parent(genesis).transactions(List.of(tx)).build();
        world.getBlockChain().tryToConnect(block1b);
        final Block block2a = blockBuilder.parent(block1a).transactions(new ArrayList<>()).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block2a));
        assertEquals(block1a.getHash(), world.getBlockChain().getBlockByNumber(1).getHash());

        return new NonCanonicalTransfer(createWeb3(world), recipient.getAddress(), block1b);
    }

    private record NonCanonicalTransfer(Web3Impl web3, RskAddress recipient, Block nonCanonicalBlock) {
    }

    private Block createCanonicalBlock(World world, List<Transaction> txs) {
        final Block genesis = world.getBlockChain().getBestBlock();
        final Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore()).trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        return block;
    }

    private Block createNonCanonicalBlock(World world, List<Transaction> txs) {
        final Block genesis = world.getBlockChain().getBestBlock();
        world.getBlockChain().tryToConnect(genesis);

        final BlockBuilder blockBuilder = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(), world.getBlockStore());

        final Block block1Canonical = blockBuilder.trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        world.getBlockChain().tryToConnect(block1Canonical);

        final Block block = blockBuilder.trieStore(world.getTrieStore()).parent(genesis).transactions(txs).build();
        world.getBlockChain().tryToConnect(block);

        final Block block2Canonical = blockBuilder.parent(block1Canonical).build();
        world.getBlockChain().tryToConnect(block2Canonical);

        return block;
    }

    @Test
    void transactionReceiptAndResultHasTypeField() {
        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore);
        Web3Impl web3 = createWeb3(world, receiptStore);

        Account acc1 = new AccountBuilder(world).name("acc1").balance(Coin.valueOf(2000000)).build();
        Account acc2 = new AccountBuilder().name("acc2").build();
        Transaction tx = new TransactionBuilder().sender(acc1).receiver(acc2).value(BigInteger.valueOf(1000000)).build();
        List<Transaction> txs = new ArrayList<>();
        txs.add(tx);
        createCanonicalBlock(world, txs);

        String hashString = tx.getHash().toHexString();
        TxHashParam txHashParam = new TxHashParam(hashString);
        TransactionReceiptDTO txReceipt = web3.eth_getTransactionReceipt(new TxHashParam(hashString));
        TransactionResultDTO txResult = web3.eth_getTransactionByHash(txHashParam);

        assertEquals("0x0", txReceipt.getType());
        assertEquals("0x0", txResult.getType());
    }

    @Test
    void eth_getTransactionReceipt_type1AtSublistBoundary_returnsCorrectGasUsed() {
        long perTxGas = 21_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("typed-receipt-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("typed-receipt-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("typed-receipt-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, perTxGas), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, perTxGas), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[]{1}, Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        assertEquals("0x1", dto.getType());
        assertEquals(HexUtils.toQuantityJsonHex(perTxGas), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_type1AtSublistBoundary_unequalCumulatives_avoidsGarbageHex() {
        long prevSublistCumulative = 63_000L;
        long typedCumulative = 21_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("typed-unequal-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("typed-unequal-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("typed-unequal-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, prevSublistCumulative), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, typedCumulative), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[]{1}, Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        // Regression: naive prev-in-block delta yields a negative long that serializes as 0xffffffff…
        assertEquals(HexUtils.toQuantityJsonHex(typedCumulative), dto.getGasUsed());
        assertFalse(dto.getGasUsed().startsWith("0xffffffff"));
    }

    @Test
    void eth_getTransactionReceipt_nonPositiveDerivedGasUsed_doesNotInflateToSublistCumulative() {
        long prevCumulative = 42_000L;
        long inconsistentCumulative = 21_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("typed-nonpos-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("typed-nonpos-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("typed-nonpos-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, prevCumulative), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, inconsistentCumulative), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[0], Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        // Mid-sublist inconsistency: do not report sublist cumulative as per-tx gasUsed.
        assertEquals("0x0", dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_type1SameSublist_usesPreviousCumulativeDelta() {
        TestSystemProperties typedConfig = new TestSystemProperties(rawConfig ->
                rawConfig
                        .withValue("blockchain.config.consensusRules.rskip144",
                                ConfigValueFactory.fromAnyRef(0))
                        .withValue("blockchain.config.consensusRules.rskip351",
                                ConfigValueFactory.fromAnyRef(0))
                        .withValue("blockchain.config.consensusRules.rskip543",
                                ConfigValueFactory.fromAnyRef(0))
                        .withValue("blockchain.config.consensusRules.rskip546",
                                ConfigValueFactory.fromAnyRef(0))
        );

        ReceiptStore receiptStore = new ReceiptStoreImpl(new HashMapDB());
        World world = new World(receiptStore, typedConfig);
        Web3Impl web3 = createWeb3(world, receiptStore);

        Coin funded = Coin.valueOf(1_000_000_000_000_000_000L);
        Account sender = new AccountBuilder(world).name("s1").balance(funded).build();
        Account receiver = new AccountBuilder(world).name("recv").balance(Coin.ZERO).build();

        byte chainId = typedConfig.getNetworkConstants().getChainId();
        Transaction tx1 = new TransactionBuilder()
                .sender(sender)
                .receiver(receiver)
                .nonce(0)
                .value(BigInteger.valueOf(1000))
                .gasLimit(BigInteger.valueOf(21_000))
                .gasPrice(BigInteger.ONE)
                .transactionType((byte) 0x01)
                .chainId(chainId)
                .build();
        Transaction tx2 = new TransactionBuilder()
                .sender(sender)
                .receiver(receiver)
                .nonce(1)
                .value(BigInteger.valueOf(2000))
                .gasLimit(BigInteger.valueOf(21_000))
                .gasPrice(BigInteger.ONE)
                .transactionType((byte) 0x01)
                .chainId(chainId)
                .build();

        Block genesis = world.getBlockChain().getBestBlock();
        Block block = new BlockBuilder(world.getBlockChain(), world.getBridgeSupportFactory(),
                world.getBlockStore())
                .trieStore(world.getTrieStore())
                .parent(genesis)
                .transactions(Arrays.asList(tx1, tx2))
                .build(typedConfig);
        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        assertEquals(2, block.getTransactionsList().size());

        String expectedGas = HexUtils.toQuantityJsonHex(21_000L);
        TransactionReceiptDTO dto1 = web3.eth_getTransactionReceipt(
                new TxHashParam(tx1.getHash().toHexString()));
        TransactionReceiptDTO dto2 = web3.eth_getTransactionReceipt(
                new TxHashParam(tx2.getHash().toHexString()));

        assertNotNull(dto1);
        assertNotNull(dto2);
        assertEquals(expectedGas, dto1.getGasUsed());
        assertEquals(expectedGas, dto2.getGasUsed());
        assertEquals(HexUtils.toQuantityJsonHex(42_000L), dto2.getCumulativeGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_type4AtSublistBoundary_returnsCorrectGasUsed() {
        long perTxGas = 21_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("type4-receipt-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("type4-receipt-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("type4-receipt-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_4, "0x4");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_4, "0x4");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, perTxGas), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, perTxGas), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[]{1}, Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        assertEquals("0x4", dto.getType());
        assertEquals(HexUtils.toQuantityJsonHex(perTxGas), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_singleTypedTxInBlock_firstTxUsesZeroPrevCumulative() {
        long txGas = 21_000L;
        Keccak256 txHash = new Keccak256(TestUtils.generateBytes("single-typed-tx", 32));
        byte[] blockHash = TestUtils.generateBytes("single-typed-block", 32);

        Transaction tx = mockTypedTx(txHash, TransactionType.TYPE_1, "0x1");
        TransactionInfo info = new TransactionInfo(fourFieldReceipt(tx, txGas), blockHash, 0);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[0], Collections.singletonList(tx), Collections.singletonList(info), txHash, info);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(txHash.toHexString()));
        assertNotNull(dto);
        assertEquals(HexUtils.toQuantityJsonHex(txGas), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_legacyThenTypedInSameSublist_usesLegacyCumulativeAsDelta() {
        long legacyGas = 21_000L;
        long typedCumulative = 42_000L;

        Keccak256 hashLegacy = new Keccak256(TestUtils.generateBytes("mixed-receipt-legacy", 32));
        Keccak256 hashTyped = new Keccak256(TestUtils.generateBytes("mixed-receipt-typed", 32));
        byte[] blockHash = TestUtils.generateBytes("mixed-receipt-block", 32);

        Transaction txLegacy = mockLegacyTx(hashLegacy);
        Transaction txTyped = mockTypedTx(hashTyped, TransactionType.TYPE_1, "0x1");

        TransactionInfo infoLegacy = new TransactionInfo(legacyReceipt(txLegacy, legacyGas), blockHash, 0);
        TransactionInfo infoTyped = new TransactionInfo(fourFieldReceipt(txTyped, typedCumulative), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, null, Arrays.asList(txLegacy, txTyped), Arrays.asList(infoLegacy, infoTyped),
                hashTyped, infoTyped);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hashTyped.toHexString()));
        assertNotNull(dto);
        assertEquals("0x1", dto.getType());
        assertEquals(HexUtils.toQuantityJsonHex(typedCumulative - legacyGas), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_prevTxReceiptMissing_doesNotInflateToFullCumulative() {
        long txCumulative = 42_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("missing-prev-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("missing-prev-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("missing-prev-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, txCumulative), blockHash, 1);

        Block block = mockBlock(blockHash, new short[0], Arrays.asList(tx0, tx1));
        Blockchain blockchain = mock(Blockchain.class);
        when(blockchain.getTransactionInfoByBlock(tx0, blockHash)).thenReturn(null);
        when(blockchain.getTransactionInfoByBlock(tx1, blockHash)).thenReturn(info1);

        BlockStore blockStore = mock(BlockStore.class);
        when(blockStore.getBlockByHash(blockHash)).thenReturn(block);

        ReceiptStore receiptStore = mock(ReceiptStore.class);
        when(receiptStore.getInMainChain(hash1.getBytes(), blockStore)).thenReturn(Optional.of(info1));

        Web3Impl web3 = createWeb3ForReceiptGasUsedTest(blockchain, blockStore, receiptStore);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        // Unknown prev baseline: do not treat as 0 and report full sublist cumulative as gasUsed.
        assertEquals("0x0", dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_txMissingFromBlock_returnsNull() {
        Keccak256 storedHash = new Keccak256(TestUtils.generateBytes("missing-from-block-stored", 32));
        Keccak256 otherHash = new Keccak256(TestUtils.generateBytes("missing-from-block-other", 32));
        byte[] blockHash = TestUtils.generateBytes("missing-from-block", 32);

        Transaction otherTx = mockTypedTx(otherHash, TransactionType.TYPE_1, "0x1");
        Transaction storedTx = mockTypedTx(storedHash, TransactionType.TYPE_1, "0x1");
        TransactionInfo otherInfo = new TransactionInfo(fourFieldReceipt(otherTx, 21_000L), blockHash, 0);
        TransactionInfo storedInfo = new TransactionInfo(fourFieldReceipt(storedTx, 21_000L), blockHash, 0);

        Block block = mockBlock(blockHash, new short[0], Collections.singletonList(otherTx));
        Blockchain blockchain = mock(Blockchain.class);
        when(blockchain.getTransactionInfoByBlock(otherTx, blockHash)).thenReturn(otherInfo);

        BlockStore blockStore = mock(BlockStore.class);
        when(blockStore.getBlockByHash(blockHash)).thenReturn(block);

        ReceiptStore receiptStore = mock(ReceiptStore.class);
        when(receiptStore.getInMainChain(storedHash.getBytes(), blockStore)).thenReturn(Optional.of(storedInfo));

        Web3Impl web3 = createWeb3ForReceiptGasUsedTest(blockchain, blockStore, receiptStore);
        assertNull(web3.eth_getTransactionReceipt(new TxHashParam(storedHash.toHexString())));
    }

    @Test
    void eth_getTransactionReceipt_blockMissingFromStore_returnsNull() {
        Keccak256 txHash = new Keccak256(TestUtils.generateBytes("missing-block-tx", 32));
        byte[] blockHash = TestUtils.generateBytes("missing-block", 32);

        Transaction tx = mockTypedTx(txHash, TransactionType.TYPE_1, "0x1");
        TransactionInfo info = new TransactionInfo(fourFieldReceipt(tx, 21_000L), blockHash, 0);

        Blockchain blockchain = mock(Blockchain.class);
        BlockStore blockStore = mock(BlockStore.class);
        when(blockStore.getBlockByHash(blockHash)).thenReturn(null);

        ReceiptStore receiptStore = mock(ReceiptStore.class);
        when(receiptStore.getInMainChain(txHash.getBytes(), blockStore)).thenReturn(Optional.of(info));

        Web3Impl web3 = createWeb3ForReceiptGasUsedTest(blockchain, blockStore, receiptStore);
        assertNull(web3.eth_getTransactionReceipt(new TxHashParam(txHash.toHexString())));
    }

    @Test
    void eth_getTransactionReceipt_legacyReceipt_doesNotOverrideGasUsed() {
        long storedGasUsed = 21_000L;
        Keccak256 txHash = new Keccak256(TestUtils.generateBytes("legacy-no-override", 32));
        byte[] blockHash = TestUtils.generateBytes("legacy-no-override-block", 32);

        Transaction tx = mockLegacyTx(txHash);
        TransactionInfo info = new TransactionInfo(legacyReceipt(tx, storedGasUsed), blockHash, 0);
        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, null, Collections.singletonList(tx), Collections.singletonList(info), txHash, info);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(txHash.toHexString()));
        assertNotNull(dto);
        assertEquals(HexUtils.toQuantityJsonHex(storedGasUsed), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_type2MidSublistWithEdges_usesPreviousCumulativeDelta() {
        long gas0 = 21_000L;
        long gas1 = 42_000L;
        long gas2 = 63_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("mid-sublist-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("mid-sublist-tx1", 32));
        Keccak256 hash2 = new Keccak256(TestUtils.generateBytes("mid-sublist-tx2", 32));
        byte[] blockHash = TestUtils.generateBytes("mid-sublist-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_2, "0x2");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_2, "0x2");
        Transaction tx2 = mockTypedTx(hash2, TransactionType.TYPE_2, "0x2");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, gas0), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, gas1), blockHash, 1);
        TransactionInfo info2 = new TransactionInfo(fourFieldReceipt(tx2, gas2), blockHash, 2);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[]{3}, Arrays.asList(tx0, tx1, tx2), Arrays.asList(info0, info1, info2),
                hash2, info2);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash2.toHexString()));
        assertNotNull(dto);
        assertEquals("0x2", dto.getType());
        assertEquals(HexUtils.toQuantityJsonHex(gas2 - gas1), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_type1BetweenMultipleEdges_isNotSublistStart() {
        long gas1 = 21_000L;
        long gas2 = 42_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("between-edges-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("between-edges-tx1", 32));
        Keccak256 hash2 = new Keccak256(TestUtils.generateBytes("between-edges-tx2", 32));
        byte[] blockHash = TestUtils.generateBytes("between-edges-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        Transaction tx2 = mockTypedTx(hash2, TransactionType.TYPE_1, "0x1");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, gas1), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, gas1), blockHash, 1);
        TransactionInfo info2 = new TransactionInfo(fourFieldReceipt(tx2, gas2), blockHash, 2);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[]{1, 3}, Arrays.asList(tx0, tx1, tx2), Arrays.asList(info0, info1, info2),
                hash2, info2);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash2.toHexString()));
        assertNotNull(dto);
        assertEquals(HexUtils.toQuantityJsonHex(gas2 - gas1), dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_equalCumulativesInSameSublist_doesNotInflateToCumulative() {
        long sameCumulative = 21_000L;
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("equal-cum-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("equal-cum-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("equal-cum-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");
        TransactionInfo info0 = new TransactionInfo(fourFieldReceipt(tx0, sameCumulative), blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, sameCumulative), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, new short[0], Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        // derived == 0: do not report the shared cumulative as this tx's gasUsed.
        assertEquals("0x0", dto.getGasUsed());
    }

    @Test
    void eth_getTransactionReceipt_precedingTxWithNullLogs_accumulatesZeroLogIndex() {
        Keccak256 hash0 = new Keccak256(TestUtils.generateBytes("null-logs-tx0", 32));
        Keccak256 hash1 = new Keccak256(TestUtils.generateBytes("null-logs-tx1", 32));
        byte[] blockHash = TestUtils.generateBytes("null-logs-block", 32);

        Transaction tx0 = mockTypedTx(hash0, TransactionType.TYPE_1, "0x1");
        Transaction tx1 = mockTypedTx(hash1, TransactionType.TYPE_1, "0x1");

        TransactionReceipt receipt0 = mock(TransactionReceipt.class);
        when(receipt0.getLogInfoList()).thenReturn(null);
        when(receipt0.getCumulativeGasLong()).thenReturn(21_000L);
        when(receipt0.getCumulativeGas()).thenReturn(new byte[]{0x52, 0x08});
        when(receipt0.getGasUsed()).thenReturn(new byte[0]);
        when(receipt0.getStatus()).thenReturn(new byte[]{0x01});
        when(receipt0.getTransaction()).thenReturn(tx0);
        when(receipt0.getBloomFilter()).thenReturn(new Bloom());

        TransactionInfo info0 = new TransactionInfo(receipt0, blockHash, 0);
        TransactionInfo info1 = new TransactionInfo(fourFieldReceipt(tx1, 42_000L), blockHash, 1);

        Web3Impl web3 = createWeb3ForTypedReceiptBlock(
                blockHash, null, Arrays.asList(tx0, tx1), Arrays.asList(info0, info1), hash1, info1);

        TransactionReceiptDTO dto = web3.eth_getTransactionReceipt(new TxHashParam(hash1.toHexString()));
        assertNotNull(dto);
        assertEquals(HexUtils.toQuantityJsonHex(21_000L), dto.getGasUsed());
    }

    @Test
    void eth_getBlockByNumber_returnsBaseEventInJsonResponse() {
        // given
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        // when
        createBlockWithBaseEvent(world, new byte[]{0x01, 0x02, 0x03});
        BlockResultDTO result = web3.eth_getBlockByNumber(new BlockIdentifierParam("latest"), false);

        // then
        assertNotNull(result.getBaseEvent());
        assertEquals("0x010203", result.getBaseEvent());
    }

    @Test
    void eth_getBlockByHash_returnsBaseEventInJsonResponse() {
        // given
        World world = new World();
        Web3Impl web3 = createWeb3(world);
        Block block = createBlockWithBaseEvent(world, new byte[]{0x04, 0x05, 0x06});
        String blockHash = block.getHashJsonString();

        // when
        BlockHashParam blockHashParam = new BlockHashParam(blockHash);
        BlockResultDTO result = web3.eth_getBlockByHash(blockHashParam, false);

        // then
        assertNotNull(result.getBaseEvent());
        assertEquals("0x040506", result.getBaseEvent());
    }

    @Test
    void eth_getBlockByNumber_returnsNullWhenBaseEventNotSet() {
        // given
        World world = new World();
        Web3Impl web3 = createWeb3(world);

        // when
        createBlockWithBaseEvent(world, new byte[0]);
        BlockResultDTO result = web3.eth_getBlockByNumber(new BlockIdentifierParam("latest"), false);

        // then
        assertNull(result.getBaseEvent());
    }

    private Web3Impl createWeb3ForReceiptGasUsedTest(
            Blockchain blockchain, BlockStore blockStore, ReceiptStore receiptStore) {
        Ethereum eth = mock(Ethereum.class);
        RepositoryLocator repositoryLocator = mock(RepositoryLocator.class);
        TransactionPool transactionPool = mock(TransactionPool.class);
        return createWeb3(
                eth, blockchain, repositoryLocator, transactionPool, blockStore,
                null, new SimpleConfigCapabilities(), receiptStore, signatureCache,
                Web3Mocks.getMockFlusher(), Web3Mocks.getMockNodeStopper()
        );
    }

    private Web3Impl createWeb3ForTypedReceiptBlock(
            byte[] blockHash,
            short[] edges,
            List<Transaction> txs,
            List<TransactionInfo> infos,
            Keccak256 queriedHash,
            TransactionInfo queriedInfo) {
        Block block = mockBlock(blockHash, edges, txs);
        Blockchain blockchain = mock(Blockchain.class);
        for (int i = 0; i < txs.size(); i++) {
            when(blockchain.getTransactionInfoByBlock(txs.get(i), blockHash)).thenReturn(infos.get(i));
        }
        BlockStore blockStore = mock(BlockStore.class);
        when(blockStore.getBlockByHash(blockHash)).thenReturn(block);
        ReceiptStore receiptStore = mock(ReceiptStore.class);
        when(receiptStore.getInMainChain(queriedHash.getBytes(), blockStore)).thenReturn(Optional.of(queriedInfo));
        return createWeb3ForReceiptGasUsedTest(blockchain, blockStore, receiptStore);
    }

    private static Block mockBlock(byte[] blockHash, short[] edges, List<Transaction> txs) {
        BlockHeader header = mock(BlockHeader.class);
        when(header.getTxExecutionSublistsEdges()).thenReturn(edges);
        Block block = mock(Block.class);
        when(block.getHash()).thenReturn(new Keccak256(blockHash));
        when(block.getNumber()).thenReturn(1L);
        when(block.getHeader()).thenReturn(header);
        when(block.getTransactionsList()).thenReturn(txs);
        return block;
    }

    private static Transaction mockTypedTx(Keccak256 hash, TransactionType type, String typeHex) {
        return mockTx(hash, TransactionTypePrefix.typed(type), typeHex);
    }

    private static Transaction mockLegacyTx(Keccak256 hash) {
        return mockTx(hash, TransactionTypePrefix.legacy(), "0x0");
    }

    private static Transaction mockTx(Keccak256 hash, TransactionTypePrefix prefix, String typeHex) {
        Transaction tx = mock(Transaction.class);
        when(tx.getHash()).thenReturn(hash);
        when(tx.getTypePrefix()).thenReturn(prefix);
        when(tx.getTypeAsHex()).thenReturn(typeHex);
        when(tx.getSender(any(SignatureCache.class))).thenReturn(RskAddress.nullAddress());
        when(tx.getReceiveAddress()).thenReturn(RskAddress.nullAddress());
        when(tx.getGasPrice()).thenReturn(Coin.valueOf(1));
        when(tx.effectiveGasPrice(any())).thenReturn(Coin.valueOf(1));
        when(tx.getContractAddress()).thenReturn(null);
        return tx;
    }

    private static TransactionReceipt fourFieldReceipt(Transaction tx, long cumulativeGas) {
        TransactionReceipt receipt = new TransactionReceipt();
        receipt.setStatus(new byte[]{0x01});
        receipt.setCumulativeGas(cumulativeGas);
        receipt.setGasUsed(new byte[0]);
        receipt.setLogInfoList(Collections.emptyList());
        receipt.setTransaction(tx);
        return receipt;
    }

    private static TransactionReceipt legacyReceipt(Transaction tx, long gasUsed) {
        TransactionReceipt receipt = new TransactionReceipt();
        receipt.setStatus(new byte[]{0x01});
        receipt.setCumulativeGas(gasUsed);
        receipt.setGasUsed(gasUsed);
        receipt.setLogInfoList(Collections.emptyList());
        receipt.setTransaction(tx);
        return receipt;
    }

    private Block createBlockWithBaseEvent(World world, byte[] baseEvent) {
        final Block genesis = world.getBlockChain().getBestBlock();

        // Create a block with baseEvent using BlockHeaderBuilder
        BlockHeaderBuilder headerBuilder = new BlockHeaderBuilder(config.getActivationConfig())
                .setParentHash(genesis.getHash().getBytes())
                .setUnclesHash(genesis.getUnclesHash())
                .setCoinbase(genesis.getCoinbase())
                .setStateRoot(genesis.getStateRoot())
                .setTxTrieRoot(genesis.getTxTrieRoot())
                .setReceiptTrieRoot(genesis.getReceiptsRoot())
                .setLogsBloom(genesis.getHeader().getLogsBloom())
                .setDifficulty(genesis.getDifficulty())
                .setNumber(genesis.getNumber() + 1)
                .setGasLimit(genesis.getGasLimit())
                .setGasUsed(genesis.getGasUsed())
                .setTimestamp(genesis.getTimestamp() + 1)
                .setExtraData(genesis.getExtraData())
                .setBitcoinMergedMiningHeader(genesis.getBitcoinMergedMiningHeader())
                .setBitcoinMergedMiningMerkleProof(genesis.getBitcoinMergedMiningMerkleProof())
                .setBitcoinMergedMiningCoinbaseTransaction(genesis.getBitcoinMergedMiningCoinbaseTransaction())
                .setMergedMiningForkDetectionData(genesis.getHeader().getMiningForkDetectionData())
                .setMinimumGasPrice(genesis.getMinimumGasPrice())
                .setUncleCount(genesis.getHeader().getUncleCount())
                .setBaseEvent(baseEvent);

        BlockHeader header = headerBuilder.build();
        Block block = new Block(header, Collections.emptyList(), Collections.emptyList(), false, true);

        assertEquals(ImportResult.IMPORTED_BEST, world.getBlockChain().tryToConnect(block));
        return block;
    }

    //Chain Param Object creations
    // Sends a raw JSON-RPC request through the server stack the node uses, with its error resolvers.
    private static JsonNode overJsonRpc(Web3Impl web3, String method, String params) throws IOException {
        ObjectMapper mapper = new ObjectMapper();
        JsonRpcCustomServer server = new JsonRpcCustomServer(web3, web3.getClass(), Collections.emptyList(), mapper);
        server.setErrorResolver(new MultipleErrorResolver(new RskErrorResolver(), AnnotationsErrorResolver.INSTANCE, DefaultErrorResolver.INSTANCE));
        String request = String.format("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"%s\",\"params\":%s}", method, params);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        server.handleRequest(new ByteArrayInputStream(request.getBytes(StandardCharsets.UTF_8)), out);
        return mapper.readTree(out.toByteArray());
    }

    private static String callArgsJson(CallArguments args) {
        return String.format("{\"from\": \"%s\", \"to\": \"%s\", \"data\": \"%s\"}", args.getFrom(), args.getTo(), args.getData());
    }

    private static String emptyCallArgsJson(CallArguments args) {
        return String.format("{\"from\": \"%s\", \"to\": \"%s\"}", args.getFrom(), args.getTo());
    }

    private class ChainParams {
        private final Web3Impl web3;
        private final String accountAddress;
        private final Block block;
        private CallArguments argsForCall; // for call tests could be null

        private ChainParams(World world, String accountAddress, Block block) {
            this.web3 = createWeb3(world);
            this.accountAddress = accountAddress;
            this.block = block;
        }

        private ChainParams(World world, String accountAddress, Block block, CallArguments argsForCall) {
            this(world, accountAddress, block);
            this.argsForCall = argsForCall;
        }
    }
}
