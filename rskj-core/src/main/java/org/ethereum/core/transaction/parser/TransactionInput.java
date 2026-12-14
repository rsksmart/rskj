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
package org.ethereum.core.transaction.parser;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.util.HexUtils;
import org.ethereum.core.TransactionTypePrefix;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AccessListCodec;
import org.ethereum.core.transaction.parser.util.AuthorizationListCodec;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;
import org.ethereum.core.transaction.parser.util.Rskip546FeeValidation;
import org.ethereum.rpc.CallArguments;
import org.ethereum.rpc.exception.RskJsonRpcRequestException;
import org.ethereum.util.ByteUtil;
import org.ethereum.vm.GasCost;

import javax.annotation.Nullable;
import java.math.BigInteger;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Supplier;

import static org.ethereum.rpc.exception.RskJsonRpcRequestException.invalidParamError;

/**
 * Structured transaction input for parser ingress from JSON-RPC call arguments or the transaction builder.
 * Raw byte ingress decodes to {@link org.ethereum.util.RLPList} and bypasses this type.
 */
public final class TransactionInput {

    private static final BigInteger DEFAULT_GAS_LIMIT = BigInteger.valueOf(GasCost.TRANSACTION_DEFAULT);
    private static final String ERR_INVALID_CHAIN_ID = "Invalid chainId: ";
    private static final String ERR_GAS_PRICE_WITH_AUTHORIZATION_LIST = "both gasPrice and authorizationList specified";

    private final TransactionTypePrefix typePrefix;
    @Nullable
    private final byte[] nonce;
    @Nullable
    private final Coin gasPrice;
    @Nullable
    private final Coin maxPriorityFeePerGas;
    @Nullable
    private final Coin maxFeePerGas;
    @Nullable
    private final byte[] gasLimit;
    @Nullable
    private final RskAddress receiveAddress;
    @Nullable
    private final Coin value;
    @Nullable
    private final byte[] data;
    @Nullable
    private final Byte chainId;
    @Nullable
    private final byte[] accessListBytes;
    @Nullable
    private final List<SetCodeAuthorization> authorizationList;

    private TransactionInput(
            TransactionTypePrefix typePrefix,
            @Nullable byte[] nonce,
            @Nullable Coin gasPrice,
            @Nullable Coin maxPriorityFeePerGas,
            @Nullable Coin maxFeePerGas,
            @Nullable byte[] gasLimit,
            @Nullable RskAddress receiveAddress,
            @Nullable Coin value,
            @Nullable byte[] data,
            @Nullable Byte chainId,
            @Nullable byte[] accessListBytes,
            @Nullable List<SetCodeAuthorization> authorizationList
    ) {
        this.typePrefix = Objects.requireNonNull(typePrefix, "typePrefix");
        this.nonce = ByteUtil.cloneBytes(nonce);
        this.gasPrice = gasPrice;
        this.maxPriorityFeePerGas = maxPriorityFeePerGas;
        this.maxFeePerGas = maxFeePerGas;
        this.gasLimit = ByteUtil.cloneBytes(gasLimit);
        this.receiveAddress = receiveAddress;
        this.value = value;
        this.data = ByteUtil.cloneBytes(data);
        this.chainId = chainId;
        this.accessListBytes = ByteUtil.cloneBytes(accessListBytes);
        this.authorizationList = authorizationList == null ? null : List.copyOf(authorizationList);
    }

    public static TransactionInput fromCallArguments(CallArguments args, Supplier<String> nonceSupplier) {
        Objects.requireNonNull(args, "args");
        TransactionTypePrefix typePrefix = TransactionTypePrefix.fromHex(args.getType(), args.getRskSubtype());
        if (typePrefix.isRskNamespace()) {
            throw invalidParamError(TransactionTypePrefix.RSK_NAMESPACE_UNSUPPORTED_MESSAGE);
        }
        rejectGasPriceConflicts(args);
        typePrefix = requireTypeMatchesFields(args, typePrefix);

        if (args.getNonce() == null && nonceSupplier != null) {
            args.setNonce(nonceSupplier.get());
        }

        BigInteger nonce = Optional.ofNullable(args.getNonce())
                .map(HexUtils::strHexOrStrNumberToBigInteger)
                .orElse(null);
        BigInteger gasLimit = CommonParsingUtils.parseBigInteger(
                args.getGas(),
                () -> CommonParsingUtils.parseBigInteger(args.getGasLimit(), () -> DEFAULT_GAS_LIMIT));
        Coin gasPrice = CommonParsingUtils.parseCoin(args.getGasPrice());
        Coin value = CommonParsingUtils.parseCoin(args.getValue());
        RskAddress receiveAddress = CommonParsingUtils.parseAddress(args.getTo());
        byte[] data = CommonParsingUtils.parseHexData(args.getData());
        Byte chainId = parseOptionalChainId(args.getChainId(), typePrefix.isTyped());
        byte[] accessListBytes = AccessListCodec.encodeAccessList(args.getAccessList());
        List<SetCodeAuthorization> authorizationList = args.getAuthorizationList() == null
                ? null
                : AuthorizationListCodec.parseFromCallArguments(args.getAuthorizationList());

        Coin maxPriorityFeePerGas = parseOptionalCoin(args.getMaxPriorityFeePerGas());
        Coin maxFeePerGas = parseOptionalCoin(args.getMaxFeePerGas());

        return new TransactionInput(
                typePrefix,
                nonce == null ? null : CommonParsingUtils.unsignedBytes(nonce),
                gasPrice,
                maxPriorityFeePerGas,
                maxFeePerGas,
                CommonParsingUtils.unsignedBytes(gasLimit),
                receiveAddress,
                value,
                data,
                chainId,
                accessListBytes,
                authorizationList
        );
    }

    private static void rejectGasPriceConflicts(CallArguments args) {
        Rskip546FeeValidation.rejectGasPriceWithFeeCaps(args);
        if (isPresent(args.getGasPrice()) && args.getAuthorizationList() != null
                && !args.getAuthorizationList().isEmpty()) {
            throw invalidParamError(ERR_GAS_PRICE_WITH_AUTHORIZATION_LIST);
        }
    }

    /** The type eth_call infers from the fields; a declared type must agree, so no field is dropped. */
    private static TransactionTypePrefix requireTypeMatchesFields(CallArguments args, TransactionTypePrefix declared) {
        if (declared.type() == TransactionType.TYPE_3) {
            return declared; // refused by the envelope parser, as an unsupported type
        }
        TransactionTypePrefix implied = TransactionTypePrefix.typed(typeImpliedBy(args));
        if (args.getType() != null && declared.type() != implied.type()) {
            String impliedText = implied.isLegacy() ? "legacy (omit type)" : "type " + implied.toRpcString();
            // Only the list implies type 4, so a declared 0x4 that mismatches is missing it.
            String hint = declared.type() == TransactionType.TYPE_4 ? "; authorizationList is missing" : "";
            throw invalidParamError("Transaction type " + declared.toRpcString()
                    + " does not match the fields given, which imply " + impliedText + hint);
        }
        return implied;
    }

    /**
     * The type the fields imply: authorizationList → 4, fee caps → 2, accessList → 1, else legacy.
     * Shapes JSON-RPC requests only; it must never decide what a raw transaction parses into.
     */
    public static TransactionType typeImpliedBy(CallArguments args) {
        if (args.getAuthorizationList() != null) {
            return TransactionType.TYPE_4;
        }
        if (isPresent(args.getMaxFeePerGas()) || isPresent(args.getMaxPriorityFeePerGas())) {
            return TransactionType.TYPE_2;
        }
        if (args.getAccessList() != null) {
            return TransactionType.TYPE_1;
        }
        return TransactionType.LEGACY;
    }

    private static boolean isPresent(String value) {
        return value != null && !value.isEmpty();
    }

    public static TransactionInput fromBuilderState(
            TransactionTypePrefix typePrefix,
            @Nullable byte[] nonce,
            @Nullable Coin gasPrice,
            @Nullable Coin maxPriorityFeePerGas,
            @Nullable Coin maxFeePerGas,
            @Nullable byte[] gasLimit,
            @Nullable RskAddress receiveAddress,
            @Nullable Coin value,
            @Nullable byte[] data,
            @Nullable Byte chainId,
            @Nullable byte[] accessListBytes,
            @Nullable List<SetCodeAuthorization> authorizationList
    ) {
        return new TransactionInput(
                typePrefix,
                nonce,
                gasPrice,
                maxPriorityFeePerGas,
                maxFeePerGas,
                gasLimit,
                receiveAddress,
                value,
                data,
                chainId,
                accessListBytes,
                authorizationList
        );
    }

    public TransactionTypePrefix typePrefix() {
        return typePrefix;
    }

    @Nullable
    public byte[] nonce() {
        return ByteUtil.cloneBytes(nonce);
    }

    @Nullable
    public Coin gasPrice() {
        return gasPrice;
    }

    @Nullable
    public Coin maxPriorityFeePerGas() {
        return maxPriorityFeePerGas;
    }

    @Nullable
    public Coin maxFeePerGas() {
        return maxFeePerGas;
    }

    @Nullable
    public byte[] gasLimit() {
        return ByteUtil.cloneBytes(gasLimit);
    }

    @Nullable
    public RskAddress receiveAddress() {
        return receiveAddress;
    }

    @Nullable
    public Coin value() {
        return value;
    }

    @Nullable
    public byte[] data() {
        return ByteUtil.cloneBytes(data);
    }

    @Nullable
    public Byte chainId() {
        return chainId;
    }

    @Nullable
    public byte[] accessListBytes() {
        return ByteUtil.cloneBytes(accessListBytes);
    }

    @Nullable
    public List<SetCodeAuthorization> authorizationList() {
        return authorizationList == null ? null : List.copyOf(authorizationList);
    }

    @Nullable
    private static Coin parseOptionalCoin(String value) {
        if (value == null || value.isEmpty()) {
            return null;
        }
        return new Coin(HexUtils.strHexOrStrNumberToBigInteger(value));
    }

    @Nullable
    private static Byte parseOptionalChainId(String hex, boolean typed) {
        if (hex == null) {
            return null;
        }
        try {
            byte[] bytes = HexUtils.strHexOrStrNumberToByteArray(hex);
            // Legacy keeps reading a negative decimal as its two's-complement byte.
            if (typed) {
                BigInteger value = HexUtils.strHexOrStrNumberToBigInteger(hex);
                if (value.signum() < 0) {
                    throw invalidParamError(CommonParsingUtils.invalidTypedChainIdMessage(value));
                }
            }
            if (bytes.length != 1) {
                throw invalidParamError(ERR_INVALID_CHAIN_ID + hex);
            }
            return bytes[0];
        } catch (RskJsonRpcRequestException e) {
            throw e;
        } catch (Exception e) {
            throw invalidParamError(ERR_INVALID_CHAIN_ID + hex, e);
        }
    }

    static byte resolveLegacyChainId(@Nullable Byte chainId, byte defaultChainId) {
        if (chainId == null) {
            return defaultChainId;
        }
        return chainId == 0 ? defaultChainId : chainId;
    }

    /** Zero is rejected, not defaulted as in legacy: it would encode as an empty field the parser refuses. */
    static byte resolveTypedChainId(@Nullable Byte chainId) {
        if (chainId == null) {
            throw invalidParamError("Typed transaction requires chainId");
        }
        BigInteger value = BigInteger.valueOf(Byte.toUnsignedInt(chainId));
        if (!CommonParsingUtils.isValidTypedChainId(value)) {
            throw invalidParamError(CommonParsingUtils.invalidTypedChainIdMessage(value));
        }
        return chainId;
    }

    /** A present JSON-RPC chainId: typed values are range-checked, a legacy one is returned as written, 0 included. */
    public static byte parseExplicitChainId(String hex, boolean typed) {
        Byte chainId = parseOptionalChainId(Objects.requireNonNull(hex, "chainId"), typed);
        return typed ? resolveTypedChainId(chainId) : chainId;
    }

    /**
     * Callers pass {@code gasLimit()}, which clones through {@link ByteUtil#cloneBytes} and yields
     * an empty array rather than null, so an omitted gas limit resolves to zero;
     * {@link #DEFAULT_GAS_LIMIT} applies only on the {@code CallArguments} path.
     */
    static BigInteger resolveGasLimit(byte[] gasLimitBytes) {
        CommonParsingUtils.requireDataWordBytes(gasLimitBytes, "Gas Limit is not valid");
        return new BigInteger(1, gasLimitBytes);
    }

    /**
     * Structured ingress accepts caller-supplied bytes, so the nonce is minimised here: leading
     * zeros are dropped and zero becomes the empty string, giving one encoding per transaction.
     * The width bound applies to the minimised value, not to the spelling received.
     */
    static byte[] resolveNonceBytes(byte[] nonceBytes) {
        byte[] minimal = CommonParsingUtils.unsignedBytes(new BigInteger(1, nonceBytes));
        CommonParsingUtils.requireDataWordBytes(minimal, "Nonce is not valid");
        return minimal;
    }
}
