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

package co.rsk.net.handler.txvalidator;

import co.rsk.core.Coin;
import co.rsk.net.TransactionValidationResult;
import org.ethereum.core.AccountState;
import org.ethereum.core.Transaction;

import javax.annotation.Nullable;
import java.math.BigInteger;

/**
 * Created by maty on 06/03/17.
 */
public class TxValidatorMinimuGasPriceValidator implements TxValidatorStep {

    /**
     * Rejects a transaction that pays less per unit of gas than the block it would run in asks for. Reading the
     * ceiling is enough: a transaction carrying fee caps pays {@code min(maxFeePerGas, minimumGasPrice + tip)},
     * and since the tip cannot be negative, that price falls under the floor exactly when maxFeePerGas does.
     * {@link co.rsk.validators.TxsMinGasPriceRule} checks the same thing on an assembled block, the same way.
     */
    @Override
    public TransactionValidationResult validate(Transaction tx, @Nullable AccountState state, BigInteger gasLimit, Coin minimumGasPrice, long bestBlockNumber, boolean isFreeTx) {
        if (tx.getGasPrice().compareTo(minimumGasPrice) >= 0) {
            return TransactionValidationResult.ok();
        }

        return TransactionValidationResult.withError(reasonFor(tx));
    }

    private static String reasonFor(Transaction tx) {
        if (tx.getMaxFeePerGas() != null) {
            return "transaction's maxFeePerGas lower than block's minimum gas price";
        }

        return "transaction's gas price lower than block's minimum";
    }
}
