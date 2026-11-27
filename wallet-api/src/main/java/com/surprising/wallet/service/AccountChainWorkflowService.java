package com.surprising.wallet.service;

import com.surprising.wallet.common.signing.NearOperation;

import com.surprising.wallet.chain.aptos.AptosTransactionService;
import com.surprising.wallet.chain.cardano.CardanoTransactionService;
import com.surprising.wallet.chain.evm.EvmAccountTransactionService;
import com.surprising.wallet.chain.hypercore.HyperCoreTransactionService;
import com.surprising.wallet.chain.model.ChainCollectionRecord;
import com.surprising.wallet.chain.monero.MoneroTransactionService;
import com.surprising.wallet.chain.near.NearTransactionService;
import com.surprising.wallet.chain.polkadot.PolkadotTransactionService;
import com.surprising.wallet.chain.solana.SolanaTransactionService;
import com.surprising.wallet.chain.sui.SuiTransactionService;
import com.surprising.wallet.chain.ton.TonTransactionService;
import com.surprising.wallet.chain.xrp.XrpTransactionService;
import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainAddressRecord;
import com.surprising.wallet.common.chain.CollectionCandidateRecord;
import com.surprising.wallet.common.chain.TokenDefinition;
import com.surprising.wallet.common.chain.WithdrawalOrderRecord;
import com.surprising.wallet.repository.ChainAddressRepository;
import com.surprising.wallet.repository.ChainProfileRepository;
import com.surprising.wallet.repository.CollectionRecordRepository;
import com.surprising.wallet.repository.Evm7702ConfigRepository;
import com.surprising.wallet.repository.TokenConfigRepository;
import com.surprising.wallet.repository.WithdrawalOrderRepository;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * 账户链提现、归集与确认用例；Monero 在同一串行任务内先执行扫描。
 * 各链的发送、领取和确认规则不同，入口显式委托对应交易服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccountChainWorkflowService {
    /** 每次提现最多处理 20 笔 */
    private static final int WITHDRAW_LIMIT = 20;
    /** 每次确认最多处理 50 笔 */
    private static final int CONFIRM_LIMIT = 50;
    /** 每次归集最多处理 20 笔 */
    private static final int COLLECTION_LIMIT = 20;
    /** 签名状态过期时间 10 分钟 */
    private static final Duration SIGNING_STALE_TIMEOUT = Duration.ofMinutes(10);

    private final ChainProfileRepository chainProfileRepository;
    private final Evm7702ConfigRepository evm7702ConfigRepository;
    private final WithdrawalOrderRepository withdrawalOrderRepository;
    private final CollectionRecordRepository collectionRecordRepository;
    private final WithdrawalClaimService withdrawalClaimService;
    private final EvmBatchOwnershipService evmBatchOwnershipService;
    private final CollectionPlanningService collectionPlanningService;
    private final CollectionAdmissionService collectionAdmissionService;
    private final TokenConfigRepository tokenConfigRepository;
    private final ChainAddressRepository chainAddressRepository;

    private final WalletRuntimeConfigService runtimeConfigService;
    private final AccountChainDepositWorkflow depositWorkflow;
    private final AccountChainAssetService assets;
    private final TronAccountChainService tronWorkflow;

    /** EVM 链交易服务 */
    private final EvmAccountTransactionService evmTransactionService;
    /** HyperCore 链交易服务 */
    private final HyperCoreTransactionService hyperCoreTransactionService;
    /** Solana 链交易服务 */
    private final SolanaTransactionService solanaTransactionService;
    /** Aptos 链交易服务 */
    private final AptosTransactionService aptosTransactionService;
    /** Sui 链交易服务 */
    private final SuiTransactionService suiTransactionService;
    /** TON 链交易服务 */
    private final TonTransactionService tonTransactionService;
    /** XRP 链交易服务 */
    private final XrpTransactionService xrpTransactionService;
    /** Cardano 链交易服务 */
    private final CardanoTransactionService cardanoTransactionService;
    /** Monero 链交易服务 */
    private final MoneroTransactionService moneroTransactionService;
    /** NEAR 链交易服务 */
    private final NearTransactionService nearTransactionService;
    /** Polkadot 链交易服务 */
    private final PolkadotTransactionService polkadotTransactionService;
    private final WithdrawalSettlementService settlements;

    /**
     * Monero 专用工作流：扫描 -> 提现 -> 确认提现 -> 归集 -> 确认归集。
     */
    public void moneroWorkflow() {
        depositWorkflow.confirmMoneroObserved();
        moneroTransactionService.recoverObserved();
        AccountChainProfile profile = chainProfileRepository.findAccountByChain("XMR")
                .orElse(null);
        if (profile == null) {
            return;
        }
        processSingleAccountChain(profile);
    }

    /** 批量处理所有已启用账户链的待签名提现。 */
    public void processWithdrawals() {
        for (AccountChainProfile profile : runtimeConfigService.enabledAccountProfiles()) {
            processWithdrawals(profile);
        }
    }

    /** 批量确认所有已启用账户链的已发送提现。 */
    public void confirmWithdrawals() {
        for (AccountChainProfile profile : runtimeConfigService.enabledAccountProfiles()) {
            confirmWithdrawals(profile);
        }
    }

    /** 批量创建并签名所有已启用账户链的归集交易。 */
    public void processCollections() {
        for (AccountChainProfile profile : runtimeConfigService.enabledAccountProfiles()) {
            processCollections(profile);
        }
    }

    /** 批量确认所有已启用账户链的归集交易。 */
    public void confirmCollections() {
        for (AccountChainProfile profile : runtimeConfigService.enabledAccountProfiles()) {
            confirmCollections(profile);
        }
    }
    private void processSingleAccountChain(AccountChainProfile profile) {
        depositWorkflow.scan(profile);
        processWithdrawals(profile);
        confirmWithdrawals(profile);
        processCollections(profile);
        confirmCollections(profile);
    }

    private void processWithdrawals(AccountChainProfile profile) {
        recoverUnknownWithdrawals(profile);
        if (!runtimeConfigService.isTaskEnabled(profile.getChain(), WalletRuntimeConfigService.TASK_WITHDRAW)) {
            return;
        }
        if ("evm".equalsIgnoreCase(profile.getFamily())
                && evm7702ConfigRepository.existsManagedBatchWithdrawal(profile.getChain(), profile.getNetwork())) {
            return;
        }
        int stale = withdrawalOrderRepository.markStaleSigningUnknown(profile.getChain(), Instant.now().minus(SIGNING_STALE_TIMEOUT));
        if (stale > 0) {
            log.warn("marked stale signing withdrawals as broadcast-unknown: chain={} count={}",
                    profile.getChain(), stale);
        }
        for (WithdrawalOrderRecord order : withdrawalOrderRepository.listForSigning(profile.getChain(), WITHDRAW_LIMIT)) {
            try {
                processWithdrawal(profile, order);
            } catch (Exception e) {
                log.warn("account-chain withdrawal failed: chain={} orderNo={} error={}",
                        order.getChain(), order.getOrderNo(), e.getMessage(), e);
            }
        }
    }
    private void confirmWithdrawals(AccountChainProfile profile) {
        for (WithdrawalOrderRecord order : withdrawalOrderRepository.listByStatus(profile.getChain(), "SENT", CONFIRM_LIMIT)) {
            try {
                confirmWithdrawal(profile, order);
            } catch (Exception e) {
                log.warn("account-chain withdrawal confirmation failed: chain={} orderNo={} error={}",
                        order.getChain(), order.getOrderNo(), e.getMessage(), e);
            }
        }
    }
    private void processCollections(AccountChainProfile profile) {
        recoverUnknownCollections(profile);
        if (!runtimeConfigService.isTaskEnabled(profile.getChain(), WalletRuntimeConfigService.TASK_COLLECTION)) {
            return;
        }
        if ("evm".equalsIgnoreCase(profile.getFamily())
                && evm7702ConfigRepository.existsManaged(profile.getChain(), profile.getNetwork())
                && !evm7702ConfigRepository.existsActive(profile.getChain(), profile.getNetwork())) {
            return;
        }
        createCollectionCandidates(profile);
        for (ChainCollectionRecord record : collectionRecordRepository.listForSigning(profile.getChain(), COLLECTION_LIMIT)) {
            try {
                processCollection(profile, record);
            } catch (Exception e) {
                collectionRecordRepository.markSigningUnknown(record.getTenantId(),record.getChain(),record.getCollectionNo(),e.getClass().getSimpleName());
                log.warn("account-chain collection failed: chain={} collectionNo={} error={}",
                        record.getChain(), record.getCollectionNo(), e.getMessage(), e);
            }
        }
    }
    private void recoverUnknownWithdrawals(AccountChainProfile profile) {
        if (!supportsUnknownRecovery(profile)) {
            return;
        }
        withdrawalOrderRepository.markStaleSigningUnknown(profile.getChain(), Instant.now().minus(SIGNING_STALE_TIMEOUT));
        for (var pending : withdrawalOrderRepository.listByStatus(profile.getChain(), "BROADCAST_UNKNOWN", CONFIRM_LIMIT)) {
            recoverUnknownOperation(profile, pending.getTenantId(), pending.getOrderNo(), true);
        }
    }

    private void recoverUnknownCollections(AccountChainProfile profile) {
        if (!supportsUnknownRecovery(profile)) {
            return;
        }
        collectionRecordRepository.markStaleSigningUnknown(profile.getChain(), Instant.now().minus(SIGNING_STALE_TIMEOUT));
        for (var pending : collectionRecordRepository.listByStatus(profile.getChain(), "BROADCAST_UNKNOWN", CONFIRM_LIMIT)) {
            recoverUnknownOperation(profile, pending.getTenantId(), pending.getCollectionNo(), false);
        }
    }

    private static boolean supportsUnknownRecovery(AccountChainProfile profile) {
        if ("evm".equalsIgnoreCase(profile.getFamily())) {
            return true;
        }
        return switch (profile.getChain()) {
            case "TRON", "XRP", "HYPERCORE", "SOLANA", "APTOS", "SUI", "NEAR", "DOT", "ADA", "TON", "XMR" -> true;
            default -> false;
        };
    }

    private void recoverUnknownOperation(AccountChainProfile profile, UUID tenantId, String referenceNo, boolean withdrawal) {
        try {
            if ("evm".equalsIgnoreCase(profile.getFamily())) {
                var operation = new EvmSubmissionService.Operation(tenantId, referenceNo,
                        withdrawal ? EvmSubmissionService.Kind.WITHDRAWAL : EvmSubmissionService.Kind.COLLECTION);
                if (!evmTransactionService.recover(operation, profile.getChain())) {
                    evmTransactionService.releaseUnsigned(operation, profile.getChain());
                }
                return;
            }
            switch (profile.getChain()) {
                case "TRON" -> {
                    var op = new TronSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? TronSubmissionService.Kind.WITHDRAWAL : TronSubmissionService.Kind.COLLECTION);
                    if (!tronWorkflow.recover(op)) tronWorkflow.releaseUnsigned(op);
                }
                case "XRP" -> {
                    var op = new XrpSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? XrpSubmissionService.Kind.WITHDRAWAL : XrpSubmissionService.Kind.COLLECTION);
                    if (!xrpTransactionService.recover(op)) xrpTransactionService.releaseUnsigned(op);
                }
                case "HYPERCORE" -> {
                    var op = new HyperCoreSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? HyperCoreSubmissionService.Kind.WITHDRAWAL : HyperCoreSubmissionService.Kind.COLLECTION);
                    if (!hyperCoreTransactionService.recover(op)) hyperCoreTransactionService.releaseUnsigned(op);
                }
                case "SOLANA" -> {
                    var op = new SolanaSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? SolanaSubmissionService.Kind.WITHDRAWAL : SolanaSubmissionService.Kind.COLLECTION);
                    if (!solanaTransactionService.recover(op)) solanaTransactionService.releaseUnsigned(op);
                }
                case "APTOS" -> {
                    var op = new AptosSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? AptosSubmissionService.Kind.WITHDRAWAL : AptosSubmissionService.Kind.COLLECTION);
                    if (!aptosTransactionService.recover(op)) aptosTransactionService.releaseUnsigned(op);
                }
                case "SUI" -> {
                    var op = new SuiSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? SuiSubmissionService.Kind.WITHDRAWAL : SuiSubmissionService.Kind.COLLECTION);
                    if (!suiTransactionService.recover(op)) suiTransactionService.releaseUnsigned(op);
                }
                case "NEAR" -> {
                    var op = new NearOperation(tenantId, referenceNo,
                            withdrawal ? NearOperation.Kind.WITHDRAWAL : NearOperation.Kind.COLLECTION);
                    if (!nearTransactionService.recover(op)) nearTransactionService.releaseUnsigned(op);
                }
                case "DOT" -> {
                    var op = new PolkadotSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? PolkadotSubmissionService.Kind.WITHDRAWAL : PolkadotSubmissionService.Kind.COLLECTION);
                    if (!polkadotTransactionService.recover(op)) polkadotTransactionService.releaseUnsigned(op);
                }
                case "ADA" -> {
                    var op = new CardanoSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? CardanoSubmissionService.Kind.WITHDRAWAL : CardanoSubmissionService.Kind.COLLECTION);
                    if (!cardanoTransactionService.recover(op)) cardanoTransactionService.releaseUnsigned(op);
                }
                case "TON" -> {
                    var op = new TonSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? TonSubmissionService.Kind.WITHDRAWAL : TonSubmissionService.Kind.COLLECTION);
                    if (!tonTransactionService.recover(op)) tonTransactionService.releaseUnsigned(op);
                }
                case "XMR" -> {
                    var op = new MoneroSubmissionService.Operation(tenantId, referenceNo,
                            withdrawal ? MoneroSubmissionService.Kind.WITHDRAWAL : MoneroSubmissionService.Kind.COLLECTION);
                    if (!moneroTransactionService.recover(op)) moneroTransactionService.releaseUnsigned(op);
                }
                default -> { }
            }
        } catch (Exception error) {
            log.warn("{} {} recovery pending: {}", profile.getChain(), withdrawal ? "withdrawal" : "collection", referenceNo);
        }
    }

    private void confirmCollections(AccountChainProfile profile) {
        for (ChainCollectionRecord record : collectionRecordRepository.listByStatus(profile.getChain(), "SENT", CONFIRM_LIMIT)) {
            try {
                confirmCollection(profile, record);
            } catch (Exception e) {
                log.warn("account-chain collection confirmation failed: chain={} collectionNo={} error={}",
                        record.getChain(), record.getCollectionNo(), e.getMessage(), e);
            }
        }
    }
    private void processWithdrawal(AccountChainProfile profile, WithdrawalOrderRecord order) {
        UUID tenantId = Objects.requireNonNull(order.getTenantId(), "withdrawal tenantId is required");
        ChainAddressRecord from = assets.requireAddress(tenantId, order.getChain(), order.getAssetSymbol(), order.getFromAddress());
        int claimed = ("evm".equalsIgnoreCase(profile.getFamily()) || "TRON".equals(profile.getChain()) || "XRP".equals(profile.getChain()) || "HYPERCORE".equals(profile.getChain()) || "SOLANA".equals(profile.getChain()) || "APTOS".equals(profile.getChain()) || "TON".equals(profile.getChain()) || "SUI".equals(profile.getChain()) || "NEAR".equals(profile.getChain()) || "DOT".equals(profile.getChain()) || "ADA".equals(profile.getChain()) || "XMR".equals(profile.getChain()))
                ? withdrawalClaimService.claimDurable(tenantId,order.getChain(),order.getOrderNo(),from.getAddress())
                : withdrawalClaimService.claim(tenantId,order.getChain(),order.getOrderNo(),from.getAddress());
        if (claimed != 1) {
            return;
        }
        try {
            String txHash = dispatchWithdrawal(profile, order, from);
            if (txHash == null || txHash.isBlank()) {
                throw new IllegalStateException("withdrawal broadcast returned empty tx hash");
            }
            if ("XMR".equals(profile.getChain())) return; // Native submission owns the durable original SENT transition.
            if (withdrawalOrderRepository.markSent(tenantId, order.getChain(), order.getOrderNo(), from.getAddress(), txHash) != 1) {
                throw new IllegalStateException("withdrawal state changed before SENT: " + order.getOrderNo());
            }
        } catch (Exception e) {
            withdrawalOrderRepository.markBroadcastUnknown(tenantId, order.getChain(), order.getOrderNo(), from.getAddress(), e.getMessage());
            throw new IllegalStateException(e);
        }
    }

    private String dispatchWithdrawal(AccountChainProfile profile, WithdrawalOrderRecord order,
                                      ChainAddressRecord from) throws Exception {
        String chain = profile.getChain();
        if ("evm".equalsIgnoreCase(profile.getFamily())) {
            if (assets.isNative(profile, order.getAssetSymbol())) {
                return evmTransactionService.sendNative(new EvmSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),EvmSubmissionService.Kind.WITHDRAWAL), chain, from, order.getToAddress(), order.getAmount());
            }
            TokenDefinition token = assets.requireToken(profile, order.getAssetSymbol());
            return evmTransactionService.sendToken(new EvmSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),EvmSubmissionService.Kind.WITHDRAWAL), chain, from, token, order.getToAddress(), order.getAmount());
        }
        return switch (chain) {
            case "SOLANA" -> solanaTransactionService.send(new SolanaSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),SolanaSubmissionService.Kind.WITHDRAWAL),from);
            case "APTOS" -> aptosTransactionService.send(new AptosSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),AptosSubmissionService.Kind.WITHDRAWAL),from);
            case "SUI" -> suiTransactionService.send(new SuiSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),SuiSubmissionService.Kind.WITHDRAWAL),from);
            case "TON" -> tonTransactionService.send(new TonSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),TonSubmissionService.Kind.WITHDRAWAL),from);
            case "XRP" -> assets.isNative(profile, order.getAssetSymbol())
                    ? xrpTransactionService.sendNative(new XrpSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),XrpSubmissionService.Kind.WITHDRAWAL),from, order.getToAddress(), order.getAmount())
                    : xrpTransactionService.sendIssuedCurrency(
                    new XrpSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),XrpSubmissionService.Kind.WITHDRAWAL),from, assets.requireToken(profile, order.getAssetSymbol()), order.getToAddress(), order.getAmount());
            case "ADA" -> cardanoTransactionService.send(new CardanoSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),CardanoSubmissionService.Kind.WITHDRAWAL),from);
            case "DOT" -> polkadotTransactionService.send(new PolkadotSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),PolkadotSubmissionService.Kind.WITHDRAWAL),from);
            case "XMR" -> {
                if (!assets.isNative(profile, order.getAssetSymbol())) {
                    throw new IllegalStateException("Monero tokens are not supported");
                }
                yield moneroTransactionService.send(new MoneroSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),MoneroSubmissionService.Kind.WITHDRAWAL),from);
            }
            case "NEAR" -> nearTransactionService.send(new NearOperation(order.getTenantId(),order.getOrderNo(),NearOperation.Kind.WITHDRAWAL),from);
            case "HYPERCORE" -> hyperCoreTransactionService.send(new HyperCoreSubmissionService.Operation(order.getTenantId(),order.getOrderNo(),HyperCoreSubmissionService.Kind.WITHDRAWAL),from);
            case "TRON" -> tronWorkflow.broadcast(profile, order, from);
            default -> throw new IllegalStateException("unsupported account-chain withdrawal: " + chain);
        };
    }
    private void confirmWithdrawal(AccountChainProfile profile, WithdrawalOrderRecord order) throws Exception {
        UUID tenantId = Objects.requireNonNull(order.getTenantId(), "withdrawal tenantId is required");
        if ("evm".equalsIgnoreCase(profile.getFamily())
                && evmBatchOwnershipService.withdrawalPending(tenantId, order.getId())) {
            return;
        }
        if ("evm".equalsIgnoreCase(profile.getFamily())) {
            evmTransactionService.confirmWithdrawal(tenantId, order.getChain(), order.getOrderNo());
            return;
        }
        switch (profile.getChain()) {
            case "SOLANA" -> solanaTransactionService.confirmWithdrawal(tenantId, order.getOrderNo());
            case "APTOS" -> aptosTransactionService.confirmWithdrawal(tenantId, order.getOrderNo());
            case "SUI" -> suiTransactionService.confirmWithdrawal(tenantId, order.getOrderNo());
            case "TON" -> tonTransactionService.confirmWithdrawal(tenantId, order.getOrderNo());
            case "XRP" -> xrpTransactionService.confirmWithdrawal(tenantId, profile, order.getOrderNo());
            case "ADA" -> cardanoTransactionService.confirmWithdrawal(tenantId,order.getOrderNo());
            case "DOT" -> polkadotTransactionService.confirmWithdrawal(tenantId,order.getOrderNo());
            case "XMR" -> moneroTransactionService.confirmWithdrawal(tenantId,order.getOrderNo());
            case "NEAR" -> nearTransactionService.confirmWithdrawal(tenantId,order.getOrderNo());
            case "HYPERCORE" -> hyperCoreTransactionService.confirmWithdrawal(tenantId,
                    order.getOrderNo(), order.getTxHash());
            case "TRON" -> tronWorkflow.confirmWithdrawal(profile, order);
            default -> {
            }
        }
    }
    private void createCollectionCandidates(AccountChainProfile profile) {
        List<CollectionCandidateRecord> candidates = collectionPlanningService.candidates(profile.getChain(), BigDecimal.ZERO, COLLECTION_LIMIT);
        if (candidates.isEmpty()) {
            return;
        }
        BigDecimal evmFeeReserve = "evm".equalsIgnoreCase(profile.getFamily())
                ? evmTransactionService.estimateCollectionFeeReserve(profile.getChain(),
                        tokenConfigRepository.listDefinitions(profile.getChain(), profile.getNetwork()).size())
                : BigDecimal.ZERO;
        BigDecimal nativeReserve = candidates.stream().anyMatch(candidate -> assets.isNative(profile, candidate.getAssetSymbol()))
                ? assets.collectionFeeReserve(profile, evmFeeReserve) : BigDecimal.ZERO;
        for (CollectionCandidateRecord candidate : candidates) {
            BigDecimal amount = assets.collectionAmount(profile, candidate, nativeReserve);
            if (amount.signum() <= 0) {
                continue;
            }
            try {
                collectionAdmissionService.create(candidate.getTenantId(),candidate.getCustodyAddressId(),
                        collectionNo(candidate,amount),candidate.getChain(),candidate.getAssetSymbol(),
                        candidate.getAddress(),amount,BigDecimal.ZERO,null);
            } catch (IllegalStateException unavailable) {
                log.warn("tenant collection destination unavailable: tenant={} chain={} asset={} reason={}",
                        candidate.getTenantId(),candidate.getChain(),candidate.getAssetSymbol(),unavailable.getMessage());
            }
        }
    }
    private void processCollection(AccountChainProfile profile, ChainCollectionRecord record) throws Exception {
        if ("evm".equalsIgnoreCase(profile.getFamily())
                && evm7702ConfigRepository.existsManaged(profile.getChain(), profile.getNetwork())) {
            return;
        }
        ChainAddressRecord from = assets.requireAddress(record.getChain(), record.getAssetSymbol(), record.getFromAddress());
        if ("evm".equalsIgnoreCase(profile.getFamily())) {
            if (collectionRecordRepository.claimSigningDurable(record.getTenantId(), record.getChain(), record.getCollectionNo()) != 1) {
                return;
            }
            String txHash = assets.isNative(profile, record.getAssetSymbol())
                    ? evmTransactionService.sendNative(new EvmSubmissionService.Operation(record.getTenantId(),record.getCollectionNo(),EvmSubmissionService.Kind.COLLECTION), record.getChain(), from, record.getToAddress(), record.getAmount())
                    : evmTransactionService.sendToken(
                            new EvmSubmissionService.Operation(record.getTenantId(),record.getCollectionNo(),EvmSubmissionService.Kind.COLLECTION), record.getChain(),
                            from,
                            assets.requireToken(profile, record.getAssetSymbol()),
                            record.getToAddress(),
                            record.getAmount());
            collectionRecordRepository.updateStatus(record.getTenantId(), record.getChain(), record.getCollectionNo(), "SENT", txHash, null, null);
            return;
        }
        switch (profile.getChain()) {
            case "SOLANA" -> solanaTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "APTOS" -> aptosTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "SUI" -> suiTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "TON" -> tonTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "XRP" -> {
                if (assets.isNative(profile, record.getAssetSymbol())) {
                    xrpTransactionService.collectNative(record.getTenantId(), record.getCollectionNo(), from,
                            record.getToAddress(), record.getAmount());
                } else {
                    xrpTransactionService.collectIssuedCurrency(
                            record.getTenantId(), record.getCollectionNo(), from,
                            assets.requireToken(profile, record.getAssetSymbol()),
                            record.getToAddress(), record.getAmount());
                }
            }
            case "ADA" -> cardanoTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "DOT" -> polkadotTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "XMR" -> moneroTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "NEAR" -> nearTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "HYPERCORE" -> hyperCoreTransactionService.collect(record.getTenantId(),record.getCollectionNo(),from);
            case "TRON" -> tronWorkflow.processCollection(profile, record, from);
            default -> {
            }
        }
    }
    private void confirmCollection(AccountChainProfile profile, ChainCollectionRecord record) throws Exception {
        if ("evm".equalsIgnoreCase(profile.getFamily())) {
            if (evmBatchOwnershipService.collectionPending(record.getTenantId(), record.getId())) {
                return;
            }
            evmTransactionService.confirmCollection(
                    record.getTenantId(), record.getChain(), record.getCollectionNo());
            return;
        }
        switch (profile.getChain()) {
            case "SOLANA" -> solanaTransactionService.confirmCollection(
                    record.getTenantId(), record.getCollectionNo());
            case "APTOS" -> aptosTransactionService.confirmCollection(
                    record.getTenantId(), record.getCollectionNo());
            case "SUI" -> suiTransactionService.confirmCollection(
                    record.getTenantId(), record.getCollectionNo());
            case "TON" -> tonTransactionService.confirmCollection(record.getTenantId(),record.getCollectionNo());
            case "XRP" -> xrpTransactionService.confirmCollection(
                    record.getTenantId(), profile, record.getCollectionNo());
            case "ADA" -> cardanoTransactionService.confirmCollection(record.getTenantId(),record.getCollectionNo());
            case "DOT" -> polkadotTransactionService.confirmCollection(record.getTenantId(),record.getCollectionNo());
            case "XMR" -> moneroTransactionService.confirmCollection(record.getTenantId(),record.getCollectionNo());
            case "NEAR" -> nearTransactionService.confirmCollection(record.getTenantId(),record.getCollectionNo());
            case "HYPERCORE" -> hyperCoreTransactionService.confirmCollection(
                    record.getTenantId(), record.getCollectionNo(), record.getTxHash());
            case "TRON" -> tronWorkflow.confirmCollection(profile, record);
            default -> {
            }
        }
    }
    private String collectionNo(CollectionCandidateRecord candidate, BigDecimal amount) {
        String basis = candidate.getChain() + "|" + candidate.getAssetSymbol() + "|"
                + candidate.getAccountId() + "|" + candidate.getAddress() + "|"
                + amount.stripTrailingZeros().toPlainString();
        return "COLL-" + candidate.getChain() + "-" + candidate.getAssetSymbol() + "-"
                + shortHash(basis);
    }
    private String shortHash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < 8; i++) {
                builder.append(String.format("%02x", digest[i]));
            }
            return builder.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("missing SHA-256 digest", e);
        }
    }
}
