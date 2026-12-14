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
package org.ethereum.core.transaction.parser.util;

import co.rsk.core.Coin;
import org.ethereum.rpc.CallArguments;

import java.math.BigInteger;

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

/**
 * Shared RSKIP-546 fee-field rules for typed-tx parsers and eth_call / eth_estimateGas.
 */
public final class Rskip546FeeValidation {

    public static final String ERR_PRIORITY_REQUIRES_MAX_FEE = "maxPriorityFeePerGas requires maxFeePerGas";
    public static final String ERR_MAX_FEE_REQUIRES_PRIORITY = "maxFeePerGas requires maxPriorityFeePerGas";
    public static final String ERR_GAS_PRICE_WITH_FEE_CAPS = "both gasPrice and (maxFeePerGas or maxPriorityFeePerGas) specified";

    private Rskip546FeeValidation() {}

    /** Rejects a JSON-RPC request that sets gasPrice together with either fee cap. Empty strings count as absent. */
    public static void rejectGasPriceWithFeeCaps(CallArguments args) {
        if (isPresent(args.getGasPrice())
                && (isPresent(args.getMaxFeePerGas()) || isPresent(args.getMaxPriorityFeePerGas()))) {
            throw invalidParamError(ERR_GAS_PRICE_WITH_FEE_CAPS);
        }
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isEmpty();
    }

    public static String feeCapExceededMessage(Object maxPriorityFeePerGas, Object maxFeePerGas) {
        return "maxPriorityFeePerGas (" + maxPriorityFeePerGas + ") must not exceed maxFeePerGas (" + maxFeePerGas + ")";
    }

    /**
     * Rejects maxPriorityFeePerGas > maxFeePerGas. Used by Type 2 / Type 4 parsers (RLP and call-args ingress).
     */
    public static void requireFeeCapRelationship(Coin maxPriorityFeePerGas, Coin maxFeePerGas) {
        if (maxPriorityFeePerGas.compareTo(maxFeePerGas) > 0) {
            throw new IllegalArgumentException(feeCapExceededMessage(maxPriorityFeePerGas, maxFeePerGas));
        }
    }

    /**
     * Rejects maxPriorityFeePerGas >  maxFeePerGas. Used by eth_call / eth_estimateGas.
     */
    public static void requireFeeCapRelationshipInvalidParam(BigInteger maxPriorityFeePerGas, BigInteger maxFeePerGas) {
        if (maxPriorityFeePerGas.compareTo(maxFeePerGas) > 0) {
            throw invalidParamError(feeCapExceededMessage(maxPriorityFeePerGas, maxFeePerGas));
        }
    }
}
