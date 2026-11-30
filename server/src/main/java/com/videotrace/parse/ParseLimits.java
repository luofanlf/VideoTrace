package com.videotrace.parse;

import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

@Component
public class ParseLimits {
    // TIME keeps refill independent of clock differences between workers.
    private static final DefaultRedisScript<Long> TAKE = new DefaultRedisScript<>("""
            local capacity, rate = tonumber(ARGV[1]), tonumber(ARGV[2])
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local state = redis.call('HMGET', KEYS[1], 'tokens', 'updated')
            local last = tonumber(state[2]) or now
            local tokens = math.min(capacity, (tonumber(state[1]) or capacity)
                                + math.max(0, now - last) * rate / 1000)
            local delay = 0
            if tokens >= 1 then
                tokens = tokens - 1
            else
                delay = math.ceil((1 - tokens) * 1000 / rate)
                redis.call('INCR', KEYS[2])
            end
            redis.call('HSET', KEYS[1], 'tokens', tostring(tokens), 'updated', math.max(last, now))
            redis.call('PEXPIRE', KEYS[1], math.ceil(capacity / rate * 1000) + 1000)
            return delay
            """, Long.class);

    private final StringRedisTemplate redis;
    private final Bucket submit;
    private final Bucket asr;

    private final Bucket qa;
    private final Bucket embedding;

    ParseLimits(StringRedisTemplate redis, int submitCapacity, double submitRate, int asrCapacity, double asrRate) {
        this(redis, submitCapacity, submitRate, asrCapacity, asrRate, 4, 1, 8, 2);
    }

    @Autowired
    public ParseLimits(StringRedisTemplate redis,
                       @Value("${videotrace.parse.submit-capacity:20}") int submitCapacity,
                       @Value("${videotrace.parse.submit-rate:10}") double submitRate,
                       @Value("${videotrace.parse.asr-capacity:4}") int asrCapacity,
                       @Value("${videotrace.parse.asr-rate:2}") double asrRate,
                       @Value("${videotrace.qa.capacity:4}") int qaCapacity,
                       @Value("${videotrace.qa.rate:1}") double qaRate,
                       @Value("${videotrace.embedding.capacity:8}") int embeddingCapacity,
                       @Value("${videotrace.embedding.rate:2}") double embeddingRate) {
        this.redis = redis;
        this.submit = new Bucket("submit", submitCapacity, submitRate);
        this.asr = new Bucket("asr", asrCapacity, asrRate);
        this.qa = new Bucket("qa", qaCapacity, qaRate);
        this.embedding = new Bucket("embedding", embeddingCapacity, embeddingRate);
    }

    public long submissionWaitMillis() {
        return take(submit);
    }

    long asrWaitMillis() {
        return take(asr);
    }

    long qaWaitMillis() { return take(qa); }

    long embeddingWaitMillis() { return take(embedding); }

    private long take(Bucket bucket) {
        String key = "videotrace:parse:limits:{" + bucket.name + "}";
        Long delay = redis.execute(TAKE, List.of(key, key + ":denied"),
                Integer.toString(bucket.capacity), Double.toString(bucket.rate));
        if (delay == null) throw new IllegalStateException("Redis 未返回限流结果");
        return delay;
    }

    private record Bucket(String name, int capacity, double rate) {
        Bucket {
            if (capacity <= 0 || !Double.isFinite(rate) || rate <= 0) {
                throw new IllegalArgumentException("令牌桶容量和补充速率须为正数");
            }
        }
    }
}
