package com.videotrace.parse;

import io.minio.ListObjectsArgs;
import io.minio.MinioClient;
import io.minio.RemoveObjectsArgs;
import io.minio.Result;
import io.minio.messages.Item;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named="VT_TEST_MYSQL_PORT", matches="[0-9]+")
class ResultRetentionIntegrationTest {
    @Test void expiringTaskDropsOnlyItsResultsAndRetriesExternalCleanupAcrossRestarts() throws Exception {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("VT_TEST_MYSQL_PORT")
                + "/videotrace?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC", "videotrace",
                System.getenv("VT_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var manager = new DataSourceTransactionManager(source);
        var tx = new TransactionTemplate(manager);
        String digest = UUID.randomUUID().toString().replace("-", "");
        db.update("INSERT INTO media_file(identifier,filename,total_size,object_key) VALUES(?,'result-gc',1,?)", digest, digest);
        long media = db.queryForObject("SELECT id FROM media_file WHERE identifier=?", Long.class, digest);
        db.update("""
                INSERT INTO parse_task(media_id,identifier,parse_version,status,pipeline,generation,results_expires_at)
                VALUES(?,?,'test','SUCCEEDED','timeline',1,NOW(6)-INTERVAL 1 SECOND),
                      (?,?,'keep','SUCCEEDED','timeline',1,NOW(6)+INTERVAL 1 DAY)
                """, media,digest,media,digest);
        long expired = db.queryForObject("SELECT id FROM parse_task WHERE media_id=? AND parse_version='test'", Long.class, media);
        long keep = db.queryForObject("SELECT id FROM parse_task WHERE media_id=? AND parse_version='keep'", Long.class, media);
        try {
            for (long task : List.of(expired, keep)) {
                db.update("INSERT INTO parse_outbox(task_id) VALUES(?)", task);
                db.update("INSERT INTO parse_provider_call(task_id,step_name) VALUES(?,'asr-0')", task);
                db.update("INSERT INTO parse_chapter(task_id,chapter_index,start_seconds,end_seconds,title,summary) VALUES(?,0,0,1,'chapter','result')", task);
                db.update("INSERT INTO parse_timeline(task_id,generation,seq,start_seconds,end_seconds,text,src) VALUES(?,1,0,0,1,'evidence',JSON_ARRAY('src'))", task);
                db.update("INSERT INTO parse_index_job(task_id,generation,index_version,status) VALUES(?,1,'v','READY')", task);
                db.update("INSERT INTO qa_conversation(task_id,generation) VALUES(?,1)", task);
                db.update("INSERT INTO qa_message(conversation_id,turn_no,role,content) SELECT id,1,'USER','question' FROM qa_conversation WHERE task_id=?", task);
            }
            var originals = mock(MinioClient.class);
            var vectors = mock(QdrantIndex.class);
            var cache = mock(Bm25IndexCache.class);
            when(cache.cachedTasks()).thenReturn(List.of(expired,keep));
            var frame = mock(Item.class);
            when(frame.objectName()).thenReturn("parse-frames/" + expired + "/1/0.jpg");
            when(originals.listObjects(any())).thenReturn(List.of(new Result<>(frame)), List.of());
            when(originals.removeObjects(any())).thenAnswer(call -> {
                var args = call.getArgument(0, RemoveObjectsArgs.class);
                assertEquals("test-bucket", args.bucket());
                assertTrue(args.objects().iterator().hasNext());
                return List.of();
            });
            doThrow(new IOException("offline")).doNothing().when(vectors).deleteTask(expired);

            tx.executeWithoutResult(s -> {
                assertFalse(ResultRetention.retireExpired(db, keep));
                assertTrue(ResultRetention.retireExpired(db, expired));
                s.setRollbackOnly();
            });
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM parse_result_cleanup WHERE task_id=?", Integer.class, expired));
            long oldSession = db.queryForObject("SELECT id FROM qa_conversation WHERE task_id=?", Long.class, expired);
            new ResultRetention(db,manager,originals,"test-bucket",vectors,cache).sweep();
            for (var table : List.of("parse_outbox","parse_provider_call","parse_timeline","parse_chapter","parse_index_job","qa_conversation")) {
                assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE task_id=?", Integer.class, expired), table);
                assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM " + table + " WHERE task_id=?", Integer.class, keep), table);
            }
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM qa_message WHERE conversation_id=?", Integer.class, oldSession));
            assertEquals(1, db.update("UPDATE parse_result_cleanup SET retry_at=NOW(6) WHERE task_id=?", expired));
            new ResultRetention(db,manager,originals,"test-bucket",vectors,cache).sweep();
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM parse_result_cleanup WHERE task_id=?", Integer.class, expired));
            verify(originals,times(2)).listObjects(argThat((ListObjectsArgs args) -> args.bucket().equals("test-bucket")
                    && args.prefix().equals("parse-frames/" + expired + "/") && args.recursive() && args.includeVersions()));
            verify(vectors,times(2)).deleteTask(expired);
            verify(vectors,never()).deleteTask(keep);
            verify(cache,times(2)).evict(expired);
            verify(cache,never()).evict(keep);

            // A worker which embedded before retirement cannot resurrect the expired task's vectors.
            var jobs = new IndexJobs(db, HybridIndexTest.settings("http://127.0.0.1",2));
            assertThrows(IllegalStateException.class, () -> jobs.writeCurrent(new IndexJobs.Job(expired,1,1),
                    () -> fail("Retired task cannot upsert")));
        } finally {
            db.update("DELETE FROM parse_result_cleanup WHERE task_id=?", expired);
            db.update("DELETE FROM parse_outbox WHERE task_id IN (?,?)", expired,keep);
            db.update("DELETE FROM parse_task WHERE media_id=?", media);
            db.update("DELETE FROM media_file WHERE id=?", media);
        }
    }
}
