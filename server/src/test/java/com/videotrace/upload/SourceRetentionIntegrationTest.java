package com.videotrace.upload;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.util.DigestUtils;

@EnabledIfEnvironmentVariable(named = "VT_TEST_MYSQL_PORT", matches = "[0-9]+")
@EnabledIfEnvironmentVariable(named = "VT_TEST_REDIS_PORT", matches = "[0-9]+")
class SourceRetentionIntegrationTest {
    private static JdbcTemplate db;
    private static MediaMapper media;
    private static StringRedisTemplate redis;
    private static RedissonClient locks;
    private static LettuceConnectionFactory redisConnection;
    private static DataSourceTransactionManager transactions;

    private String digest;
    private long mediaId;
    private String oldKey;
    private byte[] contents;
    private UploadObjects objects;
    private SourceRetention retention;
    private UploadService uploads;

    @BeforeAll static void connect() throws Exception {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("VT_TEST_MYSQL_PORT")
                + "/videotrace?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC", "videotrace",
                System.getenv("VT_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        var factory = factoryBean.getObject();
        factory.getConfiguration().addMapper(MediaMapper.class);
        media = new SqlSessionTemplate(factory).getMapper(MediaMapper.class);
        db = new JdbcTemplate(source);
        transactions = new DataSourceTransactionManager(source);

        int port = Integer.parseInt(System.getenv("VT_TEST_REDIS_PORT"));
        var redisConfig = new RedisStandaloneConfiguration("127.0.0.1", port);
        var lockConfig = new Config();
        var lockServer = lockConfig.useSingleServer().setAddress("redis://127.0.0.1:" + port);
        String password = System.getenv("VT_TEST_REDIS_PASSWORD");
        if (password != null && !password.isEmpty()) {
            redisConfig.setPassword(password);
            lockServer.setPassword(password);
        }
        redisConnection = new LettuceConnectionFactory(redisConfig);
        redisConnection.afterPropertiesSet();
        redis = new StringRedisTemplate(redisConnection);
        locks = Redisson.create(lockConfig);
    }

    @AfterAll static void disconnect() {
        if (locks != null) locks.shutdown();
        if (redisConnection != null) redisConnection.destroy();
    }

    @BeforeEach void createSource() {
        contents = UUID.randomUUID().toString().getBytes(StandardCharsets.UTF_8);
        digest = DigestUtils.md5DigestAsHex(contents);
        oldKey = "videos/" + digest;
        media.recordCompletion(digest, "test.mp4", contents.length, oldKey);
        mediaId = media.findCompleted(digest).id();
        objects = mock(UploadObjects.class);
        retention = new SourceRetention(media, objects, locks, transactions);
        uploads = new UploadService(redis, locks, objects, media, retention);
    }

    @AfterEach void cleanup() {
        db.update("DELETE FROM parse_task WHERE media_id=?", mediaId);
        db.update("DELETE FROM media_file WHERE id=?", mediaId);
        String key = "videotrace:upload:{" + digest + "}";
        redis.delete(List.of(key, key + ":parts", key + ":completed"));
    }

    private UploadController.CheckRequest request() {
        return new UploadController.CheckRequest(digest, "test.mp4", contents.length, 1);
    }

    private void due() {
        db.update("UPDATE media_file SET source_expires_at=NOW(6)-INTERVAL 1 SECOND WHERE id=?", mediaId);
    }

    private void expire() {
        var lock = locks.getReadWriteLock(UploadService.stateLock(digest)).writeLock();
        lock.lock();
        try {
            retention.retireLocked(digest);
        } finally {
            lock.unlock();
        }
    }

    @Test void staleReceiptDoesNotSkipByteUploadOrExposeRestoredObjectToAnOldDelete() throws Exception {
        Set<String> files = ConcurrentHashMap.newKeySet();
        files.add(oldKey);
        doAnswer(call -> files.remove((String) call.getArgument(0))).when(objects).removeSource(anyString());
        when(objects.composeAndVerify(digest, 1, oldKey)).thenAnswer(call -> {
            String key = UploadObjects.sourceKey(digest, oldKey);
            files.add(key);
            return key;
        });
        assertEquals("COMPLETED", uploads.check(request()).status());
        redis.opsForValue().set("videotrace:upload:{" + digest + "}:completed", mediaId + ":" + contents.length);
        due();
        assertTrue(media.sourcesDue(0).stream().anyMatch(s -> s.id() == mediaId));
        assertEquals("NEW", uploads.check(request()).status());
        uploads.putChunk(digest, 0, digest, new MockMultipartFile("file", contents));
        assertEquals(List.of(0), uploads.check(request()).uploadedChunks());
        // Merge before the scheduled sweep; the old source must still be retired.
        assertEquals(mediaId, uploads.merge(digest).mediaId());
        verify(objects).removeSource(oldKey);
        String restored = db.queryForObject("SELECT object_key FROM media_file WHERE id=?", String.class, mediaId);
        assertNotEquals(oldKey, restored);
        assertEquals(Set.of(restored), files);
        objects.removeSource(oldKey); // a delayed repeat of the old storage DELETE
        expire();                    // a previously selected sweep candidate
        assertEquals(Set.of(restored), files);
        assertEquals("COMPLETED", uploads.check(request()).status());
        assertTrue(db.queryForObject("SELECT source_expires_at BETWEEN NOW(6)+INTERVAL 23 HOUR AND NOW(6)+INTERVAL 1 DAY "
                + "FROM media_file WHERE id=?", Boolean.class, mediaId));
        var deadline = db.queryForObject("SELECT source_expires_at FROM media_file WHERE id=?", java.sql.Timestamp.class, mediaId);
        assertEquals(mediaId, uploads.merge(digest).mediaId());
        assertEquals(deadline, db.queryForObject("SELECT source_expires_at FROM media_file WHERE id=?", java.sql.Timestamp.class, mediaId));
    }

    @Test void protectsAnActiveParserAndRetriesInterruptedObjectRemoval() throws Exception {
        due();
        db.update("INSERT INTO parse_task(media_id,identifier,parse_version,status) VALUES(?,?,'ttl-test','QUEUED')", mediaId, digest);
        expire();
        verifyNoInteractions(objects);
        assertEquals("COMPLETED", uploads.check(request()).status());
        db.update("UPDATE parse_task SET status='FAILED' WHERE media_id=?", mediaId);
        doThrow(new java.io.IOException("temporary object-store error")).doNothing().when(objects).removeSource(oldKey);
        assertThrows(IllegalStateException.class, this::expire);
        assertNull(media.findCompleted(digest));
        assertEquals("COMPLETED", db.queryForObject("SELECT status FROM media_file WHERE id=?", String.class, mediaId));
        expire();
        expire();
        assertEquals("EXPIRED", db.queryForObject("SELECT status FROM media_file WHERE id=?", String.class, mediaId));
        verify(objects, times(2)).removeSource(oldKey);
    }
}
