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

package org.ethereum.rpc.converters;

import co.rsk.core.RskAddress;
import co.rsk.util.HexUtils;
import org.bouncycastle.util.BigIntegers;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.TransactionInput;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.core.transaction.parser.util.AuthorizationListCodec;
import org.ethereum.core.transaction.parser.util.Rskip546FeeValidation;
import org.ethereum.rpc.CallArguments;
import org.ethereum.util.ByteUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Function;

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

/**
 * Created by martin.medina on 3/7/17.
 */
public class CallArgumentsToByteArray {
    private static final Logger LOGGER = LoggerFactory.getLogger(CallArgumentsToByteArray.class); //NOSONAR

    private record QuantityField(String name, Function<CallArguments, String> getter) {
    }

    /** Every quantity field of the call arguments, in request order. */
    private static final List<QuantityField> QUANTITY_FIELDS = List.of(
            new QuantityField("gas", CallArguments::getGas),
            new QuantityField("gasPrice", CallArguments::getGasPrice),
            new QuantityField("maxPriorityFeePerGas", CallArguments::getMaxPriorityFeePerGas),
            new QuantityField("maxFeePerGas", CallArguments::getMaxFeePerGas),
            new QuantityField("gasLimit", CallArguments::getGasLimit),
            new QuantityField("nonce", CallArguments::getNonce),
            new QuantityField("chainId", CallArguments::getChainId),
            new QuantityField("value", CallArguments::getValue),
            new QuantityField("type", CallArguments::getType),
            new QuantityField("rskSubtype", CallArguments::getRskSubtype)
    );

    private final CallArguments args;

    /**
     * Throws invalid params (-32602) if a quantity field is negative or holds only the {@code 0x}
     * prefix. Hex digits and decimal syntax are already checked when the request is parsed.
     */
    public CallArgumentsToByteArray(CallArguments args) {
        requireWellFormedQuantities(args);
        this.args = args;
    }

    private static void requireWellFormedQuantities(CallArguments args) {
        for (QuantityField field : QUANTITY_FIELDS) {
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

    public byte[] getGasPrice() {
        // For calls with fee caps (no gasPrice) this is the price at a zero base fee, as there is no block here to take
        // one from: min(maxFeePerGas, 0 + maxPriorityFeePerGas). ReversibleTransactionExecutor uses the caps instead.
        // We always go through BigInteger + BigIntegers.asUnsignedByteArray so every branch produces
        // bytes in the same canonical unsigned form — mixing this with strHexOrStrNumberToByteArray
        // can yield different leading-zero/length encodings for the same numeric value.
        BigInteger price = effectiveGasPrice();
        return price == null ? new byte[]{0} : BigIntegers.asUnsignedByteArray(price);
    }

    private BigInteger effectiveGasPrice() {
        boolean hasGasPrice = args.hasGasPrice();
        boolean hasMaxFee = args.hasMaxFeePerGas();
        boolean hasMaxPriority = args.hasMaxPriorityFeePerGas();

        Rskip546FeeValidation.rejectGasPriceWithFeeCaps(args);
        if (hasGasPrice) {
            return HexUtils.strHexOrStrNumberToBigInteger(args.getGasPrice());
        }

        if (hasMaxFee || hasMaxPriority) {
            if (!hasMaxPriority) {
                throw invalidParamError(Rskip546FeeValidation.ERR_MAX_FEE_REQUIRES_PRIORITY);
            }
            if (!hasMaxFee) {
                throw invalidParamError(Rskip546FeeValidation.ERR_PRIORITY_REQUIRES_MAX_FEE);
            }
            BigInteger maxFee = HexUtils.strHexOrStrNumberToBigInteger(args.getMaxFeePerGas());
            BigInteger maxPriority = HexUtils.strHexOrStrNumberToBigInteger(args.getMaxPriorityFeePerGas());
            Rskip546FeeValidation.requireFeeCapRelationshipInvalidParam(maxPriority, maxFee);
            return maxPriority.min(maxFee);
        }
        return null;
    }

    public byte[] getGasLimit() {
        // maxGasLimit value is 100000000000000
        String maxGasLimit = "0x5AF3107A4000";
        byte[] gasLimit = HexUtils.strHexOrStrNumberToByteArray(maxGasLimit);
        if (args.getGas() != null && args.getGas().length() != 0) {
            gasLimit = HexUtils.strHexOrStrNumberToByteArray(args.getGas());
        }

        return gasLimit;
    }

    public byte[] getToAddress() {
        byte[] toAddress = null;
        if (args.getTo() != null) {
            toAddress = HexUtils.strHexOrStrNumberToByteArray(args.getTo());
        }

        return toAddress;
    }

    public byte[] getValue() {
        byte[] value = new byte[] { 0 };
        if (args.getValue() != null && args.getValue().length() != 0) {
            value = HexUtils.strHexOrStrNumberToByteArray(args.getValue());
        }

        return value;
    }

    public byte[] getData() {
        byte[] data = null;

        if (args.getData() != null && args.getData().length() != 0) {
            data = HexUtils.strHexOrStrNumberToByteArray(args.getData());
        }

        return data;
    }

    public RskAddress getFromAddress() {
        if (args.getFrom() == null || args.getFrom().isEmpty()) {

            return RskAddress.nullAddress();
        }

        return new RskAddress(HexUtils.strHexOrStrNumberToByteArray(args.getFrom()));
    }

    public List<SetCodeAuthorization> getAuthorizationList() {
        List<CallArguments.AuthorizationListEntry> entries = args.getAuthorizationList();
        return entries == null ? List.of() : AuthorizationListCodec.parseFromCallArguments(entries);
    }

    public TransactionType resolveType() {
        return TransactionInput.typeImpliedBy(args);
    }

    public byte[] getAccessListBytes() {
        return AccessListCodec.encodeAccessList(args.getAccessList());
    }


    public byte[] getMaxPriorityFeePerGasBytes() {
        return args.hasMaxPriorityFeePerGas() ? HexUtils.strHexOrStrNumberToByteArray(args.getMaxPriorityFeePerGas()) : null;
    }


    public byte[] getMaxFeePerGasBytes() {
        return args.hasMaxFeePerGas() ? HexUtils.strHexOrStrNumberToByteArray(args.getMaxFeePerGas()) : null;
    }


    public byte getChainId(TransactionType type, byte nodeChainId) {
        String hex = args.getChainId();
        if (hex == null || hex.isEmpty()) {
            return nodeChainId;
        }
        byte chainId = TransactionInput.parseExplicitChainId(hex, type.isTyped());
        boolean unprotectedLegacy = type.isLegacy() && chainId == 0;
        if (chainId != nodeChainId && !unprotectedLegacy) {
            throw invalidParamError("Invalid chainId: " + hex + ", the node's chain id is " + Byte.toUnsignedInt(nodeChainId));
        }
        return chainId;
    }

    /**
     * Returns the call's gas limit, capped at {@code gasCap} when the cap is positive. The gas is read as
     * an unsigned number of any width, so a value that does not fit in a signed long is still capped.
     */
    public byte[] gasLimitForCall(long gasCap) {
        byte[] gasLimitBytes = this.getGasLimit();

        if (gasCap <= 0) {
            return gasLimitBytes;
        }

        BigInteger gasLimit = new BigInteger(1, gasLimitBytes);
        if (gasLimit.compareTo(BigInteger.valueOf(gasCap)) > 0) {
            LOGGER.debug("provided gasLimit ({}) exceeds the gas cap," +
                    " using the gas cap ({})", gasLimit, gasCap);
            return ByteUtil.longToBytes(gasCap);
        }

        return gasLimitBytes;
    }
}
