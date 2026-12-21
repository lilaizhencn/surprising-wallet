package com.surprising.wallet.config;

import com.surprising.wallet.common.rpc.ChainRpcProperties;
import com.surprising.wallet.common.rpc.ChainRpcRegistry;
import com.surprising.wallet.common.rpc.ChainRpcTransport;
import com.surprising.wallet.common.rpc.JsonRpcWebSocketPool;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

/**
 * 装配 common 模块的统一链 RPC 配置、连接池与多平台传输层。
 */
@Configuration
public class ChainRpcConfiguration {

    @Bean
    @ConfigurationProperties(prefix = "sw.chain-rpc")
    public ChainRpcProperties chainRpcProperties() {
        return new ChainRpcProperties();
    }

    @Bean(destroyMethod = "close")
    public JsonRpcWebSocketPool jsonRpcWebSocketPool(ObjectMapper objectMapper,
                                                     ChainRpcProperties properties) {
        Duration timeout = properties.getDefaultTimeout() == null
                ? Duration.ofSeconds(15)
                : properties.getDefaultTimeout();
        return new JsonRpcWebSocketPool(objectMapper, Duration.ofSeconds(10), timeout, 20L);
    }

    @Bean
    public ChainRpcRegistry chainRpcRegistry(ChainRpcProperties properties,
                                             @Value("${sw.app.env.name:dev}") String environment) {
        return new ChainRpcRegistry(properties, environment);
    }

    @Bean
    public ChainRpcTransport chainRpcTransport(ChainRpcRegistry registry,
                                               JsonRpcWebSocketPool wsPool,
                                               ObjectMapper objectMapper,
                                               ChainRpcProperties properties) {
        return new ChainRpcTransport(registry, wsPool, objectMapper, properties);
    }
}
