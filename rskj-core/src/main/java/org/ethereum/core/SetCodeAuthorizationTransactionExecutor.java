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
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.Secp256k1;
import org.ethereum.vm.GasCost;

import java.math.BigInteger;
import java.security.SignatureException;


public class SetCodeAuthorizationTransactionExecutor {

    public static final byte[] CODE_FOR_CLEANING_DELEGATED_ADDRESS = new byte[0];
    private static final BigInteger UNIVERSAL_CHAIN_ID = BigInteger.ZERO;

    // Precondition: this method must only be called when RSKIP545 is active. Today that's enforced
    // by TransactionExecutor.init() rejecting Type-4 txs before this method's only caller can run.
    public long processAuthorizationTuple(Repository repository, BigInteger outerTransactionChainId, SetCodeAuthorization authorization) {
        verifyChainId(authorization.getChainId(), outerTransactionChainId);
        authorization.verifyNonceRange();

        RskAddress authority = checkRecoveredAuthority(authorization);

        byte[] code = repository.getCode(authority);
        BigInteger currentNonce  = repository.getNonce(authority);

        verifyAuthorityCodeIsEmptyOrDelegated(authority, code, repository);
        verifyAuthorityNonce(authorization.getNonceAsInteger(), currentNonce);

        long refund = calculateRefund(code, currentNonce, repository.getBalance(authority));

        writeDelegation(authority, authorization.getAddress(), repository);

        repository.increaseNonce(authority);

        return refund;
    }

    private void verifyAuthorityCodeIsEmptyOrDelegated(RskAddress authority,  byte[] code,  Repository repository) {
        if (code == null || code.length == 0) {
            return;
        }
        if (repository.isActiveDelegatedEOA(authority)) {
            return;
        }
        throw new IllegalStateException("Authority contains non-delegated code");
    }

    private void verifyChainId(BigInteger chainId, BigInteger outerTransactionChainId) {
        if (!chainId.equals(UNIVERSAL_CHAIN_ID) && !chainId.equals(outerTransactionChainId)) {
            throw new IllegalStateException("Chain ID mismatch");
        }
    }

    private RskAddress checkRecoveredAuthority(SetCodeAuthorization setCodeAuthorization) {
        setCodeAuthorization.verifyYParity();
        setCodeAuthorization.verifySignatureComponents();
        setCodeAuthorization.verifyLowS();

        byte[] messageHash =  setCodeAuthorization.getSigningHash();
        ECKey key;

        try {
            key = Secp256k1.getInstance().signatureToKey(messageHash, setCodeAuthorization.getSignature());

        } catch (SignatureException | IllegalArgumentException e) {
            // Bouncy Castle reports an r that is not a curve x coordinate as IllegalArgumentException.
            throw new IllegalStateException("Signature recovery failed", e);
        }

        if (key == null) {
            throw new IllegalStateException("Signature recovery failed");
        }

        RskAddress authority = new RskAddress(key.getAddress());

        if (RskAddress.nullAddress().equals(authority) || RskAddress.ZERO_ADDRESS.equals(authority)) {
            throw new IllegalStateException("Recovered authority is zero address");
        }

        return authority;
    }

    private void verifyAuthorityNonce(BigInteger expectedNonce, BigInteger currentNonce) {
        if (!currentNonce.equals(expectedNonce)) {
            throw new IllegalStateException("Authority nonce mismatch");
        }
    }

    private long calculateRefund(byte[] code, BigInteger nonce, Coin balance) {
        boolean hasCode = code != null && code.length > 0;
        boolean isEmpty = !hasCode && nonce.signum() == 0 && balance.equals(Coin.ZERO);
        return isEmpty ? 0L : GasCost.PER_EMPTY_ACCOUNT_COST - GasCost.PER_AUTH_BASE_COST;
    }

    private void writeDelegation(RskAddress authority, RskAddress delegatedAddress, Repository repository) {
        if (delegatedAddress.equals(RskAddress.nullAddress()) || delegatedAddress.equals(RskAddress.ZERO_ADDRESS)) {
            repository.saveCode(authority, CODE_FOR_CLEANING_DELEGATED_ADDRESS);
            return;
        }
        byte[] codeToSet = DelegationCodeResolver.createDelegatedCode(delegatedAddress);
        repository.saveCode(authority, codeToSet);
        repository.initializeStorage(authority);
        repository.setDelegationAuthority(authority);
    }

}
