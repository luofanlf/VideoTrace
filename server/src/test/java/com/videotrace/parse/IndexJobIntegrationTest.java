package com.videotrace.parse;

import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="VT_TEST_MYSQL_PORT", matches="[0-9]+")
class IndexJobIntegrationTest {
    @Test void expiredClaimRecoversAndOldAttemptCannotPublishOrFailTheNewIndex() {
        var source = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("VT_TEST_MYSQL_PORT")
                + "/videotrace?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC","videotrace",
                System.getenv("VT_TEST_DB_PASSWORD"));
        Flyway.configure().dataSource(source).load().migrate();
        var db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var name = UUID.randomUUID().toString().replace("-","");
        var config = HybridIndexTest.settings("http://127.0.0.1/" + name,2);
        var jobs = new IndexJobs(db,config);
        db.update("INSERT INTO media_file(identifier,filename,total_size,object_key) VALUES(?,?,1,?)",name,"lease-test",name);
        long media = db.queryForObject("SELECT id FROM media_file WHERE identifier=?",Long.class,name);
        try {
            db.update("INSERT INTO parse_task(media_id,identifier,parse_version,status,generation,pipeline) VALUES(?,?,?,'SUCCEEDED',2,'timeline')",
                    media,name,name);
            long task = db.queryForObject("SELECT id FROM parse_task WHERE identifier=?",Long.class,name);
            jobs.requeue(task,2);
            var first = tx.execute(s -> jobs.claim());
            assertNotNull(first);
            assertEquals(task,first.task());
            assertNull(tx.execute(s -> jobs.claim()));
            db.update("UPDATE parse_index_job SET lease_until=NOW(6)-INTERVAL 1 SECOND WHERE task_id=? AND generation=2",task);
            assertFalse(jobs.finish(first,"旧 worker 报错"));
            var recovered = tx.execute(s -> jobs.claim());
            assertNotNull(recovered);
            assertEquals(first.attempt()+1,recovered.attempt());
            assertThrows(IllegalStateException.class,() -> jobs.renew(first));
            assertFalse(jobs.finish(first,null));
            jobs.renew(recovered);
            assertTrue(jobs.finish(recovered,null));
            assertEquals("READY",jobs.status(task,2).status());
            assertTrue(jobs.requeue(task,2));
            assertEquals("PENDING",jobs.status(task,2).status());
            assertEquals("SUCCEEDED",db.queryForObject("SELECT status FROM parse_task WHERE id=?",String.class,task));
        } finally {
            db.update("DELETE FROM parse_task WHERE media_id=?",media);
            db.update("DELETE FROM media_file WHERE id=?",media);
        }
    }
}
