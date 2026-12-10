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

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

/**
 * Created by martin.medina on 3/7/17.
 */
public class CallArgumentsToByteArray {
    private static final Logger LOGGER = LoggerFactory.getLogger(CallArgumentsToByteArray.class); //NOSONAR

    private final CallArguments args;

    public CallArgumentsToByteArray(CallArguments args) {
        this.args = args;
    }

    public byte[] getGasPrice() {
        // Per RSKIP-546: for EIP-1559 calls (no gasPrice), the effective gas price is
        // min(maxPriorityFeePerGas, maxFeePerGas) since RSK has no base fee (baseFeePerGas = 0).
        // We always go through BigInteger + BigIntegers.asUnsignedByteArray so every branch produces
        // bytes in the same canonical unsigned form — mixing this with strHexOrStrNumberToByteArray
        // can yield different leading-zero/length encodings for the same numeric value.
        BigInteger price = effectiveGasPrice();
        return price == null ? new byte[]{0} : BigIntegers.asUnsignedByteArray(price);
    }

    private BigInteger effectiveGasPrice() {
        boolean hasGasPrice = !isAbsent(args.getGasPrice());
        boolean hasMaxFee = !isAbsent(args.getMaxFeePerGas());
        boolean hasMaxPriority = !isAbsent(args.getMaxPriorityFeePerGas());

        if (hasGasPrice && (hasMaxFee || hasMaxPriority)) {
            throw invalidParamError(Rskip546FeeValidation.ERR_GAS_PRICE_WITH_FEE_CAPS);
        }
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

    private static boolean isAbsent(String value) {
        return value == null || value.isEmpty();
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
        if (args.getAuthorizationList() != null) {
            return TransactionType.TYPE_4;
        }
        if (!isAbsent(args.getMaxFeePerGas()) || !isAbsent(args.getMaxPriorityFeePerGas())) {
            return TransactionType.TYPE_2;
        }
        if (args.getAccessList() != null) {
            return TransactionType.TYPE_1;
        }
        return TransactionType.LEGACY;
    }

    public byte[] getAccessListBytes() {
        return AccessListCodec.encodeAccessList(args.getAccessList());
    }


    public byte[] getMaxPriorityFeePerGasBytes() {
        return isAbsent(args.getMaxPriorityFeePerGas()) ? null : HexUtils.strHexOrStrNumberToByteArray(args.getMaxPriorityFeePerGas());
    }


    public byte[] getMaxFeePerGasBytes() {
        return isAbsent(args.getMaxFeePerGas()) ? null : HexUtils.strHexOrStrNumberToByteArray(args.getMaxFeePerGas());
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
            LOGGER.warn("provided gasLimit ({}) exceeds the gas cap," +
                    " using the gas cap ({})", gasLimit, gasCap);
            return ByteUtil.longToBytes(gasCap);
        }

        return gasLimitBytes;
    }
}
