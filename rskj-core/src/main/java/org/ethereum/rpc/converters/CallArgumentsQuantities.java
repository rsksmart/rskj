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
package org.ethereum.rpc.converters;

import org.ethereum.rpc.CallArguments;

import java.util.List;
import java.util.function.Function;

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

/**
 * Checks the quantity fields of eth_call and eth_estimateGas arguments before they are converted.
 * Hex digits and decimal syntax are already checked when the request is parsed; this class adds the
 * rules that parsing leaves open: no quantity is negative or the bare prefix {@code 0x}.
 */
public final class CallArgumentsQuantities {

    private record Field(String name, Function<CallArguments, String> getter) {
    }

    /** Every quantity field of the call arguments, in request order. */
    private static final List<Field> FIELDS = List.of(
            new Field("gas", CallArguments::getGas),
            new Field("gasPrice", CallArguments::getGasPrice),
            new Field("maxPriorityFeePerGas", CallArguments::getMaxPriorityFeePerGas),
            new Field("maxFeePerGas", CallArguments::getMaxFeePerGas),
            new Field("gasLimit", CallArguments::getGasLimit),
            new Field("nonce", CallArguments::getNonce),
            new Field("chainId", CallArguments::getChainId),
            new Field("value", CallArguments::getValue),
            new Field("type", CallArguments::getType),
            new Field("rskSubtype", CallArguments::getRskSubtype)
    );

    private CallArgumentsQuantities() {
    }

    /**
     * Throws invalid params (-32602) for the first quantity field that is negative or holds only the
     * {@code 0x} prefix. Absent fields are skipped.
     */
    public static void requireWellFormed(CallArguments args) {
        for (Field field : FIELDS) {
            String value = field.getter().apply(args);
            if (value == null || value.isEmpty()) {
                continue;
            }
            if (value.startsWith("-")) {
                throw invalidParamError("Invalid param " + field.name() + ": negative quantity " + value);
            }
            if ("0x".equals(value)) {
                throw invalidParamError("Invalid param " + field.name() + ": empty hex quantity " + value);
            }
        }
    }
}
