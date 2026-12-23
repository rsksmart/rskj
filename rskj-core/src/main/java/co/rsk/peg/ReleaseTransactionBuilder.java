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

package co.rsk.peg;

import static co.rsk.bitcoinj.core.BtcTransaction.MAX_STANDARD_TX_SIZE;
import static co.rsk.peg.PegUtils.getFlyoverFederationAddress;
import static co.rsk.peg.bitcoin.BitcoinUtils.*;
import static com.google.common.base.Preconditions.checkNotNull;

import co.rsk.bitcoinj.core.Address;
import co.rsk.bitcoinj.core.BtcTransaction;
import co.rsk.bitcoinj.core.Coin;
import co.rsk.bitcoinj.core.InsufficientMoneyException;
import co.rsk.bitcoinj.core.NetworkParameters;
import co.rsk.bitcoinj.core.TransactionInput;
import co.rsk.bitcoinj.core.UTXO;
import co.rsk.bitcoinj.core.UTXOProviderException;
import co.rsk.bitcoinj.script.Script;
import co.rsk.bitcoinj.script.ScriptBuilder;
import co.rsk.bitcoinj.wallet.RedeemData;
import co.rsk.bitcoinj.wallet.SendRequest;
import co.rsk.bitcoinj.wallet.Wallet;
import co.rsk.crypto.Keccak256;
import co.rsk.peg.federation.Federation;
import co.rsk.peg.federation.FederationFormatVersion;
import java.util.List;

import org.ethereum.config.blockchain.upgrades.ActivationConfig;
import org.ethereum.config.blockchain.upgrades.ConsensusRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Given a set of UTXOs, a ReleaseTransactionBuilder knows how to build a release transaction
 * of a certain amount to a certain address and how to signal the used UTXOs so they can be invalidated.
 */
public class ReleaseTransactionBuilder {

    public record BuildResult(BtcTransaction btcTx, List<UTXO> selectedUTXOs, Response responseCode) {}

    private interface SendRequestConfigurator {
        void configure(SendRequest sr);
    }

    private static final Logger logger = LoggerFactory.getLogger(ReleaseTransactionBuilder.class);

    private static final int MAX_STANDARD_TX_SIZE_SAFETY_MARGIN = 10_000;
    protected static final int MAX_STANDARD_TX_SIZE_ALLOWED = MAX_STANDARD_TX_SIZE - MAX_STANDARD_TX_SIZE_SAFETY_MARGIN;

    private final NetworkParameters params;
    private final Wallet wallet;
    private final Federation federation;
    private final Address changeAddress;
    private final Coin feePerKb;
    private final ActivationConfig.ForBlock activations;

    /**
     * Creates a release transaction builder.
     *
     * @param params        network params
     * @param wallet        wallet to be used to build the release tx
     * @param federation    needed to correctly create the tx depending on fed format
     * @param changeAddress address to send change to
     * @param feePerKb      fee per kb
     * @param activations   activations
     */
    public ReleaseTransactionBuilder(
        NetworkParameters params,
        Wallet wallet,
        Federation federation,
        Address changeAddress,
        Coin feePerKb,
        ActivationConfig.ForBlock activations
    ) {
        this.params = params;
        this.wallet = wallet;
        this.federation = federation;
        this.changeAddress = changeAddress;
        this.feePerKb = feePerKb;
        this.activations = activations;
    }

    public BuildResult buildAmountTo(Address to, Coin amount) {
        return buildAmountTo(ScriptBuilder.createOutputScript(to), amount, to.toString());
    }

    public BuildResult buildAmountTo(Script destinationScript, Coin amount, String destinationLabel) {
        return buildWithConfiguration((SendRequest sr) -> {
            sr.tx.addOutput(amount, destinationScript);
            sr.changeAddress = changeAddress;
        }, String.format("sending %s to %s", amount, destinationLabel));
    }

    public BuildResult buildBatchedPegouts(List<ReleaseRequestQueue.Entry> entries) {
        if (entries.isEmpty()) {
            throw new IllegalArgumentException("cannot create batched pegouts tx when no existing requests");
        }

        return buildWithConfiguration((SendRequest sr) -> {
            for (ReleaseRequestQueue.Entry entry : entries) {
                sr.tx.addOutput(entry.getAmount(), entry.getDestinationScript());
            }
            sr.changeAddress = changeAddress;
        }, String.format("batching %d pegouts", entries.size()));
    }

    public BuildResult buildSvpFundTransaction(
        Federation proposedFederation,
        Keccak256 proposedFederationFlyoverPrefix,
        Coin svpFundTxOutputsValue
    ) {
        return buildWithConfiguration((SendRequest sr) -> {
            sr.tx.addOutput(svpFundTxOutputsValue, proposedFederation.getAddress());
            sr.tx.addOutput(svpFundTxOutputsValue, getFlyoverFederationAddress(params, proposedFederationFlyoverPrefix, proposedFederation));
            sr.changeAddress = changeAddress;
            sr.recipientsPayFees = false;
        }, String.format("sending %s in svp fund transaction", svpFundTxOutputsValue));
    }

    public BuildResult buildMigrationTransaction(Coin migrationValue, Address destinationAddress) {
        return buildWithConfiguration((SendRequest sr) -> {
            if (!activations.isActive(ConsensusRule.RSKIP376)){
                sr.tx.setVersion(BTC_TX_VERSION_1);
            }
            sr.tx.addOutput(migrationValue, destinationAddress);
            sr.changeAddress = destinationAddress;
        }, String.format("sending %s in migration transaction", migrationValue));
    }

    public BuildResult buildEmptyWalletTo(Address to) {
        return buildWithConfiguration((SendRequest sr) -> {
            sr.tx.addOutput(Coin.ZERO, to);
            sr.changeAddress = to;
            sr.emptyWallet = true;
        }, String.format("emptying wallet to %s", to));
    }

    private BuildResult buildWithConfiguration(
        SendRequestConfigurator sendRequestConfigurator,
        String operationDescription
    ) {
        // Build a tx and send request and configure it
        BtcTransaction btcTx = setDefaultReleaseTxConfig();
        SendRequest sr = setSrConfiguration(sendRequestConfigurator, btcTx);

        try {
            completeTx(sr);
            validateTx(btcTx);

            // Disconnect input from output because we don't need the reference and it interferes serialization
            for (TransactionInput transactionInput : btcTx.getInputs()) {
                transactionInput.disconnect();
            }

            List<UTXO> selectedUTXOs = wallet
                .getUTXOProvider().getOpenTransactionOutputs(wallet.getWatchedAddresses()).stream()
                .filter(utxo ->
                    btcTx.getInputs().stream().anyMatch(input ->
                        input.getOutpoint().getHash().equals(utxo.getHash()) &&
                        input.getOutpoint().getIndex() == utxo.getIndex()
                    )
                )
                .toList();

            return new BuildResult(btcTx, selectedUTXOs, Response.SUCCESS);
        } catch (InsufficientMoneyException e) {
            String message = String.format("Not enough BTC in the wallet to complete %s", operationDescription);
            logger.warn(message, e);
            return new BuildResult(null, null, Response.INSUFFICIENT_MONEY);
        } catch (Wallet.CouldNotAdjustDownwards e) {
            String message = String.format("A user output could not be adjusted downwards to pay tx fees %s", operationDescription);
            logger.warn(message, e);
            return new BuildResult(null, null, Response.COULD_NOT_ADJUST_DOWNWARDS);
        } catch (Wallet.DustySendRequested e) {
            String message = String.format("Tx contains a dust output %s", operationDescription);
            logger.warn(message, e);
            return new BuildResult(null, null, Response.DUSTY_SEND_REQUESTED);
        } catch (Wallet.ExceededMaxTransactionSize e) {
            String message = String.format("Tx size too big %s", operationDescription);
            logger.warn(message, e);
            return new BuildResult(null, null, Response.EXCEED_MAX_TRANSACTION_SIZE);
        } catch (UTXOProviderException e) {
            String message = String.format("UTXO provider exception sending %s", operationDescription);
            logger.warn(message, e);
            return new BuildResult(null, null, Response.UTXO_PROVIDER_EXCEPTION);
        }
    }

    private void validateTx(BtcTransaction btcTx) {
        if (!activations.isActive(ConsensusRule.RSKIP378)) {
            return;
        }

        int btcTxVSize = BridgeUtils.estimateUnsignedSegwitTxVSize(btcTx, federation);
        if (btcTxVSize > MAX_STANDARD_TX_SIZE_ALLOWED) {
            logger.warn("Btc tx {} vSize is {} which exceeds the max tx size allowed of {} vbytes", btcTx.getHash(), btcTxVSize, MAX_STANDARD_TX_SIZE_ALLOWED);
            throw new Wallet.ExceededMaxTransactionSize();
        }
    }

    private BtcTransaction setDefaultReleaseTxConfig() {
        // Build a tx and send request and configure it
        BtcTransaction btcTx = new BtcTransaction(params);
        if (activations.isActive(ConsensusRule.RSKIP201)) {
            btcTx.setVersion(BTC_TX_VERSION_2);
        }

        return btcTx;
    }

    private SendRequest setSrConfiguration(SendRequestConfigurator sendRequestConfigurator, BtcTransaction btcTx) {
        SendRequest sr = SendRequest.forTx(btcTx);
        // Default settings
        setDefaultSettings(sr);
        // Specific settings
        sendRequestConfigurator.configure(sr);

        if (federation.getFormatVersion() == FederationFormatVersion.P2SH_P2WSH_ERP_FEDERATION.getFormatVersion()) {
            sr.signInputs = false;
            sr.isSegwitCompatible = true;
        }

        return sr;
    }

    private void setDefaultSettings(SendRequest sr) {
        sr.missingSigsMode = Wallet.MissingSigsMode.USE_OP_ZERO;
        sr.feePerKb = feePerKb;
        sr.shuffleOutputs = false;
        sr.recipientsPayFees = true;
    }

    private void completeTx(SendRequest sr) throws InsufficientMoneyException {
        wallet.completeTx(sr);

        if (!sr.isSegwitCompatible) {
            return;
        }

        addBaseScriptForSegwitTxInputs(sr.tx);
    }

    private void addBaseScriptForSegwitTxInputs(BtcTransaction tx) {
        for (int i = 0; i < tx.getInputs().size(); i++) {
            TransactionInput txInput = tx.getInput(i);
            RedeemData redeemData = txInput.getConnectedRedeemData(wallet);
            checkNotNull(redeemData, "Transaction exists in wallet that we cannot redeem: %s", txInput.getOutpoint().getHash());
            Script redeemScript = redeemData.redeemScript;

            addSpendingFederationBaseScript(tx, i, redeemScript, federation.getFormatVersion());
        }
    }

    public enum Response {
        SUCCESS,
        INSUFFICIENT_MONEY,
        COULD_NOT_ADJUST_DOWNWARDS,
        DUSTY_SEND_REQUESTED,
        EXCEED_MAX_TRANSACTION_SIZE,
        UTXO_PROVIDER_EXCEPTION
    }
}
