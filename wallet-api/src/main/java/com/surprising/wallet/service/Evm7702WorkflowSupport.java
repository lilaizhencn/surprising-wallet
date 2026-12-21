package com.surprising.wallet.service;

import com.surprising.wallet.chain.evm.EvmFeeSupport;
import com.surprising.wallet.chain.evm.EvmTransactionReceipt;
import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.repository.ChainAssetRepository;
import com.surprising.wallet.repository.ChainProfileRepository;
import com.surprising.wallet.repository.Evm7702ConfigRepository;
import com.surprising.wallet.sdk.signing.MpcEvmTransactionCodec;
import org.web3j.crypto.RawTransaction;
import org.web3j.protocol.Web3j;
import org.web3j.utils.Numeric;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * EIP-7702 归集与提现工作流共享的无状态链上校验、费率与目标扫描工具。
 */
final class Evm7702WorkflowSupport {
    private Evm7702WorkflowSupport() {
    }

    static void requireChain(Web3j web3j, AccountChainProfile profile, BigInteger chainId) throws Exception {
        if (!chainId.equals(BigInteger.valueOf(profile.getChainId()))
                || !chainId.equals(web3j.ethChainId().send().getChainId())) {
            throw new IllegalStateException("RPC/config/profile chain identity mismatch");
        }
    }

    static BigInteger gasLimit(BigInteger estimated, BigInteger blockGasLimit,
                               Evm7702ConfigRepository.Configuration config, BigInteger minimum) {
        BigInteger limit = new BigDecimal(estimated)
                .multiply(config.gasLimitMultiplier())
                .setScale(0, RoundingMode.UP)
                .toBigIntegerExact();
        BigInteger cap = BigInteger.valueOf(config.maxBatchGas())
                .min(new BigDecimal(blockGasLimit).multiply(config.blockGasRatio()).toBigInteger());
        if (limit.compareTo(cap) > 0 || limit.compareTo(minimum) < 0) {
            throw new IllegalStateException("estimated batch gas exceeds safety bounds");
        }
        return limit;
    }

    static int nativeDecimals(ChainAssetRepository chainAssetRepository, AccountChainProfile profile) {
        var asset = chainAssetRepository.findDefinition(profile.getChain(), profile.getNativeSymbol())
                .orElseThrow(() -> new IllegalStateException("missing active native chain_asset for " + profile.getChain()));
        if (!Boolean.TRUE.equals(asset.getNativeAsset()) || asset.getDecimals() == null) {
            throw new IllegalStateException("invalid native chain_asset for " + profile.getChain());
        }
        return asset.getDecimals();
    }

    static BigInteger computeOuterFeeAndRequireBalance(Web3j web3j, AccountChainProfile profile,
                                                       String relayerAddress, BigInteger gasLimit,
                                                       BigInteger maxFeePerGas, RawTransaction raw,
                                                       long chainId) throws Exception {
        BigInteger fee = gasLimit.multiply(maxFeePerGas)
                .add(EvmFeeSupport.estimateUnsignedSeparateL1Fee(
                        web3j, profile, relayerAddress, MpcEvmTransactionCodec.unsignedPayload(raw, chainId)))
                .add(EvmFeeSupport.estimateOperatorFee(web3j, profile, relayerAddress, gasLimit));
        EvmFeeSupport.requireBalance(web3j, relayerAddress, fee, "EIP-7702 relayer");
        return fee;
    }

    static BigInteger effectiveGasPrice(EvmTransactionReceipt receipt) {
        return receipt.getEffectiveGasPrice() == null
                ? BigInteger.ZERO
                : Numeric.decodeQuantity(receipt.getEffectiveGasPrice());
    }

    static EvmFeeSupport.FeeComponents actualFee(Web3j web3j, AccountChainProfile profile,
                                                 EvmTransactionReceipt receipt,
                                                 BigInteger effectiveGasPrice) {
        return EvmFeeSupport.actualFee(
                web3j,
                profile,
                receipt.getFrom(),
                receipt.getGasUsed(),
                effectiveGasPrice,
                receipt.getBlockNumber(),
                receipt.getL1Fee(),
                receipt.getGasUsedForL1(),
                receipt.getOperatorFeeScalar(),
                receipt.getOperatorFeeConstant());
    }

    static <T> List<T> listRuntimeTargets(ChainProfileRepository profiles,
                                          Evm7702ConfigRepository configurations,
                                          Predicate<Evm7702ConfigRepository.Configuration> configFilter,
                                          BiPredicate<String, String> hasPending,
                                          BiFunction<AccountChainProfile, Boolean, T> factory) {
        List<AccountChainProfile> evmProfiles = profiles.listProfiles(false).stream()
                .filter(p -> "evm".equalsIgnoreCase(p.getFamily()))
                .sorted(Comparator.comparing(AccountChainProfile::getChain).thenComparing(AccountChainProfile::getNetwork))
                .toList();
        var definitions = configurations.listAll();
        List<T> result = new ArrayList<>();
        for (var profile : evmProfiles) {
            String chain = profile.getChain();
            String network = profile.getNetwork();
            var matching = definitions.stream()
                    .filter(row -> chain.equals(row.chain()) && network.equals(row.network()))
                    .filter(configFilter)
                    .toList();
            boolean active = Boolean.TRUE.equals(profile.getEnabled())
                    && matching.stream().anyMatch(row -> "ACTIVE".equals(row.status()));
            boolean managed = matching.stream().anyMatch(row -> Set.of("ACTIVE", "PAUSED").contains(row.status()));
            if (managed || hasPending.test(chain, network)) {
                result.add(factory.apply(profile, active));
            }
        }
        return result;
    }
}
