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
package org.ethereum.core;

import co.rsk.core.Coin;
import co.rsk.core.RskAddress;
import co.rsk.core.bc.AccountInformationProvider;
import co.rsk.db.RepositorySnapshot;
import co.rsk.test.World;
import org.bouncycastle.util.encoders.Hex;
import org.ethereum.config.Constants;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.core.transaction.TransactionType;
import org.ethereum.core.transaction.parser.util.AuthorizationListCodec;
import org.ethereum.core.transaction.parser.util.CommonParsingUtils;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.HashUtil;
import org.ethereum.crypto.signature.ECDSASignature;
import org.ethereum.rpc.CallArguments;
import org.ethereum.util.ByteUtil;
import org.ethereum.util.RLP;
import org.ethereum.util.RLPList;
import org.ethereum.vm.DataWord;

import java.math.BigInteger;
import java.util.List;

/**
 * Shared fixtures for RSKIP-545 (Type 4 / EIP-7702) unit tests.
 */
public final class Rskip545TestSupport {

    public static final byte REGTEST_CHAIN_ID = 33;
    public static final RskAddress DEFAULT_RECEIVER =
            new RskAddress("0x1234567890123456789012345678901234567890");
    public static final Coin DEFAULT_MAX_PRIORITY = Coin.valueOf(10);
    public static final Coin DEFAULT_MAX_FEE = Coin.valueOf(100);
    public static final byte[] EMPTY_ACCESS_LIST = new byte[]{(byte) 0xc0};
    public static final byte[] EMPTY_AUTH_LIST = RLP.encodeList();
    public static final RskAddress DEFAULT_DELEGATE =
            new RskAddress("0x0000000000000000000000000000000000000003");
    /** The delegate address of the RSKIP-545 test cases, and its delegation indicator. */
    public static final RskAddress SPEC_DELEGATE =
            new RskAddress("0x1234567890123456789012345678901234567890");
    public static final byte[] INDICATOR_TO_SPEC_DELEGATE =
            Hex.decode("ef01001234567890123456789012345678901234567890");

    /**
     * A delegate for the protocol-credit tests. Each run of its code adds 1 to storage slot 0 of the
     * account it runs as, so slot 0 counts the runs. The incrementer is deployed at the spec's
     * delegate address.
     */
    public static final RskAddress SLOT_0_INCREMENTER = SPEC_DELEGATE;
    /** PUSH1 1 PUSH1 0 SLOAD ADD PUSH1 0 SSTORE STOP. */
    public static final byte[] SLOT_0_INCREMENTING_CODE = Hex.decode("60016000540160005500");
    public static final byte[] INDICATOR_TO_SLOT_0_INCREMENTER = INDICATOR_TO_SPEC_DELEGATE;

    private Rskip545TestSupport() {
    }

    /**
     * Init code that deploys {@code runtime}:
     * PUSH1 len, PUSH1 12, PUSH1 0, CODECOPY, PUSH1 len, PUSH1 0, RETURN, runtime.
     */
    public static byte[] initCodeReturning(byte[] runtime) {
        if (runtime.length > 255) {
            throw new IllegalArgumentException("Test runtime must fit in one-byte PUSH1 length");
        }
        byte len = (byte) runtime.length;
        return ByteUtil.merge(new byte[]{0x60, len, 0x60, 0x0c, 0x60, 0x00, 0x39, 0x60, len, 0x60, 0x00, (byte) 0xf3}, runtime);
    }

    /** Deploys the slot-0 incrementer and delegates the account to it, as a set-code transaction would. */
    public static void delegateToSlot0Incrementer(Repository repository, RskAddress account) {
        saveContract(repository, SLOT_0_INCREMENTER, SLOT_0_INCREMENTING_CODE);
        saveDelegation(repository, account, INDICATOR_TO_SLOT_0_INCREMENTER);
    }

    /** Slot 0 of the account, zero when it was never written. */
    public static DataWord storageSlot0(AccountInformationProvider repository, RskAddress account) {
        DataWord value = repository.getStorageValue(account, DataWord.ZERO);
        return value == null ? DataWord.ZERO : value;
    }

    public static RepositorySnapshot snapshotAtBest(World world) {
        return world.getRepositoryLocator().snapshotAt(world.getBlockChain().getBestBlock().getHeader());
    }

    /**
     * Signs an authorization tuple per RSKIP-545: {@code keccak256(0x05 || rlp([chainId, address, nonce]))}.
     */
    public static SetCodeAuthorization createSignedAuthorization(
            ECKey authorityKey,
            RskAddress delegate,
            BigInteger nonce,
            byte chainId
    ) {
        byte[] nonceBytes = CommonParsingUtils.unsignedBytes(nonce);
        byte[] rlpEncoded = RLP.encodeList(
                RLP.encodeBigInteger(BigInteger.valueOf(chainId & 0xFF)),
                RLP.encodeElement(delegate.getBytes()),
                RLP.encodeElement(nonceBytes)
        );
        byte[] payload = new byte[1 + rlpEncoded.length];
        payload[0] = 0x05;
        System.arraycopy(rlpEncoded, 0, payload, 1, rlpEncoded.length);
        ECDSASignature signature =
                ECDSASignature.fromSignature(authorityKey.sign(HashUtil.keccak256(payload)));
        return new SetCodeAuthorization(
                BigInteger.valueOf(chainId & 0xFF),
                delegate,
                nonceBytes,
                signature
        );
    }

    public static SetCodeAuthorization minimalAuthorization(byte chainId) {
        return minimalAuthorization(chainId, (byte) 0x03);
    }

    public static SetCodeAuthorization minimalAuthorization(byte chainId, byte addressSuffix) {
        byte[] delegate = new byte[20];
        delegate[19] = addressSuffix;
        ECKey key = new ECKey();
        ECKey.ECDSASignature ecSig = key.sign(new byte[32]);
        ECDSASignature signature = ECDSASignature.fromComponents(
                org.bouncycastle.util.BigIntegers.asUnsignedByteArray(ecSig.r),
                org.bouncycastle.util.BigIntegers.asUnsignedByteArray(ecSig.s),
                ecSig.v);
        return new SetCodeAuthorization(
                BigInteger.valueOf(chainId & 0xFF),
                new RskAddress(delegate),
                new byte[]{0},
                signature);
    }

    public static SetCodeAuthorization authorizationWithChainId(BigInteger chainId) {
        SetCodeAuthorization base = minimalAuthorization(REGTEST_CHAIN_ID);
        return new SetCodeAuthorization(
                chainId,
                base.getAddress(),
                base.getNonceBytes(),
                base.getSignature());
    }

    public static byte[] defaultAuthListBytes() {
        return AuthorizationListCodec.encodeList(List.of(minimalAuthorization(REGTEST_CHAIN_ID)));
    }

    /**
     * Builds {@code 0x04 || rlp(fields)} from already RLP-encoded field bytes.
     */
    public static byte[] buildRawType4Bytes(byte[]... encodedFields) {
        return ByteUtil.merge(new byte[]{TransactionType.TYPE_4.getByteCode()}, RLP.encodeList(encodedFields));
    }

    /**
     * Builds an unsigned Type 4 transaction through the parser ({@link Transaction#fromRaw}).
     */
    public static Transaction unsignedType4() {
        return unsignedType4(DEFAULT_RECEIVER, DEFAULT_MAX_PRIORITY, DEFAULT_MAX_FEE, new byte[0], EMPTY_ACCESS_LIST);
    }

    public static Transaction unsignedType4(
            RskAddress to,
            Coin maxPriorityFeePerGas,
            Coin maxFeePerGas,
            byte[] data,
            byte[] accessListBytes
    ) {
        byte[] authList = defaultAuthListBytes();
        byte[][] fields = new byte[][]{
                RLP.encodeByte(REGTEST_CHAIN_ID),
                RLP.encodeElement(new byte[]{0x01}),
                RLP.encodeCoinNonNullZero(maxPriorityFeePerGas),
                RLP.encodeCoinNonNullZero(maxFeePerGas),
                RLP.encodeElement(BigInteger.valueOf(21_000).toByteArray()),
                RLP.encodeRskAddress(to),
                RLP.encodeBigInteger(BigInteger.ZERO),
                RLP.encodeElement(data == null ? new byte[0] : data),
                accessListBytes == null ? EMPTY_ACCESS_LIST : accessListBytes,
                authList,
                RLP.encodeElement(null),
                RLP.encodeElement(null),
                RLP.encodeElement(null)
        };
        return Transaction.fromRaw(buildRawType4Bytes(fields));
    }

    /**
     * Builds an unsigned Type 1, 2 or 4 transaction with default fields.
     */
    public static Transaction typedTransaction(TransactionType type) {
        TransactionBuilder builder = Transaction.builder()
                .type(type)
                .chainId(REGTEST_CHAIN_ID)
                .nonce(BigInteger.ONE)
                .gasLimit(BigInteger.valueOf(21_000))
                .receiveAddress(DEFAULT_RECEIVER)
                .value(Coin.ZERO)
                .accessList(EMPTY_ACCESS_LIST);
        return switch (type) {
            case TYPE_1 -> builder.gasPrice(Coin.valueOf(10)).build();
            case TYPE_2 -> builder
                    .maxPriorityFeePerGas(DEFAULT_MAX_PRIORITY)
                    .maxFeePerGas(DEFAULT_MAX_FEE)
                    .build();
            case TYPE_4 -> builder
                    .maxPriorityFeePerGas(DEFAULT_MAX_PRIORITY)
                    .maxFeePerGas(DEFAULT_MAX_FEE)
                    .authorizationList(List.of(minimalAuthorization(REGTEST_CHAIN_ID)))
                    .build();
            default -> throw new IllegalArgumentException("Not a typed transaction: " + type);
        };
    }

    public static CallArguments defaultType4CallArguments(byte[] data) {
        CallArguments args = new CallArguments();
        args.setTo(DEFAULT_RECEIVER.toJsonString());
        args.setGas("0x5208");
        args.setMaxPriorityFeePerGas("0xa");
        args.setMaxFeePerGas("0x64");
        args.setValue("0x0");
        args.setNonce("0x1");
        args.setChainId("0x21");
        args.setType("0x4");
        args.setData(data == null || data.length == 0 ? "0x"
                : "0x" + org.bouncycastle.util.encoders.Hex.toHexString(data));
        args.setAuthorizationList(List.of(defaultType4AuthorizationEntry()));
        return args;
    }

    public static CallArguments.AuthorizationListEntry defaultType4AuthorizationEntry() {
        CallArguments.AuthorizationListEntry entry = new CallArguments.AuthorizationListEntry();
        entry.setChainId("0x21");
        entry.setAddress("0x0000000000000000000000000000000000000003");
        entry.setNonce("0x0");
        entry.setYParity("0x0");
        entry.setR("0x01");
        entry.setS("0x01");
        return entry;
    }

    public static RLPList buildType4RlpList(RskAddress to, byte[] authListBytes) {
        return RLP.decodeList(RLP.encodeList(defaultSignedType4Fields(to, authListBytes)));
    }

    public static byte[][] defaultSignedType4Fields(RskAddress to, byte[] authListBytes) {
        return new byte[][]{
                RLP.encodeByte(REGTEST_CHAIN_ID),
                RLP.encodeElement(new byte[0]),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_PRIORITY),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_FEE),
                RLP.encodeElement(BigInteger.valueOf(21_000).toByteArray()),
                RLP.encodeRskAddress(to),
                RLP.encodeElement(new byte[0]),
                RLP.encodeElement(new byte[0]),
                EMPTY_ACCESS_LIST,
                authListBytes,
                RLP.encodeByte((byte) 0),
                RLP.encodeElement(Rskip546TestSupport.signatureWord()),
                RLP.encodeElement(Rskip546TestSupport.signatureWord())
        };
    }

    public static byte[] authListWithModifiedTupleField(int fieldIndex, byte[] encodedField) {
        SetCodeAuthorization base = minimalAuthorization(REGTEST_CHAIN_ID);
        byte[] tuple = AuthorizationListCodec.encodeTuple(base);
        RLPList inner = RLP.decodeList(tuple);
        byte[][] fields = new byte[6][];
        for (int i = 0; i < 6; i++) {
            fields[i] = (i == fieldIndex) ? encodedField : reencodeAuthTupleField(inner.get(i), i);
        }
        return RLP.encodeList(RLP.encodeList(fields[0], fields[1], fields[2], fields[3], fields[4], fields[5]));
    }

    /**
     * Builds a valid authorization then replaces {@code s} with the high-{@code s} malleated counterpart
     * ({@code n - s}), which must be rejected per EIP-2 / RSKIP-545 during tuple processing.
     */
    public static SetCodeAuthorization createHighSAuthorization(
            ECKey authorityKey,
            RskAddress delegate,
            BigInteger nonce,
            byte chainId
    ) {
        SetCodeAuthorization valid = createSignedAuthorization(authorityKey, delegate, nonce, chainId);
        BigInteger highS = Constants.getSECP256K1N().subtract(valid.getSignature().getS());
        ECDSASignature highSig = ECDSASignature.fromComponents(
                org.bouncycastle.util.BigIntegers.asUnsignedByteArray(valid.getSignature().getR()),
                org.bouncycastle.util.BigIntegers.asUnsignedByteArray(highS),
                valid.getSignature().getV()
        );
        return new SetCodeAuthorization(valid.getChainId(), valid.getAddress(), valid.getNonceBytes(), highSig);
    }

    /**
     * Signs an authorization for a chain ID that is not accepted by RSKIP-545 (not 0/30/31/33).
     */
    public static SetCodeAuthorization createWrongChainIdAuthorization(
            ECKey authorityKey,
            RskAddress delegate,
            BigInteger nonce
    ) {
        return createSignedAuthorization(authorityKey, delegate, nonce, (byte) 99);
    }

    public static Transaction unsignedType4WithAuthorizations(
            RskAddress to,
            BigInteger gasLimit,
            List<SetCodeAuthorization> authorizations
    ) {
        byte[][] fields = new byte[][]{
                RLP.encodeByte(REGTEST_CHAIN_ID),
                RLP.encodeElement(new byte[0]),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_PRIORITY),
                RLP.encodeCoinNonNullZero(DEFAULT_MAX_FEE),
                // minimal big-endian: the typed raw parser rejects a non-canonical gas limit
                RLP.encodeElement(ByteUtil.stripLeadingZeroes(gasLimit.toByteArray(), ByteUtil.EMPTY_BYTE_ARRAY)),
                RLP.encodeRskAddress(to),
                RLP.encodeBigInteger(BigInteger.ZERO),
                RLP.encodeElement(new byte[0]),
                EMPTY_ACCESS_LIST,
                AuthorizationListCodec.encodeList(authorizations),
                RLP.encodeElement(null),
                RLP.encodeElement(null),
                RLP.encodeElement(null)
        };
        return Transaction.fromRaw(buildRawType4Bytes(fields));
    }

    /**
     * Replaces any existing account with one holding empty storage and the given code, so its
     * balance and nonce become zero.
     */
    public static void saveContract(Repository repository, RskAddress account, byte[] code) {
        repository.createAccount(account);
        repository.initializeStorage(account);
        repository.saveCode(account, code);
    }

    /**
     * Writes a delegation directly into state, as a set-code transaction would have. Like
     * {@link #saveContract}, it replaces any existing account, so its balance and nonce become zero.
     */
    public static void saveDelegation(Repository repository, RskAddress authority, byte[] indicator) {
        saveContract(repository, authority, indicator);
        repository.setDelegationAuthority(authority);
    }

    private static byte[] reencodeAuthTupleField(org.ethereum.util.RLPElement element, int fieldIndex) {
        byte[] data = element.getRLPData();
        return switch (fieldIndex) {
            case 0 -> data == null || data.length == 0
                    ? RLP.encodeByte((byte) 0)
                    : RLP.encodeBigInteger(new BigInteger(1, data));
            case 1 -> data == null
                    ? RLP.encodeElement(null)
                    : RLP.encodeRskAddress(new RskAddress(data));
            case 2 -> RLP.encodeElement(data == null ? new byte[0] : data);
            case 3 -> data == null || data.length == 0
                    ? RLP.encodeElement(new byte[0])
                    : (data.length == 1 ? RLP.encodeByte(data[0]) : RLP.encodeElement(data));
            case 4, 5 -> data == null ? RLP.encodeElement(null) : RLP.encodeElement(data);
            default -> throw new IllegalArgumentException("Unexpected field index: " + fieldIndex);
        };
    }
}
