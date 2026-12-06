package com.ruoyi.biz.service;

import com.ruoyi.common.core.redis.RedisCache;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 测试用内存 Redis：比较写入/比较领取在同一把锁内原子执行，模拟 Redis 单命令语义。
 *
 * @author kys
 * @date 2026-12-06
 */
class InMemoryRedisCache extends RedisCache {

    final Map<String, Object> store = new ConcurrentHashMap<>();

    @Override
    public <T> void setCacheObject(String key, T value, Integer timeout, TimeUnit timeUnit) {
        store.put(key, value);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getCacheObject(String key) {
        return (T) store.get(key);
    }

    @Override
    @SuppressWarnings("unchecked")
    public <T> T getAndDeleteCacheObject(String key) {
        return (T) store.remove(key);
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized <T> T getAndDeleteIfEquals(String key, T expected) {
        Object current = store.get(key);
        if (current != null && current.equals(expected)) {
            store.remove(key);
            return (T) current;
        }
        return null;
    }

    @Override
    public synchronized <T> boolean setIfEquals(String key, T expected, T value, Integer timeout, TimeUnit unit) {
        Object current = store.get(key);
        boolean writable = current != null && current.equals(expected);
        if (writable) {
            store.put(key, value);
        }
        return writable;
    }

    @Override
    public synchronized <T> boolean setIfAbsent(String key, T value, Integer timeout, TimeUnit unit) {
        if (store.containsKey(key)) {
            return false;
        }
        store.put(key, value);
        return true;
    }

    @Override
    public boolean deleteObject(String key) {
        return store.remove(key) != null;
    }

    @Override
    public Boolean hasKey(String key) {
        return store.containsKey(key);
    }

    boolean isEmpty() {
        return store.isEmpty();
    }
}
