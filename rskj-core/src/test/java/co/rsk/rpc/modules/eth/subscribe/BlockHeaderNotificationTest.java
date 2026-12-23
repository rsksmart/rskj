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

package co.rsk.rpc.modules.eth.subscribe;

import co.rsk.blockchain.utils.BlockGenerator;
import co.rsk.core.Coin;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Block;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;


class BlockHeaderNotificationTest {

    private static ActivationConfig rskip546Active() {
        ActivationConfig activationConfig = mock(ActivationConfig.class);
        when(activationConfig.isActive(eq(ConsensusRule.RSKIP546), anyLong())).thenReturn(true);
        return activationConfig;
    }

    @Test
    void newHeadsNotification_carriesBaseFeePerGas() {
        Block block = new BlockGenerator().createBlock(12, 0);

        JsonNode json = new ObjectMapper().valueToTree(new BlockHeaderNotification(block, rskip546Active()));

        Assertions.assertTrue(json.has("baseFeePerGas"),
                "newHeads must carry baseFeePerGas like eth_getBlockByNumber");
    }

    @Test
    void baseFeePerGasIsTheBlocksMinimumGasPrice() {
        Block block = spy(new BlockGenerator().createBlock(12, 0));
        when(block.getMinimumGasPrice()).thenReturn(Coin.valueOf(10));

        Assertions.assertEquals("0xa", new BlockHeaderNotification(block, rskip546Active()).getBaseFeePerGas());
    }

    @Test
    void aHeaderWithoutAMinimumGasPriceReportsAZeroBaseFee() {
        Block block = spy(new BlockGenerator().createBlock(12, 0));
        when(block.getMinimumGasPrice()).thenReturn(null);

        Assertions.assertEquals("0x0", new BlockHeaderNotification(block, rskip546Active()).getBaseFeePerGas(),
                "an absent minimum gas price means a zero base fee, not an absent field");
    }

    @Test
    void baseFeePerGasIsOmittedBeforeRskip546() {
        Block block = new BlockGenerator().createBlock(12, 0);
        ActivationConfig notActive = mock(ActivationConfig.class);
        when(notActive.isActive(eq(ConsensusRule.RSKIP546), anyLong())).thenReturn(false);

        JsonNode json = new ObjectMapper().valueToTree(new BlockHeaderNotification(block, notActive));

        Assertions.assertFalse(json.has("baseFeePerGas"),
                "a pre-RSKIP546 header must not advertise EIP-1559 fields, as eth_getBlockBy* does not");
    }

    @Test
    void baseFeePerGasIsOmittedWithoutActivationContext() {
        Block block = new BlockGenerator().createBlock(12, 0);

        JsonNode json = new ObjectMapper().valueToTree(new BlockHeaderNotification(block, null));

        Assertions.assertFalse(json.has("baseFeePerGas"));
    }
}
