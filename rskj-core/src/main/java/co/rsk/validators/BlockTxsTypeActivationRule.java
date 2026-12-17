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
package co.rsk.validators;

import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.core.Block;
import org.ethereum.core.Transaction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Validates that the type of every transaction in the block is active at the block's height.
 *
 * <p>Block execution already rejects such a block: {@link org.ethereum.core.TransactionExecutor} runs the same
 * check, on the same block height, as its first validity check. This rule runs that check before execution, so
 * the node rejects the block before it relays it. It rejects no block that execution accepts.
 */
public class BlockTxsTypeActivationRule implements BlockValidationRule {

    private static final Logger logger = LoggerFactory.getLogger("blockvalidator");

    private final ActivationConfig activationConfig;

    public BlockTxsTypeActivationRule(ActivationConfig activationConfig) {
        this.activationConfig = Objects.requireNonNull(activationConfig);
    }

    @Override
    public boolean isValid(Block block) {
        ActivationConfig.ForBlock activations = activationConfig.forBlock(block.getNumber());

        for (Transaction tx : block.getTransactionsList()) {
            if (tx.isTypedTransactionNotAllowed(activations)) {
                logger.warn("Transaction type {} is not active at block {} {}, tx {}",
                        tx.getTypePrefix(), block.getNumber(), block.getPrintableHash(), tx.getHash());
                return false;
            }
        }

        return true;
    }
}
