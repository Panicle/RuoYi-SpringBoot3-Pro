package com.ruoyi.biz.service;

import com.ruoyi.common.core.redis.RedisCache;
import com.ruoyi.framework.config.FastJson2JsonRedisSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** 使用独立 Redis 实例和随机、带 TTL 的 key，不读取或清空业务缓存。 */
@EnabledIfSystemProperty(named = "boundary.redis.port", matches = "\\d+")
class RedisCardClaimIntegrationTest {
    @Test void realRedisAndProductionSerializerAllowExactlyOneClaim() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("boundary.redis.port"));
        factory.afterPropertiesSet(); factory.start();
        var pool = Executors.newFixedThreadPool(8);
        try {
            RedisTemplate<String, Object> template = new RedisTemplate<>();
            template.setConnectionFactory(factory);
            template.setKeySerializer(new StringRedisSerializer());
            template.setValueSerializer(new FastJson2JsonRedisSerializer<>(Object.class));
            template.afterPropertiesSet();
            RedisCache redis = new RedisCache(); redis.redisTemplate = template;
            String key = "boundary-test:claim:" + UUID.randomUUID();
            String card = "{\"tool\":\"create_expense\",\"userId\":10}";
            redis.setCacheObject(key, card, 30, TimeUnit.SECONDS);
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) calls.add(() -> redis.getAndDeleteCacheObject(key));
            int winners = 0;
            for (Future<String> result : pool.invokeAll(calls, 5, TimeUnit.SECONDS)) {
                String value = result.get(1, TimeUnit.SECONDS);
                if (value != null) { assertEquals(card, value); winners++; }
            }
            assertEquals(1, winners);
            assertNull(redis.getCacheObject(key));
        } finally { pool.shutdownNow(); factory.destroy(); }
    }

    /** 草稿版本领取：比较并删除必须原子，16 个并发只有一个拿到当前版本。 */
    @Test void realRedisCompareAndClaimAllowsExactlyOneWinner() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("boundary.redis.port"));
        factory.afterPropertiesSet(); factory.start();
        var pool = Executors.newFixedThreadPool(8);
        try {
            RedisCache redis = redisCache(factory);
            String key = "boundary-test:draft:" + UUID.randomUUID();
            String state = "{\"draftId\":\"d1\",\"revision\":2}";
            redis.setCacheObject(key, state, 30, TimeUnit.SECONDS);

            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) calls.add(() -> redis.getAndDeleteIfEquals(key, state));
            int winners = 0;
            for (Future<String> result : pool.invokeAll(calls, 5, TimeUnit.SECONDS)) {
                if (result.get(1, TimeUnit.SECONDS) != null) winners++;
            }
            assertEquals(1, winners, "同一版本只被一个操作领取");
            assertNull(redis.getCacheObject(key));

            // 版本不匹配不得领取
            redis.setCacheObject(key, state, 30, TimeUnit.SECONDS);
            assertNull(redis.getAndDeleteIfEquals(key, "{\"draftId\":\"d1\",\"revision\":1}"));
            assertEquals(state, redis.getCacheObject(key), "比较失败不得删除状态");
            redis.deleteObject(key);
        } finally { pool.shutdownNow(); factory.destroy(); }
    }

    /** 草稿更新：比较并写入必须拒绝过期版本，并发下同一版本只有一个写入成功。 */
    @Test void realRedisCompareAndSetRejectsStaleVersion() throws Exception {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("boundary.redis.port"));
        factory.afterPropertiesSet(); factory.start();
        var pool = Executors.newFixedThreadPool(8);
        try {
            RedisCache redis = redisCache(factory);
            String key = "boundary-test:cas:" + UUID.randomUUID();
            String v1 = "{\"revision\":1}";
            String v2 = "{\"revision\":2}";

            assertTrue(redis.setIfAbsent(key, v1, 30, TimeUnit.SECONDS), "仅当不存在时写入");
            assertFalse(redis.setIfAbsent(key, v2, 30, TimeUnit.SECONDS), "已存在时不得覆盖");
            assertFalse(redis.setIfEquals(key, "{\"revision\":0}", v2, 30, TimeUnit.SECONDS), "过期版本不得写入");

            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 16; i++) calls.add(() -> redis.setIfEquals(key, v1, v2, 30, TimeUnit.SECONDS));
            int winners = 0;
            for (Future<Boolean> result : pool.invokeAll(calls, 5, TimeUnit.SECONDS)) {
                if (Boolean.TRUE.equals(result.get(1, TimeUnit.SECONDS))) winners++;
            }
            assertEquals(1, winners, "同一版本只有一个写入生效");
            assertEquals(v2, redis.getCacheObject(key));
            redis.deleteObject(key);
        } finally { pool.shutdownNow(); factory.destroy(); }
    }

    private static RedisCache redisCache(LettuceConnectionFactory factory) {
        RedisTemplate<String, Object> template = new RedisTemplate<>();
        template.setConnectionFactory(factory);
        template.setKeySerializer(new StringRedisSerializer());
        template.setValueSerializer(new FastJson2JsonRedisSerializer<>(Object.class));
        template.afterPropertiesSet();
        RedisCache redis = new RedisCache();
        redis.redisTemplate = template;
        return redis;
    }
}
