package com.videotrace.parse;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

/** Uses DBs 14/15 in an explicitly supplied, dedicated QA Redis. */
@EnabledIfEnvironmentVariable(named = "VT_TEST_REDIS_PORT", matches = "[0-9]+")
class ParseLimitsIntegrationTest {

    @Test void compareIdenticalTwelveTaskBurstAcrossTwoWorkers() throws Exception {
        var baseline = run(14, 100, 100, 100, 100);
        var limited = run(15, 4, 0.1, 2, 2);
        System.out.printf("12 distinct submissions, 2 consumers; unrestricted: accepted=%d denied=%d outbound=%d "
                + "outboundSpanMs=%d; limited: accepted=%d denied=%d outbound=%d outboundSpanMs=%d%n",
                baseline.accepted, 12-baseline.accepted, baseline.outbound, baseline.spanMs,
                limited.accepted, 12-limited.accepted, limited.outbound, limited.spanMs);
        assertEquals(12, baseline.accepted);
        assertEquals(4, limited.accepted);
        assertTrue(limited.spanMs >= 900, "burst allowance 2 followed by 2 refills/s");
    }

    record Outcome(int accepted, int outbound, long spanMs) {}

    Outcome run(int db, int submitCapacity, double submitRate, int asrCapacity, double asrRate) throws Exception {
        var config = new RedisStandaloneConfiguration("127.0.0.1", Integer.parseInt(System.getenv("VT_TEST_REDIS_PORT")));
        config.setDatabase(db);
        String password = System.getenv("VT_TEST_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) config.setPassword(password);
        var connection = new LettuceConnectionFactory(config);
        connection.afterPropertiesSet();
        connection.start();
        var redis = new StringRedisTemplate(connection);
        List<String> keys = List.of("videotrace:parse:limits:{submit}", "videotrace:parse:limits:{submit}:denied",
                "videotrace:parse:limits:{asr}", "videotrace:parse:limits:{asr}:denied");
        HttpServer provider = null;
        boolean owned = false;
        try {
            assertFalse(keys.stream().anyMatch(k -> Boolean.TRUE.equals(redis.hasKey(k))),
                    "choose an isolated QA Redis with unused DB 14 and 15");
            owned = true;
            List<Long> outbound = Collections.synchronizedList(new ArrayList<>());
            provider = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            provider.createContext("/v1/chat/completions", exchange -> {
                exchange.getRequestBody().readAllBytes();
                outbound.add(System.nanoTime());
                byte[] data = "{}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, data.length);
                exchange.getResponseBody().write(data);
                exchange.close();
            });
            provider.start();
            var endpoint = URI.create("http://127.0.0.1:" + provider.getAddress().getPort() + "/v1/chat/completions");
            var store = mock(TaskStore.class);
            when(store.reserveCall(anyLong(), anyLong(), anyString())).thenReturn(1);
            when(store.completeCall(anyLong(), anyLong(), anyString(), anyString())).thenReturn(true);
            var submissions = new ArrayList<Callable<JsonNode>>();
            ParseLimits[] buckets = {new ParseLimits(redis, submitCapacity, submitRate, asrCapacity, asrRate),
                    new ParseLimits(redis, submitCapacity, submitRate, asrCapacity, asrRate)};
            var mapper = new ObjectMapper();
            DeepSeekCalls[] clients = {new DeepSeekCalls(store, buckets[0], mapper),
                    new DeepSeekCalls(store, buckets[1], mapper)};
            for (int i = 0; i < 12; i++) {
                long task = i + 1;
                int worker = i % 2;
                if (buckets[worker].submissionWaitMillis() == 0) {
                    submissions.add(() -> clients[worker].request(task, 1, "call-" + task,
                            () -> HttpRequest.newBuilder(endpoint).POST(HttpRequest.BodyPublishers.noBody()).build()));
                }
            }
            try (var pool = Executors.newFixedThreadPool(2)) {
                for (var future : pool.invokeAll(submissions)) future.get();
            }
            assertEquals(submissions.size(), outbound.size());
            verify(store, times(outbound.size())).reserveCall(anyLong(), anyLong(), anyString());
            long span = (Collections.max(outbound) - Collections.min(outbound)) / 1_000_000;
            return new Outcome(outbound.size(), outbound.size(), span);
        } finally {
            if (provider != null) provider.stop(0);
            if (owned) redis.delete(keys);
            connection.destroy();
        }
    }
}
