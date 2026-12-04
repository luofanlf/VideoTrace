package com.videotrace.upload;

import java.util.List;
import org.redisson.api.RedissonClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
class SourceRetention {
    private static final Logger log = LoggerFactory.getLogger(SourceRetention.class);
    private final MediaMapper media;
    private final UploadObjects objects;
    private final RedissonClient locks;
    private final TransactionTemplate transaction;
    private long cursor;

    SourceRetention(MediaMapper media, UploadObjects objects, RedissonClient locks, PlatformTransactionManager manager) {
        this.media = media;
        this.objects = objects;
        this.locks = locks;
        transaction = new TransactionTemplate(manager);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    @Scheduled(fixedDelayString = "${videotrace.retention.sweep-ms:60000}",
               initialDelayString = "${videotrace.retention.sweep-ms:60000}")
    public void sweep() {
        List<MediaMapper.DueSource> sources = media.sourcesDue(cursor);
        for (var source : sources) {
            cursor = source.id();
            var lock = locks.getReadWriteLock(UploadService.stateLock(source.identifier())).writeLock();
            if (!lock.tryLock()) continue;
            try {
                retireLocked(source.identifier());
            } catch (RuntimeException unavailable) {
                log.warn("原片 {} 到期清理失败，后续将重试", source.id(), unavailable);
            } finally {
                lock.unlock();
            }
        }
        if (sources.size() < 100) cursor = 0;
    }

    // Both callers hold the upload writer lock. The media row lock also fences parse admission/publication.
    MediaMapper.StoredSource retireLocked(String identifier) {
        return transaction.execute(status -> {
            var stored = media.lockSource(identifier);
            if (stored != null && !stored.available() && "COMPLETED".equals(stored.status())) {
                try {
                    objects.removeSource(stored.objectKey());
                } catch (Exception failure) {
                    throw new IllegalStateException("无法清理已过期的原片", failure);
                }
                media.markExpired(stored.id());
            }
            return stored;
        });
    }
}
