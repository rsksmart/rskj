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

package co.rsk.core.bc;

import co.rsk.core.RskAddress;
import co.rsk.crypto.Keccak256;
import org.ethereum.core.Transaction;
import org.ethereum.core.transaction.SetCodeAuthorization;
import org.ethereum.crypto.ECKey;
import org.ethereum.crypto.signature.Secp256k1;

import java.math.BigInteger;
import java.security.SignatureException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The RSKIP-545 authorization tuples of the pool's pending set-code transactions, by authority. An entry counts only
 * while its transaction is pending, so a transaction that leaves pending by any path stops counting.
 */
class PendingAuthorizations {
    private static final BigInteger UNIVERSAL_CHAIN_ID = BigInteger.ZERO;

    private final Map<Keccak256, Map<RskAddress, List<BigInteger>>> tupleNoncesByAuthorityByTransaction = new HashMap<>();
    private final Map<RskAddress, Set<Keccak256>> transactionsByAuthority = new HashMap<>();

    /**
     * The authorities whose tuples in {@code tx} the executor would recover, each with its tuple nonces in list order.
     * A tuple for another chain, out of nonce range, or with a signature the executor refuses is left out.
     */
    static Map<RskAddress, List<BigInteger>> recoverAuthorities(Transaction tx) {
        List<SetCodeAuthorization> authorizations = tx.getAuthorizationList();
        if (authorizations == null || authorizations.isEmpty()) {
            return Collections.emptyMap();
        }

        BigInteger txChainId = BigInteger.valueOf(Byte.toUnsignedInt(tx.getChainId()));
        Map<RskAddress, List<BigInteger>> authorities = new HashMap<>();
        for (SetCodeAuthorization authorization : authorizations) {
            BigInteger chainId = authorization.getChainId();
            if (!chainId.equals(UNIVERSAL_CHAIN_ID) && !chainId.equals(txChainId)) {
                continue;
            }
            recoverAuthority(authorization).ifPresent(authority ->
                    authorities.computeIfAbsent(authority, a -> new ArrayList<>()).add(authorization.getNonceAsInteger()));
        }
        return authorities;
    }

    // the same checks, in the same order, as SetCodeAuthorizationTransactionExecutor; empty where it would skip the tuple,
    // which it does on any failure (TransactionExecutor.processAuthorizationList)
    private static Optional<RskAddress> recoverAuthority(SetCodeAuthorization authorization) {
        ECKey key;
        try {
            authorization.verifyNonceRange();
            authorization.verifyYParity();
            authorization.verifySignatureComponents();
            authorization.verifyLowS();
            key = Secp256k1.getInstance().signatureToKey(authorization.getSigningHash(), authorization.getSignature());
        } catch (RuntimeException | SignatureException e) {
            return Optional.empty();
        }
        if (key == null) {
            return Optional.empty();
        }

        RskAddress authority = new RskAddress(key.getAddress());
        if (RskAddress.nullAddress().equals(authority) || RskAddress.ZERO_ADDRESS.equals(authority)) {
            return Optional.empty();
        }
        return Optional.of(authority);
    }

    /** Indexes a transaction entering pending; its tuples are recovered only the first time it is seen. */
    void add(Transaction tx, RskAddress sender) {
        Map<RskAddress, List<BigInteger>> authorities = tupleNoncesByAuthorityByTransaction
                .computeIfAbsent(tx.getHash(), hash -> withoutOwnTuplesThatCannotApply(recoverAuthorities(tx), sender, tx.getNonceAsInteger()));
        authorities.keySet().forEach(authority ->
                transactionsByAuthority.computeIfAbsent(authority, a -> new LinkedHashSet<>()).add(tx.getHash()));
    }

    // RSKIP-545 applies tuples after the sender's increment, so the sender's own tuples at or below the tx nonce never apply
    private static Map<RskAddress, List<BigInteger>> withoutOwnTuplesThatCannotApply(
            Map<RskAddress, List<BigInteger>> authorities, RskAddress sender, BigInteger txNonce) {
        List<BigInteger> ownTupleNonces = authorities.get(sender);
        if (ownTupleNonces == null) {
            return authorities;
        }

        List<BigInteger> applicable = new ArrayList<>();
        for (BigInteger tupleNonce : ownTupleNonces) {
            if (tupleNonce.compareTo(txNonce) > 0) {
                applicable.add(tupleNonce);
            }
        }
        Map<RskAddress, List<BigInteger>> result = new HashMap<>(authorities);
        if (applicable.isEmpty()) {
            result.remove(sender);
        } else {
            result.put(sender, applicable);
        }
        return result;
    }

    Set<RskAddress> authoritiesOf(Keccak256 txHash) {
        return tupleNoncesByAuthorityByTransaction.getOrDefault(txHash, Collections.emptyMap()).keySet();
    }

    /** The tuple nonces for {@code authority}, in list order, of each transaction that is still pending. */
    List<List<BigInteger>> tupleNonces(RskAddress authority, Predicate<Keccak256> isPending) {
        Set<Keccak256> txHashes = transactionsByAuthority.get(authority);
        if (txHashes == null) {
            return Collections.emptyList();
        }

        List<List<BigInteger>> tupleNonces = new ArrayList<>();
        for (Keccak256 txHash : txHashes) {
            if (isPending.test(txHash)) {
                tupleNonces.add(new ArrayList<>(tupleNoncesByAuthorityByTransaction.get(txHash).get(authority)));
            }
        }
        return tupleNonces;
    }

    /**
     * The nonce an account reaches from {@code nonce} through the nonces of its own transactions and through tuples.
     * As in RSKIP-545, a transaction's tuples are taken once, in list order, and a tuple counts only when the nonce
     * reached equals it. The order a block will run the transactions in is not known here, so a block can leave a
     * different nonce.
     */
    static BigInteger nonceReached(BigInteger nonce, Set<BigInteger> ownNonces, List<List<BigInteger>> tupleNoncesByTransaction) {
        List<List<BigInteger>> notTaken = new ArrayList<>(tupleNoncesByTransaction);
        BigInteger reached = nonce;
        boolean advanced = true;
        while (advanced) {
            advanced = false;
            while (ownNonces.contains(reached)) {
                reached = reached.add(BigInteger.ONE);
            }
            Iterator<List<BigInteger>> transactions = notTaken.iterator();
            while (transactions.hasNext()) {
                BigInteger after = reached;
                for (BigInteger tupleNonce : transactions.next()) {
                    if (tupleNonce.equals(after)) {
                        after = after.add(BigInteger.ONE);
                    }
                }
                if (after.compareTo(reached) > 0) {
                    reached = after;
                    transactions.remove();
                    advanced = true;
                }
            }
        }
        return reached;
    }

    void removeNotPending(Predicate<Keccak256> isPending) {
        tupleNoncesByAuthorityByTransaction.keySet().removeIf(isPending.negate());
        transactionsByAuthority.values().forEach(txHashes -> txHashes.removeIf(isPending.negate()));
        transactionsByAuthority.values().removeIf(Set::isEmpty);
    }
}
