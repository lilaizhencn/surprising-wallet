package com.surprising.wallet.testutil;

import com.surprising.wallet.common.chain.AccountChainProfile;
import com.surprising.wallet.common.chain.ChainRpcNode;
import com.surprising.wallet.repository.ChainProfileRepository;
import com.surprising.wallet.service.ChainRpcNodeService;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.Mockito.*;

/** Local endpoints enter through the same profile, routing, failover and authentication code. */
public final class RpcTestSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private RpcTestSupport() { }

    public static ChainProfileRepository profiles(String chain) {
        var repository = mock(ChainProfileRepository.class);
        when(repository.findAccountByChain(chain)).thenReturn(Optional.of(AccountChainProfile.builder()
                .chain(chain).network("test").enabled(true).build()));
        return repository;
    }

    public static ChainRpcNode node(String chain, String url) {
        return ChainRpcNode.builder().chain(chain).network("test").environment("dev")
                .purpose("all").rpcUrl(url).authType("none").enabled(true).build();
    }

    public static ChainRpcNodeService nodes(String chain, String url) {
        return nodes(node(chain, url));
    }

    public static ChainRpcNodeService nodes(ChainRpcNode node) {
        if (node.getEnvironment() == null || node.getEnvironment().isBlank()) {
            node.setEnvironment("dev");
        }
        if (node.getPurpose() == null || node.getPurpose().isBlank()) {
            node.setPurpose("all");
        }
        return ChainRpcNodeService.forNodes("dev", List.of(node), MAPPER);
    }

    public static ChainRpcNodeService nodes(String chain, Map<String, ChainRpcNode> byPurpose) {
        List<ChainRpcNode> list = new ArrayList<>();
        byPurpose.forEach((purpose, node) -> {
            node.setChain(chain);
            if (node.getNetwork() == null || node.getNetwork().isBlank()) {
                node.setNetwork("test");
            }
            if (node.getEnvironment() == null || node.getEnvironment().isBlank()) {
                node.setEnvironment("dev");
            }
            node.setPurpose(purpose);
            list.add(node);
        });
        return ChainRpcNodeService.forNodes("dev", list, MAPPER);
    }
}
