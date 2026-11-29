package com.example.perfume_budget.entitlement;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.RedisSentinelConfiguration;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.RedisClusterConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** BILL-01c Security low carried into BILL-01b: the dedicated short-timeout client copies only STANDALONE settings. */
class RedisDedicatedClientTest {

    @Test
    void aSentinelOrClusterSharedFactory_isUsedAsIs_noDedicatedClientIsBuilt() {
        LettuceConnectionFactory sentinel = new LettuceConnectionFactory(new RedisSentinelConfiguration("master", Set.of("127.0.0.1:26379")),
                LettuceClientConfiguration.defaultConfiguration());
        LettuceConnectionFactory cluster = new LettuceConnectionFactory(new RedisClusterConfiguration(List.of("127.0.0.1:7000")),
                LettuceClientConfiguration.defaultConfiguration());
        assertThat(RedisEntitlementStore.dedicated(sentinel)).isNull();
        assertThat(RedisEntitlementStore.dedicated(cluster)).isNull();
    }

    @Test
    void aStandaloneSharedFactory_getsItsOwnShortTimeoutClient() {
        LettuceConnectionFactory standalone = new LettuceConnectionFactory(new RedisStandaloneConfiguration("127.0.0.1", 6399),
                LettuceClientConfiguration.defaultConfiguration());
        LettuceConnectionFactory own = RedisEntitlementStore.dedicated(standalone);
        try {
            assertThat(own).isNotNull().isNotSameAs(standalone);
            assertThat(own.getStandaloneConfiguration().getPort()).isEqualTo(6399);
        } finally {
            if (own != null) {
                own.destroy();
            }
        }
    }
}
