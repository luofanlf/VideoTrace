package com.videotrace.upload;

import static com.videotrace.upload.UploadController.CheckRequest;
import static com.videotrace.upload.UploadController.UploadStatus;

import io.minio.errors.ErrorResponseException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@Service
class UploadService {
    private static final Logger log = LoggerFactory.getLogger(UploadService.class);
    private static final int CHUNK_BYTES = 5 * 1024 * 1024;
    private static final int MAX_CHUNKS = 410;
    static final long MAX_BYTES = (long) MAX_CHUNKS * CHUNK_BYTES;
    private static final String TTL_SECONDS = "86400";
    private static final Pattern MD5 = Pattern.compile("[0-9a-fA-F]{32}");

    // Each script updates the session and progress expiry together. A late object write
    // cannot recreate an index if its session expired while MinIO was receiving the bytes.
    private static final DefaultRedisScript<Long> OPEN_SESSION = new DefaultRedisScript<>("""
            local size = redis.call('HGET', KEYS[1], 'size')
            if size and size ~= ARGV[2] then return -1 end
            if not size then
                redis.call('DEL', KEYS[2])
                redis.call('HSET', KEYS[1], 'name', ARGV[1], 'size', ARGV[2], 'count', ARGV[3])
            end
            redis.call('EXPIRE', KEYS[1], ARGV[4])
            redis.call('EXPIRE', KEYS[2], ARGV[4])
            if size then return 1 else return 0 end
            """, Long.class);
    private static final DefaultRedisScript<Long> RECORD_PART = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 0 then return 0 end
            redis.call('SADD', KEYS[2], ARGV[1])
            redis.call('EXPIRE', KEYS[1], ARGV[2])
            redis.call('EXPIRE', KEYS[2], ARGV[2])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> RELEASE_MERGE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end
            return 0
            """, Long.class);

    private final StringRedisTemplate redis;
    private final RedissonClient locks;
    private final UploadObjects objects;
    private final MediaMapper media;
    private final SourceRetention retention;

    UploadService(StringRedisTemplate redis, RedissonClient locks, UploadObjects objects, MediaMapper media, SourceRetention retention) {
        this.redis = redis;
        this.locks = locks;
        this.objects = objects;
        this.media = media;
        this.retention = retention;
    }

    static boolean validFilename(String name) {
        return name != null && !name.isBlank() && name.length() <= 255
                && !name.contains("/") && !name.contains("\\") && name.chars().noneMatch(Character::isISOControl);
    }

    UploadStatus check(CheckRequest request) {
        String id = digest(request.identifier());
        String name = request.filename();
        if (!validFilename(name)) {
            throw problem(HttpStatus.BAD_REQUEST, "文件名无效");
        }
        long size = request.totalSize();
        if (size <= 0 || size > MAX_BYTES ||
                request.totalChunks() != (size + CHUNK_BYTES - 1) / CHUNK_BYTES) {
            throw problem(HttpStatus.BAD_REQUEST, "文件大小或分片数量无效");
        }
        RLock lock = locks.getReadWriteLock(stateLock(id)).writeLock();
        lock.lock();
        try {
            MediaMapper.CompletedMedia completed = media.findCompleted(id);
            if (completed != null) {
                if (completed.totalSize() != size) throw problem(HttpStatus.CONFLICT, "文件摘要与已完成记录的大小不匹配");
                return UploadStatus.completed(completed.id());
            }
            Long existing = redis.execute(OPEN_SESSION, stateKeys(id), name, Long.toString(size),
                    Integer.toString(request.totalChunks()), TTL_SECONDS);
            if (Long.valueOf(-1).equals(existing)) throw problem(HttpStatus.CONFLICT, "文件摘要与会话大小不匹配");
            return new UploadStatus(Long.valueOf(0).equals(existing) ? "NEW" : "UPLOADING", parts(id), null);
        } finally {
            lock.unlock();
        }
    }

    void putChunk(String identifier, int index, String chunkMd5, MultipartFile file) throws Exception {
        String id = digest(identifier);
        String expected = digest(chunkMd5);
        if (index < 0 || index >= MAX_CHUNKS || file.isEmpty() || file.getSize() > CHUNK_BYTES) {
            throw problem(HttpStatus.BAD_REQUEST, "分片编号或分片大小无效");
        }
        try (InputStream input = file.getInputStream()) {
            if (!expected.equals(DigestUtils.md5DigestAsHex(input))) {
                throw problem(HttpStatus.UNPROCESSABLE_ENTITY, "分片 MD5 校验失败，请重传该片");
            }
        }
        RLock lock = locks.getReadWriteLock(stateLock(id)).readLock();
        lock.lockInterruptibly();
        try {
            Map<Object, Object> session = redis.opsForHash().entries(metaKey(id));
            if (session.isEmpty()) {
                if (media.findCompleted(id) != null) return; // late retry after successful merge
                throw problem(HttpStatus.CONFLICT, "上传会话已过期，请重新检查文件");
            }
            long size = Long.parseLong((String) session.get("size"));
            int count = Integer.parseInt((String) session.get("count"));
            long expectedSize = Math.min(CHUNK_BYTES, size - (long) index * CHUNK_BYTES);
            if (index >= count || file.getSize() != expectedSize) {
                throw problem(HttpStatus.BAD_REQUEST, "分片长度或编号与文件不匹配");
            }
            objects.put(id, index, file);
            Long saved = redis.execute(RECORD_PART, stateKeys(id), Integer.toString(index), TTL_SECONDS);
            if (!Long.valueOf(1).equals(saved)) throw problem(HttpStatus.CONFLICT, "上传会话已过期，请重新检查文件");
        } finally {
            lock.unlock();
        }
    }

    UploadStatus merge(String identifier) throws Exception {
        String id = digest(identifier);
        String admission = "videotrace:merge:{" + id + "}";
        String owner = UUID.randomUUID().toString();
        if (!Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(admission, owner, Duration.ofMinutes(10)))) {
            MediaMapper.CompletedMedia completed = media.findCompleted(id);
            if (completed != null) return UploadStatus.completed(completed.id());
            throw problem(HttpStatus.LOCKED, "正在合并，请稍后重试");
        }
        try {
            return mergeWithExclusiveAccess(id);
        } finally {
            try {
                redis.execute(RELEASE_MERGE, List.of(admission), owner);
            } catch (RuntimeException e) {
                // TTL bounds the busy response even if releasing the admission ticket fails.
                log.warn("Merge admission cleanup failed for {}", id, e);
            }
        }
    }

    private UploadStatus mergeWithExclusiveAccess(String id) throws Exception {
        // The watchdog-backed writer lock also excludes part writes and remains the
        // execution boundary if the short-lived SET NX admission ticket expires.
        RLock lock = locks.getReadWriteLock(stateLock(id)).writeLock();
        lock.lockInterruptibly();
        try {
            var stored = retention.retireLocked(id);
            if (stored != null && stored.available()) return UploadStatus.completed(stored.id());
            Map<Object, Object> session = redis.opsForHash().entries(metaKey(id));
            if (session.isEmpty()) throw problem(HttpStatus.CONFLICT, "上传会话已过期，请重新检查文件");
            long size = Long.parseLong((String) session.get("size"));
            if (stored != null && stored.totalSize() != size)
                throw problem(HttpStatus.CONFLICT, "文件摘要与原片记录的大小不匹配");
            int count = Integer.parseInt((String) session.get("count"));
            if (!Long.valueOf(count).equals(redis.opsForSet().size(partsKey(id)))) {
                throw problem(HttpStatus.CONFLICT, "尚有分片未上传，请继续上传");
            }
            String objectKey;
            try {
                objectKey = objects.composeAndVerify(id, count, stored == null ? null : stored.objectKey());
            } catch (ErrorResponseException error) {
                if (!"NoSuchKey".equals(error.errorResponse().code())) throw error;
                redis.delete(partsKey(id));
                throw problem(HttpStatus.CONFLICT, "存储中缺少对象，请重新检查并补传");
            }
            if (objectKey == null) {
                // Do not advertise corrupt parts on the next /check. Their exact positions
                // cannot be inferred from the whole-file mismatch.
                redis.delete(partsKey(id));
                objects.cleanupParts(id, count);
                throw problem(HttpStatus.UNPROCESSABLE_ENTITY, "完整文件 MD5 校验失败，已重置进度，请重新上传");
            }
            return publish(id, (String) session.get("name"), size, objectKey, count);
        } finally {
            lock.unlock();
        }
    }

    UploadStatus storeDownloaded(String id, String name, long size, Path file) throws Exception {
        RLock lock = locks.getReadWriteLock(stateLock(id)).writeLock();
        lock.lockInterruptibly();
        try {
            var stored = retention.retireLocked(id);
            if (stored != null && stored.totalSize() != size)
                throw problem(HttpStatus.CONFLICT, "文件摘要与原片记录的大小不匹配");
            if (stored != null && stored.available()) return UploadStatus.completed(stored.id());
            var session = redis.opsForHash().entries(metaKey(id));
            if (!session.isEmpty() && !Long.toString(size).equals(session.get("size")))
                throw problem(HttpStatus.CONFLICT, "文件摘要与会话大小不匹配");
            String key = objects.putAndVerify(id, file, stored == null ? null : stored.objectKey());
            if (key == null) throw problem(HttpStatus.UNPROCESSABLE_ENTITY, "视频完整性校验失败，请重新导入");
            int count = session.isEmpty() ? 0 : Integer.parseInt((String) session.get("count"));
            return publish(id, name, size, key, count);
        } finally {
            lock.unlock();
        }
    }

    private UploadStatus publish(String id, String name, long size, String objectKey, int count) {
        media.recordCompletion(id, name, size, objectKey);
        MediaMapper.CompletedMedia receipt = media.findCompleted(id);
        // MySQL is authoritative. Only remove temporary data after the durable write.
        if (count > 0) objects.cleanupParts(id, count);
        try {
            redis.delete(stateKeys(id));
        } catch (RuntimeException e) {
            log.warn("Temporary upload metadata cleanup failed for {}", id, e);
        }
        return UploadStatus.completed(receipt.id());
    }

    private List<Integer> parts(String id) {
        Set<String> indexes = redis.opsForSet().members(partsKey(id));
        return indexes == null ? List.of() : indexes.stream().map(Integer::parseInt).sorted().toList();
    }

    private static String digest(String value) {
        if (value == null || !MD5.matcher(value).matches()) throw problem(HttpStatus.BAD_REQUEST, "MD5 格式无效");
        return value.toLowerCase(Locale.ROOT);
    }

    private static ResponseStatusException problem(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }

    private static String metaKey(String id) { return "videotrace:upload:{" + id + "}"; }
    private static String partsKey(String id) { return metaKey(id) + ":parts"; }
    static String stateLock(String id) { return metaKey(id) + ":lock"; }
    private static List<String> stateKeys(String id) { return List.of(metaKey(id), partsKey(id)); }
}
