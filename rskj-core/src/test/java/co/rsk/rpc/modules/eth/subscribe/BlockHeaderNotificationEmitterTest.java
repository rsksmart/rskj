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
package co.rsk.rpc.modules.eth.subscribe;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.rpc.JacksonBasedRpcSerializer;
import co.rsk.rpc.JsonRpcSerializer;
import co.rsk.util.HexUtils;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.netty.channel.Channel;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.config.blockchain.upgrades.NetworkUpgrade;
import org.ethereum.core.Block;
import org.ethereum.facade.Ethereum;
import org.ethereum.listener.EthereumListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.EnumMap;
import java.util.Map;

import static org.hamcrest.Matchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.*;

class BlockHeaderNotificationEmitterTest {
    private static final Block TEST_BLOCK = new BlockGenerator().createBlock(12, 0);

    private BlockHeaderNotificationEmitter emitter;
    private EthereumListener listener;
    private JsonRpcSerializer serializer;

    @BeforeEach
    void setUp() {
        Ethereum ethereum = mock(Ethereum.class);
        serializer = mock(JsonRpcSerializer.class);
        emitter = new BlockHeaderNotificationEmitter(ethereum, serializer, null);

        ArgumentCaptor<EthereumListener> listenerCaptor = ArgumentCaptor.forClass(EthereumListener.class);
        verify(ethereum).addListener(listenerCaptor.capture());
        listener = listenerCaptor.getValue();
    }

    @Test
    void ethereumOnBlockEventTriggersMessageToChannel() throws JsonProcessingException {
        SubscriptionId subscriptionId = mock(SubscriptionId.class);
        Channel channel = mock(Channel.class);
        emitter.subscribe(subscriptionId, channel);
        when(serializer.serializeMessage(any()))
                .thenReturn("serialized");

        listener.onBlock(TEST_BLOCK, null);

        verify(channel).writeAndFlush(new TextWebSocketFrame("serialized"));
    }

    @Test
    void unsubscribeSucceedsForExistingSubscriptionId() {
        SubscriptionId subscriptionId = mock(SubscriptionId.class);
        Channel channel = mock(Channel.class);
        emitter.subscribe(subscriptionId, channel);

        assertThat(emitter.unsubscribe(new SubscriptionId()), is(false));
        assertThat(emitter.unsubscribe(subscriptionId), is(true));
    }

    @Test
    void unsubscribeChannelThenNothingIsEmitted() {
        SubscriptionId subscriptionId = mock(SubscriptionId.class);
        Channel channel = mock(Channel.class);
        emitter.subscribe(subscriptionId, channel);

        emitter.unsubscribe(channel);

        listener.onBlock(TEST_BLOCK, null);
        verifyNoMoreInteractions(channel);
    }

    @Test
    void theHeaderSentCarriesBaseFeePerGasFromTheRskip546ActivationBlockOn() throws JsonProcessingException {
        long activationHeight = 12;
        Block lastBlockBefore = new BlockGenerator().createBlock(activationHeight - 1, 0);
        Block activationBlock = new BlockGenerator().createBlock(activationHeight, 0);

        JsonNode before = headerSentFor(lastBlockBefore, rskip546ActiveFrom(activationHeight));
        JsonNode after = headerSentFor(activationBlock, rskip546ActiveFrom(activationHeight));

        assertFalse(before.has("baseFeePerGas"));
        assertEquals(HexUtils.toQuantityJsonHex(activationBlock.getMinimumGasPrice().getBytes()),
                after.get("baseFeePerGas").asText());
    }

    private static JsonNode headerSentFor(Block block, ActivationConfig activationConfig) throws JsonProcessingException {
        Ethereum ethereum = mock(Ethereum.class);
        BlockHeaderNotificationEmitter emitter =
                new BlockHeaderNotificationEmitter(ethereum, new JacksonBasedRpcSerializer(), activationConfig);
        ArgumentCaptor<EthereumListener> listenerCaptor = ArgumentCaptor.forClass(EthereumListener.class);
        verify(ethereum).addListener(listenerCaptor.capture());
        Channel channel = mock(Channel.class);
        emitter.subscribe(new SubscriptionId(), channel);

        listenerCaptor.getValue().onBlock(block, null);

        ArgumentCaptor<TextWebSocketFrame> frameCaptor = ArgumentCaptor.forClass(TextWebSocketFrame.class);
        verify(channel).writeAndFlush(frameCaptor.capture());
        return new ObjectMapper().readTree(frameCaptor.getValue().text()).get("params").get("result");
    }

    private static ActivationConfig rskip546ActiveFrom(long height) {
        Map<ConsensusRule, Long> heights = new EnumMap<>(ConsensusRule.class);
        for (ConsensusRule rule : ConsensusRule.values()) {
            heights.put(rule, 0L);
        }
        heights.put(ConsensusRule.RSKIP546, height);
        return new ActivationConfig(heights, new EnumMap<>(NetworkUpgrade.class));
    }
}
