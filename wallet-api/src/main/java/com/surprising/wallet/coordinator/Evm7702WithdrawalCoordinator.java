package com.surprising.wallet.coordinator;

import com.surprising.wallet.chain.model.TokenConfiguration;
import com.surprising.wallet.common.chain.ChainAddressRecord;
import com.surprising.wallet.chain.evm.Evm7702PayoutReceiptParser;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.web3j.crypto.Hash;
import org.web3j.utils.Numeric;
import java.math.BigDecimal;
import com.surprising.wallet.chain.model.ChainAsset;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import com.surprising.wallet.chain.evm.Evm7702SignedBatchTransaction;
import com.surprising.wallet.chain.evm.EvmFeeSupport;
import com.surprising.wallet.service.CustodyGasAccountingService;
import com.surprising.wallet.service.WithdrawalSettlementService;
import com.surprising.wallet.service.HotWalletReservationLifecycleService;
import com.surprising.wallet.service.HotWalletPayoutClaimSourceService;
import com.surprising.wallet.repository.*;
import com.surprising.wallet.service.Evm7702ConfigurationService;
import com.surprising.wallet.repository.Evm7702ConfigRepository.Configuration;
import com.surprising.wallet.chain.model.EvmBroadcastAttempt;
import lombok.RequiredArgsConstructor;
import com.surprising.wallet.common.chain.WithdrawalOrderRecord;

/**
 * EIP-7702 提现批次事务：领取、签名事实、状态转换与资金结算共同提交或回滚。
 */
@Component
@RequiredArgsConstructor
public class Evm7702WithdrawalCoordinator {

    private final Evm7702ConfigRepository runtimeConfigRepository;
    private final ChainProfileRepository chainProfileRepository;
    private final WithdrawalOrderRepository withdrawalOrderRepository;
    private final CustodyWithdrawalRepository custodyWithdrawalRepository;
    private final ChainAssetRepository chainAssetRepository;
    private final TokenConfigRepository tokenConfigRepository;
    private final ChainAddressRepository chainAddressRepository;
    private final CustodyGasAccountRepository gasAccountRepository;
    private final CustodyAddressRepository custodyAddressRepository;
    private final EvmWithdrawalBatchRepository batchRepository;
    private final EvmWithdrawalBatchItemRepository batchItemRepository;
    private final EvmWithdrawalBatchAttemptRepository batchAttemptRepository;
    private final Evm7702PayoutAccountRepository payoutAccountRepository;

    private static final int MAX_ITEM_FAILURES = 3;
    private final CustodyGasAccountingService gasAccounting;
    private final CustodyGasUsageRepository gasUsages;
    private final LedgerBalanceRepository ledgerBalanceRepository;
    private final com.surprising.wallet.service.Evm7702SigningService mpc;
    private final com.surprising.wallet.service.CustodyCryptoService crypto;
    private final EvmCollectionBatchRepository otherBatches;
    private final tools.jackson.databind.ObjectMapper json;
    private final EvmNonceRepository nonces;
    private final WithdrawalSettlementService settlements;
    private final HotWalletReservationLifecycleService hotReservations;
    private final HotWalletPayoutClaimSourceService hotClaimSources;
    private final CustodyTenantChainTableRepository tenantChains;
    private final Evm7702ConfigurationService configurations;

    public static com.surprising.wallet.service.Evm7702SigningService.Operation operation(Batch batch) {
        return new com.surprising.wallet.service.Evm7702SigningService.Operation(batch.tenantId(),batch.id(),batch.chain(),
                com.surprising.wallet.common.signing.MpcSignCommand.BusinessType.WITHDRAWAL);
    }

    @Transactional(rollbackFor = Throwable.class)
    public com.surprising.wallet.service.Evm7702SigningService.Plan reserveSigningPlan(Batch batch,Object preparation,
            BigInteger pendingNonce) {
        requireOriginalClaim(batch);
        return mpc.reserve(operation(batch),batch.config().chainId().longValueExact(),batch.relayerChainAddress(),pendingNonce,preparation);
    }

    @Transactional(rollbackFor = Throwable.class)
    public com.surprising.wallet.service.Evm7702SigningService.OuterPayload reserveOuter(Batch batch,
            org.web3j.crypto.RawTransaction raw,long estimatedGas,BigDecimal fee) {
        requireOriginalClaim(batch);
        var payload=mpc.reserveOuter(operation(batch),raw,estimatedGas,fee);
        for (ClaimedItem item : batch.items()) {
            gasUsages.find(batch.tenantId(),"WITHDRAWAL",item.custodyWithdrawalId()).ifPresent(usage ->
                    gasAccounting.release(usage.tenantId(),usage.operationType(),usage.operationId(),"fee consolidated into original MPC batch "+batch.id()));
        }
        gasAccounting.reserve(batch.tenantId(),"WITHDRAWAL_BATCH",batch.id(),payload.reservedFee());
        return payload;
    }

    /** Verified selected bytes, batch ownership/hash, items and recovery receipt commit before RPC. */
    @Transactional(rollbackFor = Throwable.class)
    public Evm7702SignedBatchTransaction persistSignedAttempt(Batch batch) {
        requireOriginalClaim(batch);
        batchRepository.lockGasOperation(batch.tenantId(),batch.id()).orElseThrow();
        var signed=mpc.selected(operation(batch));
        var existing=batchRepository.find(batch.tenantId(),batch.id()).orElseThrow();
        if(existing.canonicalTxHash()!=null) {
            if(!existing.canonicalTxHash().equalsIgnoreCase(signed.transactionHash()))throw new IllegalStateException("selected batch hash changed");
            return signed;
        }
        var selected=mpc.outerPayload(operation(batch));
        var raw=selected.raw();
        var dynamic=(org.web3j.crypto.transaction.type.Transaction1559)raw.getTransaction();
        var prepared=mpc.preparation(operation(batch),com.surprising.wallet.common.signing.Evm7702PayoutPayload.class);
        var attempt=new PreparedAttempt(batch.tenantId(),batch.id(),selected.estimatedGas(),raw.getGasLimit().longValueExact(),
                dynamic.getMaxFeePerGas(),dynamic.getMaxPriorityFeePerGas(),raw.getNonce(),signed.transactionHash(),
                Hash.sha3(Numeric.prependHexPrefix(raw.getData())),crypto.encrypt(signed.rawTransaction()),"custody-v1", prepared.authorization()!=null, prepared.authorization()==null?null:prepared.authorization().nonce(),
                prepared.request().operationNonce(),Instant.ofEpochSecond(prepared.request().deadline().longValueExact()));
        saveSignedAttempt(batch,attempt);
        if(batchRepository.markPrepared(batch.tenantId(),batch.id(),signed.transactionHash())!=1)
            throw new IllegalStateException("selected batch raw/hash transition failed");
        batchAttemptRepository.markUnknown(batch.tenantId(),batch.id(),"PREPARED","original selected MPC transaction awaits broadcast/reconciliation");
        return signed;
    }

    private void requireOriginalClaim(Batch batch) {
        String original=batchRepository.claimPayload(batch.tenantId(),batch.id()).orElseThrow();
        if(!json.readTree(original).equals(json.readTree(json.writeValueAsString(batch))))
            throw new IllegalArgumentException("batch differs from its immutable original claim");
    }

    /**
     * 按回执逐笔校验和结算提现；成功项入账，失败项按次数进入重试或最终失败状态。
     */
    @Transactional(rollbackFor = Throwable.class)
    public void complete(
            PendingBatch batch,
            String txHash,
            BigInteger gasUsed,
            BigInteger effectiveGasPrice,
            BigInteger l2Fee,
            BigInteger l1Fee,
            BigInteger operatorFee,
            BigInteger blockNumber,
            String blockHash,
            List<Evm7702PayoutReceiptParser.ItemResult> results) {
        List<BatchItemIdentity> expected = listBatchItems(batch.tenantId(), batch.batchId());
        if (expected.size() != results.size()) {
            throw new IllegalStateException("payout receipt item count does not match batch");
        }
        int failures = 0;
        for (int index = 0; index < expected.size(); index++) {
            BatchItemIdentity item = expected.get(index);
            Evm7702PayoutReceiptParser.ItemResult result = results.get(index);
            if (item.itemIndex() != result.itemIndex() ||
                    !java.util.Arrays.equals(
                    item.withdrawalId(),
                    result.withdrawalId()) ||
                    !item.token().equalsIgnoreCase(result.token()) ||
                    !item.recipient().equalsIgnoreCase(result.recipient()) ||
                    !item.amountAtomic().equals(result.requestedAmount())) {
                throw new IllegalStateException("payout result identity does not match persisted withdrawal");
            }
            if (result.success()) {
                if (batchItemRepository.markResult(
                        batch.tenantId(), batch.batchId(), index,
                        result.actualReceived(), result.logIndex(), null, "CONFIRMED") != 1) {
                    throw new IllegalStateException("payout item completion transition failed");
                }
                if (!settlements.confirm(batch.tenantId(), batch.chain(), item.orderNo(), txHash)) {
                    throw new IllegalStateException("withdrawal was already settled outside its payout batch");
                }
            } else {
                failures++;
                int attempts = batchItemRepository.countFailedAttempts(item.withdrawalOrderId()) + 1;
                String nextItemStatus = attempts >= MAX_ITEM_FAILURES ? "FAILED" : "RETRYABLE";
                if (batchItemRepository.markResult(
                        batch.tenantId(), batch.batchId(), index,
                        result.actualReceived(), result.logIndex(), result.errorHash(), nextItemStatus) != 1) {
                    throw new IllegalStateException("failed payout item transition failed");
                }
                String error = "EIP-7702 payout item failed: " + result.errorHash() + " (attempt " + attempts + "/" + MAX_ITEM_FAILURES + ")";
                if (attempts >= MAX_ITEM_FAILURES) {
                    if (!ledgerBalanceRepository.release(
                            batch.chain(),
                            item.assetSymbol(),
                            item.debitAccountId(),
                            item.amount().add(item.fee()),
                            batch.tenantId())) {
                        throw new IllegalStateException("failed payout locked balance is inconsistent");
                    }
                    if (withdrawalOrderRepository.markFailed(item.tenantId(), item.withdrawalOrderId(), truncate(error, 1000)) != 1) {
                        throw new IllegalStateException("unable to mark failed payout withdrawal");
                    }
                    hotReservations.close(item.tenantId(), batch.chain(), item.orderNo(), "FAILED");
                } else if (withdrawalOrderRepository.markRetrying(item.tenantId(), item.withdrawalOrderId(), truncate(error, 1000)) != 1) {
                    throw new IllegalStateException("unable to retry failed payout withdrawal");
                }
            }
        }
        BigDecimal actualFee = actualFee(batch.chain(), l2Fee, l1Fee, operatorFee);
        BigInteger totalFee = l2Fee.add(l1Fee).add(operatorFee);
        String status = failures == 0 ? "CONFIRMED" : failures == results.size() ? "FAILED" : "PARTIAL_FAILED";
        if (batchRepository.complete(
                batch.tenantId(),
                batch.batchId(),
                txHash,
                status,
                gasUsed,
                effectiveGasPrice,
                l2Fee,
                l1Fee,
                operatorFee,
                totalFee,
                actualFee,
                blockNumber,
                blockHash,
                null,
                null) != 1) {
            throw new IllegalStateException("payout batch completion transition failed");
        }
        batchAttemptRepository.markConfirmed(batch.tenantId(), batch.batchId(), txHash);
        var row = batchRepository.find(batch.tenantId(), batch.batchId()).orElseThrow();
        if(payoutAccountRepository.markCompleted(
                batch.tenantId(),
                row.chain(),
                row.hotWallet(),
                Boolean.TRUE.equals(row.authorizationIncluded()),
                row.authorizationNonce(),
                row.operationNonce().add(BigInteger.ONE),
                txHash,
                claimed(batch.tenantId(),batch.batchId()).orElseThrow().config().payoutDelegateAddress(),
                row.delegateVersion())!=1)
            throw new IllegalStateException("original payout account completion projection is missing");
        gasAccounting.settle(batch.tenantId(), "WITHDRAWAL_BATCH", batch.batchId(), actualFee, "EVM_RECEIPT", txHash);
    }

    /**
     * 处理整笔 EIP-7702 提现交易回滚，释放达到最终失败阈值的锁定余额并记录批次回执。
     */
    @Transactional(rollbackFor = Throwable.class)
    public void completeReverted(
            PendingBatch batch,
            String txHash,
            BigInteger gasUsed,
            BigInteger effectiveGasPrice,
            BigInteger l2Fee,
            BigInteger l1Fee,
            BigInteger operatorFee,
            BigInteger blockNumber,
            String blockHash,
            String errorHash) {
        List<BatchItemIdentity> items = listBatchItems(batch.tenantId(), batch.batchId());
        for (BatchItemIdentity item : items) {
            int attempts = batchItemRepository.countFailedAttempts(item.withdrawalOrderId()) + 1;
            String nextStatus = attempts >= MAX_ITEM_FAILURES ? "FAILED" : "RETRYABLE";
            if (batchItemRepository.markReverted(batch.tenantId(), batch.batchId(), item.itemIndex(), nextStatus, errorHash) != 1) {
                throw new IllegalStateException("reverted payout item transition failed");
            }
            String error = "EIP-7702 payout transaction reverted: " + errorHash + " (attempt " + attempts + "/" + MAX_ITEM_FAILURES + ")";
            if (attempts >= MAX_ITEM_FAILURES) {
                if (!ledgerBalanceRepository.release(
                        batch.chain(),
                        item.assetSymbol(),
                        item.debitAccountId(),
                        item.amount().add(item.fee()),
                        batch.tenantId())) {
                    throw new IllegalStateException("reverted payout locked balance is inconsistent");
                }
                if (withdrawalOrderRepository.markFailed(item.tenantId(), item.withdrawalOrderId(), truncate(error, 1000)) != 1) {
                    throw new IllegalStateException("unable to fail reverted payout withdrawal");
                }
                hotReservations.close(item.tenantId(), batch.chain(), item.orderNo(), "FAILED");
            } else if (withdrawalOrderRepository.markRetrying(item.tenantId(), item.withdrawalOrderId(), truncate(error, 1000)) != 1) {
                throw new IllegalStateException("unable to retry reverted payout withdrawal");
            }
        }
        BigDecimal actualFee = actualFee(batch.chain(), l2Fee, l1Fee, operatorFee);
        BigInteger totalFee = l2Fee.add(l1Fee).add(operatorFee);
        if (batchRepository.complete(
                batch.tenantId(),
                batch.batchId(),
                txHash,
                "FAILED",
                gasUsed,
                effectiveGasPrice,
                l2Fee,
                l1Fee,
                operatorFee,
                totalFee,
                actualFee,
                blockNumber,
                blockHash,
                "OUTER_REVERTED",
                errorHash) != 1) {
            throw new IllegalStateException("reverted payout batch completion transition failed");
        }
        batchAttemptRepository.markFailed(batch.tenantId(), batch.batchId(), txHash, "OUTER_REVERTED", errorHash);
        var row = batchRepository.find(batch.tenantId(), batch.batchId()).orElseThrow();
        String delegateAddress=claimed(batch.tenantId(),batch.batchId()).orElseThrow().config().payoutDelegateAddress();
        if(payoutAccountRepository.markReverted(
                batch.tenantId(),
                row.chain(),
                row.hotWallet(),
                Boolean.TRUE.equals(row.authorizationIncluded()),
                row.authorizationNonce(),
                row.operationNonce(),
                txHash,
                delegateAddress,
                row.delegateVersion())!=1)
            throw new IllegalStateException("original payout account revert projection is missing");
        gasAccounting.settle(batch.tenantId(), "WITHDRAWAL_BATCH", batch.batchId(), actualFee, "EVM_REVERTED_RECEIPT", txHash);
    }

    /**
     * 收敛签名和广播之前失败的批次，释放每笔提现锁定余额并触发失败状态对账。
     *
     * <p>该路径没有链上交易，也没有批次 Gas 预留；只有订单从未决状态第一次变为 FAILED
     * 时才释放余额，重复恢复同一批次不会重复释放资金。</p>
     */
    @Transactional(rollbackFor = Throwable.class)
    public void failUnbroadcast(UnbroadcastBatch batch) {
        var operation=new com.surprising.wallet.service.Evm7702SigningService.Operation(batch.tenantId(),batch.batchId(),batch.chain(),
                com.surprising.wallet.common.signing.MpcSignCommand.BusinessType.WITHDRAWAL);
        if(mpc.plan(operation).isPresent())throw new IllegalStateException("admitted MPC payout cannot refund as unsigned");

        List<BatchItemIdentity> items = listBatchItems(batch.tenantId(), batch.batchId());
        String error = batch.errorMessage() == null ? "EIP-7702 payout preparation failed" : batch.errorMessage();
        for (BatchItemIdentity item : items) {
            int transitioned = withdrawalOrderRepository.markPreBroadcastFailed(
                    item.tenantId(),
                    item.withdrawalOrderId(),
                    truncate(error, 1000));
            if (transitioned == 1) {
                if (!ledgerBalanceRepository.release(
                        batch.chain(),
                        item.assetSymbol(),
                        item.debitAccountId(),
                        item.amount().add(item.fee()),
                        item.tenantId())) {
                    throw new IllegalStateException("pre-broadcast payout locked balance is inconsistent");
                }
            } else if (!isTerminalWithdrawal(item)) {
                throw new IllegalStateException("pre-broadcast payout withdrawal failure transition lost");
            }
            hotReservations.close(item.tenantId(), batch.chain(), item.orderNo(), "FAILED");
            int itemUpdated = batchItemRepository.markPreBroadcastFailed(
                    item.tenantId(),
                    item.batchId(),
                    item.itemIndex(),
                    "PREPARATION_FAILED");
            if (itemUpdated != 1 && !"FAILED".equalsIgnoreCase(item.status())) {
                throw new IllegalStateException("pre-broadcast payout item failure transition lost");
            }
        }
        if (batchRepository.markFailedIfUnbroadcast(batch.tenantId(), batch.batchId(), "PREPARATION_FAILED", truncate(error, 1000)) == 0) {
            throw new IllegalStateException("pre-broadcast payout batch failure transition lost");
        }
    }

    /**
     * 按链上原子费用和数据库中的原生资产精度计算提现批次账务费用。
     */
    private BigDecimal actualFee(String chain, BigInteger l2Fee, BigInteger l1Fee, BigInteger operatorFee) {
        var profile = chainProfileRepository.listProfiles(false).stream().filter(row -> row.getChain().equals(chain)).findFirst().orElseThrow();
        var asset = chainAssetRepository.findDefinition(
                chain,
                profile.getNativeSymbol()).orElseThrow(() -> new IllegalStateException("missing active native chain_asset for " + chain));
        if (!Boolean.TRUE.equals(asset.getNativeAsset()) || asset.getDecimals() == null) {
            throw new IllegalStateException("invalid native chain_asset for " + chain);
        }
        return EvmFeeSupport.atomicToNative(l2Fee.add(l1Fee).add(operatorFee), asset.getDecimals(), java.math.RoundingMode.UP);
    }

    @Transactional(rollbackFor = Throwable.class)
    public Optional<Batch> claimNextBatch(String chain, String network) {
        var resolved = configurations.requireActive(chain, network);
        nonces.lock7702Chain(chain,network);
        if(batchRepository.existsPending(chain,network) || otherBatches.existsPending(chain,network))return Optional.empty();
        Configuration config = resolved.config();
        if (!config.batchWithdrawalEnabled()) {
            return Optional.empty();
        }
        List<ChainAsset> assets = chainAssetRepository.listActiveByChain(chain);
        List<TokenConfiguration> tokens = tokenConfigRepository.listEnabled(chain, network);
        var candidates = withdrawalOrderRepository.listClaimable(chain, 500);
        CandidateGroup group = null;
        Map<UUID,Boolean> openTenants=new HashMap<>();
        for (var order : candidates) {
            if (!openTenants.computeIfAbsent(order.getTenantId(),
                    tenant -> tenantChains.lockWithdrawalRoutingEnabled(tenant, chain))) continue;
            CandidateGroup candidate = mapCandidate(order, chain, network, assets, tokens);
            if (candidate == null) {
                continue;
            }
            Instant createdAt = order.getCreatedAt();
            boolean oldEnough = !createdAt.isAfter(Instant.now().minusMillis(config.withdrawalMaxWaitMs()));
            boolean sibling = candidates.stream().anyMatch(other -> !order.getId().equals(other.getId()) &&
                    java.util.Objects.equals(
                    order.getTenantId(),
                    other.getTenantId()) &&
                    String.valueOf(order.getAssetSymbol()).equalsIgnoreCase(String.valueOf(other.getAssetSymbol())) &&
                    String.valueOf(order.getFromAddress()).equalsIgnoreCase(String.valueOf(other.getFromAddress())));
            if (oldEnough || sibling) {
                group = candidate;
                break;
            }
        }
        if (group == null) {
            return Optional.empty();
        }
        List<ClaimedItem> items = new ArrayList<>();
        for (var order : candidates) {
            if (!group.tenantId().equals(order.getTenantId()) ||
                    !group.assetSymbol().equalsIgnoreCase(String.valueOf(order.getAssetSymbol())) ||
                    !group.hotWallet().equalsIgnoreCase(String.valueOf(order.getFromAddress()))) {
                continue;
            }
            var custodyRows = custodyWithdrawalRepository.listByOrder(
                    group.tenantId(),
                    order.getId());
            if (custodyRows.isEmpty()) {
                continue;
            }
            var custody = custodyRows.get(0);
            BigDecimal amount = order.getAmount();
            BigInteger atomic;
            try {
                atomic = amount.movePointRight(group.decimals()).toBigIntegerExact();
            } catch (ArithmeticException e) {
                throw new IllegalStateException("withdrawal amount exceeds asset precision", e);
            }
            if (atomic.signum() <= 0) {
                throw new IllegalStateException("withdrawal amount must be positive");
            }
            UUID custodyWithdrawalId = custody.id();
            items.add(new ClaimedItem(
                    order.getId(),
                    custodyWithdrawalId,
                    custody.custodyAddressId(),
                    order.getOrderNo(),
                    order.getToAddress(),
                    amount,
                    order.getFee(),
                    atomic,
                    order.getDebitAccountId(),
                    Numeric.hexStringToByteArray(withdrawalHash(group.tenantId(), custodyWithdrawalId))));
            if (items.size() >= config.withdrawalMaxBatchItems()) {
                break;
            }
        }
        if (items.isEmpty()) {
            return Optional.empty();
        }
        UUID batchId = UUID.randomUUID();
        String batchHash = Numeric.toHexString(Hash.sha3((group.tenantId() + ":WITHDRAWAL:" + batchId).getBytes(StandardCharsets.UTF_8)));
        if(payoutAccountRepository.upsert(
                UUID.randomUUID(),
                group.tenantId(),
                chain,
                network,
                group.hotChainAddress().getId(),
                group.hotWallet())!=1)
            throw new IllegalStateException("payout authority projection changed identity");
        Instant deadline = Instant.now().plusSeconds(config.signatureTtlSeconds());
        Batch batch = new Batch(
                batchId,
                group.tenantId(),
                chain,
                network,
                group.assetSymbol(),
                group.tokenContract(),
                group.decimals(),
                group.hotWallet(),
                batchHash,
                deadline,
                group.hotChainAddress(),
                config,
                resolved.relayer(),
                List.copyOf(items));
        batchRepository.insert(
                batchId,
                group.tenantId(),
                chain,
                network,
                group.assetSymbol(),
                group.tokenContract(),
                group.decimals(),
                group.hotWallet(),
                config.relayerAddress(),
                config.version(),
                batchHash,
                items.size(),
                json.writeValueAsString(batch));
        for (int index = 0; index < items.size(); index++) {
            ClaimedItem item = items.get(index);
            if (batchItemRepository.insert(
                    UUID.randomUUID(),
                    group.tenantId(),
                    batchId,
                    index,
                    item.withdrawalOrderId(),
                    item.custodyWithdrawalId(),
                    Numeric.toHexString(item.withdrawalId()),
                    item.recipient(),
                    group.tokenContract(),
                    item.amountAtomic()) != 1) {
                throw new IllegalStateException("withdrawal batch item insert failed");
            }
            if (withdrawalOrderRepository.claimSigning(group.tenantId(), item.withdrawalOrderId()) != 1) {
                throw new IllegalStateException("withdrawal item claim lost");
            }
        }
        return Optional.of(batch);
    }

    /** Resume the original public batch without consulting active configuration or reconstructing items. */
    public Optional<Batch> claimed(UUID tenantId, UUID batchId) {
        return batchRepository.claimPayload(tenantId, batchId).map(payload -> json.readValue(payload, Batch.class));
    }

    public List<Batch> listSigning(String chain, String network, int limit) {
        return batchRepository.listSigning(chain, network, limit).stream()
                .map(payload -> json.readValue(payload, Batch.class)).toList();
    }

    private void saveSignedAttempt(Batch batch, PreparedAttempt attempt) {
        if (!batch.tenantId().equals(attempt.tenantId()) || !batch.id().equals(attempt.batchId())) {
            throw new IllegalArgumentException("payout attempt tenant/batch mismatch");
        }
        if (batchRepository.markSigning(
                batch.tenantId(),
                batch.id(),
                attempt.authorizationIncluded(),
                attempt.authorizationNonce(),
                attempt.operationNonce(),
                Timestamp.from(attempt.signatureDeadline()),
                attempt.estimatedGas(),
                attempt.gasLimit(),
                attempt.maxFeePerGas(),
                attempt.maxPriorityFeePerGas()) != 1) {
            throw new IllegalStateException("payout batch is not lock-owned for signing");
        }
        if (batchItemRepository.markSigned(batch.tenantId(), batch.id()) != batch.items().size()) {
            throw new IllegalStateException("not all payout items were prepared for signing");
        }
        batchAttemptRepository.insert(
                UUID.randomUUID(),
                batch.tenantId(),
                batch.id(),
                attempt.relayerNonce(),
                attempt.txHash(),
                attempt.maxFeePerGas(),
                attempt.maxPriorityFeePerGas(),
                attempt.gasLimit(),
                attempt.calldataHash(),
                attempt.signedTxCiphertext(),
                attempt.encryptionKeyVersion());
    }

    @Transactional(rollbackFor = Throwable.class)
    public void markSubmitted(UUID tenantId, UUID batchId, String txHash) {
        if (batchRepository.markSubmitted(tenantId, batchId, txHash) != 1) {
            throw new IllegalStateException("payout submission transition failed");
        }
        batchAttemptRepository.markSubmitted(tenantId, batchId, txHash);
        batchItemRepository.markSubmitted(tenantId, batchId);
        for (var item : batchItemRepository.listByBatch(tenantId, batchId)) {
            withdrawalOrderRepository.markSent(tenantId, item.withdrawalOrderId(), txHash);
        }
    }

    @Transactional(rollbackFor = Throwable.class)
    public void markBroadcastUnknown(UUID tenantId, UUID batchId, String code, String message) {
        String text = truncate(message, 1000);
        batchRepository.markBroadcastUnknown(tenantId, batchId, code, text);
        batchAttemptRepository.markUnknown(tenantId, batchId, code, text);
    }

    @Transactional(rollbackFor = Throwable.class)
    public void markRecoveryError(EvmBroadcastAttempt attempt, String code, String message) {
        String text = truncate(message, 1000);
        batchAttemptRepository.markRecoveryError(attempt.tenantId(), attempt.batchId(), attempt.txHash(), code, text);
        batchRepository.markRecoveryError(attempt.tenantId(), attempt.batchId(), code, text);
    }

    @Transactional(rollbackFor = Throwable.class)
    public void releaseUnbroadcastBatch(Batch batch, String code, String message) {
        if(mpc.plan(operation(batch)).isPresent())throw new IllegalStateException("admitted MPC batch cannot be released as unsigned");
        int attempts = batchAttemptRepository.countByBatch(batch.tenantId(), batch.id());
        if (attempts != 0) {
            throw new IllegalStateException("signed payout batch cannot be released");
        }
        String text = truncate(message, 1000);
        for (var item : batchItemRepository.listCreated(batch.tenantId(), batch.id())) {
            if (withdrawalOrderRepository.markRetrying(
                    batch.tenantId(),
                    item.withdrawalOrderId(),
                    text) != 1) {
                throw new IllegalStateException("unbroadcast payout withdrawal retry transition failed");
            }
            batchItemRepository.markRetryable(batch.tenantId(), batch.id(), item.itemIndex(), code);
        }
        if (batchRepository.markFailedIfLocked(batch.tenantId(), batch.id(), code, text) != 1) {
            throw new IllegalStateException("unbroadcast payout batch failure transition failed");
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    private CandidateGroup mapCandidate(
            WithdrawalOrderRecord order,
            String chain,
            String network,
            List<ChainAsset> assets,
            List<TokenConfiguration> tokens) {
        UUID tenantId = order.getTenantId();
        String assetSymbol = String.valueOf(order.getAssetSymbol());
        ChainAsset asset = assets.stream().filter(row -> assetSymbol.equalsIgnoreCase(row.getSymbol())).findFirst().orElse(null);
        if (asset == null) {
            return null;
        }
        boolean nativeAsset = Boolean.TRUE.equals(asset.getNativeAsset());
        TokenConfiguration token = tokens.stream().filter(row -> assetSymbol.equalsIgnoreCase(row.symbol())).findFirst().orElse(null);
        if (!nativeAsset && token == null) {
            return null;
        }
        ChainAddressRecord hot = chainAddressRepository.findEnabledByTenantAndAddress(
                tenantId,
                chain,
                String.valueOf(order.getFromAddress())).orElse(null);
        if (hot == null) return null;
        boolean claimable="HOT_WITHDRAW".equals(hot.getWalletRole())
                ? hotClaimSources.isClaimable(tenantId, chain, network, assetSymbol, hot)
                : hasActiveGasAddress(tenantId, chain, String.valueOf(order.getFromAddress()));
        if (!claimable) {
            return null;
        }
        return new CandidateGroup(
                tenantId,
                assetSymbol,
                String.valueOf(order.getFromAddress()),
                nativeAsset ? "0x0000000000000000000000000000000000000000" : token.contractAddress(),
                asset.getDecimals(),
                hot);
    }

    /**
     * 判断租户链上提现来源是否为启用的 Gas 托管地址。
     */
    private boolean hasActiveGasAddress(UUID tenantId, String chain, String address) {
        for (var gas : gasAccountRepository.listActiveByTenantAndChain(tenantId, chain)) {
            var custody = custodyAddressRepository.findFullByTenantAndId(
                    tenantId,
                    gas.custodyAddressId()).orElse(null);
            if (custody != null &&
                    "ACTIVE".equals(custody.status()) &&
                    address.equalsIgnoreCase(String.valueOf(custody.address()))) {
                return true;
            }
        }
        return false;
    }

    private static String withdrawalHash(UUID tenantId, UUID custodyWithdrawalId) {
        return Numeric.toHexString(Hash.sha3((tenantId + ":WITHDRAWAL:" + custodyWithdrawalId).getBytes(StandardCharsets.UTF_8)));
    }

    private List<BatchItemIdentity> listBatchItems(UUID tenantId, UUID batchId) {
        return batchItemRepository.listByBatch(tenantId, batchId).stream().map(item -> {
            long orderId = item.withdrawalOrderId();
            var order = withdrawalOrderRepository.findById(tenantId, orderId).orElseThrow();
            return new BatchItemIdentity(
                    tenantId,
                    batchId,
                    item.itemIndex(),
                    orderId,
                    item.custodyWithdrawalId(),
                    order.getOrderNo(),
                    Numeric.hexStringToByteArray(item.withdrawalIdHash()),
                    item.tokenContract(),
                    item.recipient(),
                    item.requestedAmountAtomic(),
                    order.getAssetSymbol(),
                    order.getAmount(),
                    order.getFee(),
                    order.getDebitAccountId(),
                    item.status());
        }).toList();
    }

    /**
     * 判断提现订单是否已经进入不需要再次扣账的终态。
     */
    private boolean isTerminalWithdrawal(BatchItemIdentity item) {
        return withdrawalOrderRepository.findById(
                item.tenantId(),
                item.withdrawalOrderId()).map(row -> Set.of(
                "FAILED",
                "CONFIRMED").contains(String.valueOf(row.getStatus()))).orElse(false);
    }

    private record CandidateGroup(
            UUID tenantId,
            String assetSymbol,
            String hotWallet,
            String tokenContract,
            int decimals,
            ChainAddressRecord hotChainAddress) {
    }

    public record ClaimedItem(
            long withdrawalOrderId,
            UUID custodyWithdrawalId,
            UUID custodyAddressId,
            String orderNo,
            String recipient,
            BigDecimal amount,
            BigDecimal fee,
            BigInteger amountAtomic,
            String debitAccountId,
            byte[] withdrawalId) {

        public ClaimedItem {
            withdrawalId = withdrawalId.clone();
        }

        @Override
        public byte[] withdrawalId() {
            return withdrawalId.clone();
        }
    }

    public record Batch(
            UUID id,
            UUID tenantId,
            String chain,
            String network,
            String assetSymbol,
            String tokenContract,
            int tokenDecimals,
            String hotWallet,
            String batchHash,
            Instant signatureDeadline,
            ChainAddressRecord hotChainAddress,
            Configuration config,
            ChainAddressRecord relayerChainAddress,
            List<ClaimedItem> items) {
    }

    public record PreparedAttempt(
            UUID tenantId,
            UUID batchId,
            long estimatedGas,
            long gasLimit,
            BigInteger maxFeePerGas,
            BigInteger maxPriorityFeePerGas,
            BigInteger relayerNonce,
            String txHash,
            String calldataHash,
            String signedTxCiphertext,
            String encryptionKeyVersion,
            boolean authorizationIncluded,
            BigInteger authorizationNonce,
            BigInteger operationNonce,
            Instant signatureDeadline) {
    }

    public record PendingBatch(
            UUID tenantId,
            UUID batchId,
            String chain,
            String txHash,
            String status,
            String hotWallet,
            int requiredConfirmations) {
    }

    /**
     * 没有签名尝试和链上交易的预广播失败批次。
     */
    public record UnbroadcastBatch(UUID tenantId, UUID batchId, String chain, String network, String errorCode, String errorMessage) {
    }

    private record BatchItemIdentity(
            UUID tenantId,
            UUID batchId,
            int itemIndex,
            long withdrawalOrderId,
            UUID custodyWithdrawalId,
            String orderNo,
            byte[] withdrawalId,
            String token,
            String recipient,
            BigInteger amountAtomic,
            String assetSymbol,
            BigDecimal amount,
            BigDecimal fee,
            String debitAccountId,
            String status) {

        public BatchItemIdentity {
            withdrawalId = withdrawalId.clone();
        }

        @Override
        public byte[] withdrawalId() {
            return withdrawalId.clone();
        }
    }

}
