package com.surprising.wallet.approval.config;

import com.surprising.wallet.common.rpc.ChainRpcProperties;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 复用 common 模块的 {@code chain-rpc.yaml} 节点配置，与 wallet-api 共享节点池。
 */
@Configuration
public class ApprovalSharedRpcConfiguration {

    @Bean
    @ConfigurationProperties(prefix = "sw.chain-rpc")
    public ChainRpcProperties chainRpcProperties() {
        return new ChainRpcProperties();
    }

    @Bean
    public ChainRpcRegistry chainRpcRegistry(ChainRpcProperties properties,
                                             @Value("${sw.app.env.name:dev}") String environment) {
        return new ChainRpcRegistry(properties, environment);
    }
}
