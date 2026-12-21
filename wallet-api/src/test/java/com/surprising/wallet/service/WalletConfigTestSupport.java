package com.surprising.wallet.service;

import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.common.rpc.ChainRpcProperties;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import com.surprising.wallet.common.rpc.ChainRpcTransport;
import com.surprising.wallet.common.rpc.JsonRpcWebSocketPool;
import com.surprising.wallet.repository.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/** Configuration fixtures use the same required constructors as the application. */
public final class WalletConfigTestSupport {
    private WalletConfigTestSupport() { }

    public static void register(AnnotationConfigApplicationContext context, JdbcTemplate jdbc,
                                WalletRuntimeConfigService runtime) {
        var mapper = mapper();
        var registry = ChainRpcRegistry.ofNodes("test", List.of());
        var transport = new ChainRpcTransport(registry, new JsonRpcWebSocketPool(mapper), mapper, new ChainRpcProperties());
        var rpcClient = new WalletRpcClient(mapper, new ChainRpcNodeService(transport));
        context.registerBean(ChainRpcRegistry.class, () -> registry);
        context.registerBean(ChainRpcTransport.class, () -> transport);
        context.registerBean(WalletConfigIdentityGuard.class, () -> identityGuard(jdbc));
        context.registerBean(WalletRpcConfigService.class, () -> new WalletRpcConfigService(
                new ChainProfileRepository(jdbc), registry, transport, "test", rpcClient));
        context.registerBean(WalletTokenConfigService.class, () -> new WalletTokenConfigService(
                runtime, new ChainProfileRepository(jdbc), registry,
                new ChainAssetRepository(jdbc), new TokenConfigRepository(jdbc),
                context.getBean(WalletConfigIdentityGuard.class), new CustodyAuditRepository(jdbc), mapper, "test", rpcClient, manager(jdbc)));
        context.registerBean(WalletChainConfigService.class, () -> new WalletChainConfigService(
                new ChainProfileRepository(jdbc), registry,
                new ChainAssetRepository(jdbc), new TokenConfigRepository(jdbc),
                context.getBean(WalletConfigIdentityGuard.class), new CustodyAuditRepository(jdbc), mapper, "test",
                context.getBean(WalletRpcConfigService.class), context.getBean(WalletTokenConfigService.class)));
    }

    public static WalletTokenConfigService tokens(JdbcTemplate jdbc, WalletRuntimeConfigService runtime) {
        var mapper = mapper();
        var registry = ChainRpcRegistry.ofNodes("test", List.of());
        var transport = new ChainRpcTransport(registry, new JsonRpcWebSocketPool(mapper), mapper, new ChainRpcProperties());
        var rpcClient = new WalletRpcClient(mapper, new ChainRpcNodeService(transport));
        return new WalletTokenConfigService(runtime, new ChainProfileRepository(jdbc),
                registry, new ChainAssetRepository(jdbc), new TokenConfigRepository(jdbc),
                identityGuard(jdbc), new CustodyAuditRepository(jdbc), mapper, "test", rpcClient, manager(jdbc));
    }

    public static ChainRpcNode testRpcNode(String chain, String network, String url) {
        return ChainRpcNode.builder().chain(chain).network(network).environment("test")
                .nodeLabel("test-rpc").purpose("rpc").connectionType("HTTP_JSON_RPC")
                .rpcUrl(url).authType("NONE").priority(10).minRequestIntervalMs(0).enabled(true).build();
    }

    private static WalletConfigIdentityGuard identityGuard(JdbcTemplate jdbc) {
        return new WalletConfigIdentityGuard(new ChainAddressRepository(jdbc), new LedgerBalanceRepository(jdbc),
                new DepositRecordRepository(jdbc), new WithdrawalOrderRepository(jdbc), new CollectionRecordRepository(jdbc), new CustodyAddressRepository(jdbc));
    }

    private static tools.jackson.databind.ObjectMapper mapper() {
        return new tools.jackson.databind.ObjectMapper();
    }

    private static org.springframework.transaction.PlatformTransactionManager manager(JdbcTemplate jdbc) {
        return new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource());
    }
}
