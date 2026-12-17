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
package co.rsk.net;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.blockchain.utils.BlockMiner;
import co.rsk.core.Coin;
import co.rsk.net.messages.BlockMessage;
import co.rsk.net.messages.MessageVisitor;
import co.rsk.net.sync.SnapProcessor;
import co.rsk.remasc.RemascTransaction;
import co.rsk.scoring.EventType;
import co.rsk.scoring.PeerScoringManager;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.Block;
import org.ethereum.core.Rskip545TestSupport;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.crypto.ECKey;
import org.ethereum.net.server.ChannelManager;
import org.ethereum.util.RskTestContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.math.BigInteger;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * A block that carries a typed transaction before its activation is invalid. With fast block propagation, the
 * node must reject such a block before it relays it, and must punish the peer that sent it at once. The node
 * under test is built by {@link RskTestContext}, so the validators are the ones the node uses in production.
 */
class TypedTxBlockAdmissionTest {

    // Height of the block under test: typed transactions that activate at ACTIVE are active for it, at INACTIVE not
    private static final long BLOCK_HEIGHT = 1L;
    private static final long ACTIVE = BLOCK_HEIGHT;
    private static final long INACTIVE = BLOCK_HEIGHT + 1;

    private static final ECKey SENDER_KEY = ECKey.fromPrivate(BigInteger.valueOf(1_000_001L));
    private static final ECKey AUTHORITY_KEY = ECKey.fromPrivate(BigInteger.valueOf(1_000_002L));

    @TempDir
    Path tempDir;

    private RskTestContext context;

    private final PeerScoringManager peerScoringManager = mock(PeerScoringManager.class);
    private final ChannelManager channelManager = mock(ChannelManager.class);
    private final Peer peer = mock(Peer.class);
    private final NodeID peerNodeId = new NodeID(new byte[]{0x01});
    private final InetAddress peerAddress = InetAddress.getLoopbackAddress();

    @AfterEach
    void tearDown() {
        context.close();
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void apply_typedTxBlockBeforeActivation_shouldPunishSenderAndNotRelay(TransactionType type) {
        // Arrange
        startNodeWithTypedTxsActivatingAt(INACTIVE);
        Block block = minedChildOfGenesisWith(typedTx(type));
        MessageVisitor visitor = messageVisitorForPeer();

        // Act
        visitor.apply(new BlockMessage(block));

        // Assert
        verify(peerScoringManager, times(1)).recordEvent(peerNodeId, peerAddress, EventType.INVALID_BLOCK,
                "Invalid block {} {} at {}", BLOCK_HEIGHT, block.getPrintableHash(), MessageVisitor.class);
        verifyNoMoreInteractions(peerScoringManager);
        verify(channelManager, never()).broadcastBlockHash(any(), any());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void apply_typedTxBlockAtActivation_shouldCreditSenderAndRelay(TransactionType type) {
        // Arrange
        startNodeWithTypedTxsActivatingAt(ACTIVE);
        Block block = minedChildOfGenesisWith(typedTx(type));
        MessageVisitor visitor = messageVisitorForPeer();

        // Act
        visitor.apply(new BlockMessage(block));

        // Assert
        verify(peerScoringManager, times(1)).recordEvent(peerNodeId, peerAddress, EventType.VALID_BLOCK,
                "Valid block {} {} at {}", BLOCK_HEIGHT, block.getPrintableHash(), MessageVisitor.class);
        verifyNoMoreInteractions(peerScoringManager);
        verify(channelManager, times(1)).broadcastBlockHash(any(), any());
    }

    @Test
    void apply_legacyTxBlockBeforeActivation_shouldCreditSenderAndRelay() {
        // Arrange
        startNodeWithTypedTxsActivatingAt(INACTIVE);
        Block block = minedChildOfGenesisWith(legacyTx());
        MessageVisitor visitor = messageVisitorForPeer();

        // Act
        visitor.apply(new BlockMessage(block));

        // Assert
        verify(peerScoringManager, times(1)).recordEvent(peerNodeId, peerAddress, EventType.VALID_BLOCK,
                "Valid block {} {} at {}", BLOCK_HEIGHT, block.getPrintableHash(), MessageVisitor.class);
        verifyNoMoreInteractions(peerScoringManager);
        verify(channelManager, times(1)).broadcastBlockHash(any(), any());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void blockValidationRule_typedTxBlockBeforeActivation_shouldReject(TransactionType type) {
        // Arrange
        startNodeWithTypedTxsActivatingAt(INACTIVE);
        Block block = minedChildOfGenesisWith(typedTx(type));

        // Act
        boolean isValid = context.getBlockValidationRule().isValid(block);

        // Assert
        assertFalse(isValid);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = TransactionType.class, names = {"TYPE_1", "TYPE_2", "TYPE_4"})
    void blockValidationRule_typedTxBlockAtActivation_shouldAccept(TransactionType type) {
        // Arrange
        startNodeWithTypedTxsActivatingAt(ACTIVE);
        Block block = minedChildOfGenesisWith(typedTx(type));

        // Act
        boolean isValid = context.getBlockValidationRule().isValid(block);

        // Assert
        assertTrue(isValid);
    }

    @Test
    void blockValidationRule_legacyTxBlockBeforeActivation_shouldAccept() {
        // Arrange
        startNodeWithTypedTxsActivatingAt(INACTIVE);
        Block block = minedChildOfGenesisWith(legacyTx());

        // Act
        boolean isValid = context.getBlockValidationRule().isValid(block);

        // Assert
        assertTrue(isValid);
    }

    /**
     * Starts a regtest node whose typed transactions (the cardamom1000 upgrade) activate at the given height.
     * Fast block propagation is on, as by default, so a received block goes through the relay validator.
     */
    private void startNodeWithTypedTxsActivatingAt(long activationHeight) {
        context = new RskTestContext(tempDir, "--regtest",
                "-Xpeer.fastBlockPropagation=true",
                "-Xblockchain.config.hardforkActivationHeights.cardamom1000=" + activationHeight);
    }

    private MessageVisitor messageVisitorForPeer() {
        when(peer.getPeerNodeID()).thenReturn(peerNodeId);
        when(peer.getAddress()).thenReturn(peerAddress);

        return new MessageVisitor(
                context.getRskSystemProperties(),
                context.getNodeBlockProcessor(),
                mock(SyncProcessor.class),
                mock(SnapProcessor.class),
                mock(TransactionGateway.class),
                peerScoringManager,
                channelManager,
                peer);
    }

    /**
     * Builds and mines a child of genesis that holds the given transaction and the Remasc transaction, in the
     * form a peer sends it.
     */
    private Block minedChildOfGenesisWith(Transaction tx) {
        Block genesis = context.getBlockchain().getBestBlock();
        ActivationConfig activationConfig = context.getRskSystemProperties().getActivationConfig();
        BlockGenerator blockGenerator = new BlockGenerator(context.getRskSystemProperties().getNetworkConstants(), activationConfig);

        Block block = blockGenerator.createChildBlock(genesis, List.of(tx, new RemascTransaction(BLOCK_HEIGHT)), genesis.getStateRoot());
        Block minedBlock = new BlockMiner(activationConfig).mineBlock(receivedFromTheWire(block));

        assertEquals(BLOCK_HEIGHT, minedBlock.getNumber());
        return receivedFromTheWire(minedBlock);
    }

    private Block receivedFromTheWire(Block block) {
        return context.getBlockFactory().decodeBlock(block.getEncoded());
    }

    private static Transaction legacyTx() {
        Transaction tx = Transaction.builder()
                .chainId(Rskip545TestSupport.REGTEST_CHAIN_ID)
                .nonce(BigInteger.ZERO)
                .gasPrice(Coin.valueOf(10))
                .gasLimit(BigInteger.valueOf(21_000))
                .receiveAddress(Rskip545TestSupport.DEFAULT_RECEIVER)
                .value(Coin.ZERO)
                .build();
        tx.sign(SENDER_KEY.getPrivKeyBytes());
        return tx;
    }

    private static Transaction typedTx(TransactionType type) {
        return Rskip545TestSupport.signedTypedTransaction(type, SENDER_KEY, AUTHORITY_KEY);
    }
}
