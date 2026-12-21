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

package co.rsk.rpc.modules.eth.subscribe;

import com.fasterxml.jackson.annotation.JsonInclude;
import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.ethereum.core.Block;

import co.rsk.core.Coin;
import co.rsk.util.HexUtils;

import javax.annotation.Nullable;
/**
 * The block header DTO for JSON serialization purposes.
 */
public class BlockHeaderNotification implements EthSubscriptionNotificationDTO {

    //Defensive: only a decoded header can omit the minimum gas price. A built one defaults to zero.
    private static final String ZERO_BASE_FEE_PER_GAS = "0x0";

    private final String difficulty;
    private final String extraData;
    private final String gasLimit;
    private final String gasUsed;
    private final String logsBloom;
    private final String miner;
    private final String number;
    private final String parentHash;
    private final String receiptsRoot;
    private final String sha3Uncles;
    private final String stateRoot;
    private final String timestamp;
    private final String transactionsRoot;
    private final String hash;
    private final String baseEvent;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final String baseFeePerGas;


    public BlockHeaderNotification(Block block, @Nullable ActivationConfig activationConfig) {
        difficulty = HexUtils.toQuantityJsonHex(block.getDifficulty().getBytes());
        extraData = HexUtils.toUnformattedJsonHex(block.getExtraData());
        gasLimit = HexUtils.toQuantityJsonHex(block.getGasLimit());
        gasUsed = HexUtils.toQuantityJsonHex(block.getGasUsed());
        logsBloom = HexUtils.toJsonHex(block.getLogBloom());
        miner = HexUtils.toJsonHex(block.getCoinbase().getBytes());
        number = HexUtils.toQuantityJsonHex(block.getNumber());
        parentHash = block.getParentHashJsonString();
        receiptsRoot = HexUtils.toJsonHex(block.getReceiptsRoot());
        sha3Uncles = HexUtils.toJsonHex(block.getUnclesHash());
        stateRoot = HexUtils.toJsonHex(block.getStateRoot());
        timestamp = HexUtils.toQuantityJsonHex(block.getTimestamp());
        transactionsRoot = HexUtils.toJsonHex(block.getTxTrieRoot());
        hash = block.getHashJsonString();
        baseEvent = HexUtils.toJsonHex(block.getHeader().getBaseEvent());
        baseFeePerGas = isRskip546Active(block, activationConfig) ? baseFeePerGasOf(block.getMinimumGasPrice()) : null;
    }

    private static boolean isRskip546Active(Block block, @Nullable ActivationConfig activationConfig) {
        return activationConfig != null && activationConfig.isActive(ConsensusRule.RSKIP546, block.getNumber());
    }

    private static String baseFeePerGasOf(Coin minimumGasPrice) {
        return minimumGasPrice == null ? ZERO_BASE_FEE_PER_GAS : HexUtils.toQuantityJsonHex(minimumGasPrice.getBytes());
    }

    public String getDifficulty() {
        return difficulty;
    }

    public String getExtraData() {
        return extraData;
    }

    public String getGasLimit() {
        return gasLimit;
    }

    public String getGasUsed() {
        return gasUsed;
    }

    public String getLogsBloom() {
        return logsBloom;
    }

    public String getMiner() {
        return miner;
    }

    public String getNumber() {
        return number;
    }

    public String getParentHash() {
        return parentHash;
    }

    public String getReceiptsRoot() {
        return receiptsRoot;
    }

    public String getSha3Uncles() {
        return sha3Uncles;
    }

    public String getStateRoot() {
        return stateRoot;
    }

    public String getTimestamp() {
        return timestamp;
    }

    public String getTransactionsRoot() {
        return transactionsRoot;
    }

    public String getHash() {
        return hash;
    }

    public String getBaseEvent() {
        return baseEvent;
    }

    public String getBaseFeePerGas() {
        return baseFeePerGas;
    }
}
