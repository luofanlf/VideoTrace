package com.videotrace.parse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class HybridIndexTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    static IndexSettings settings(String url, int dimension) {
        return new IndexSettings(url + "/v1","test","test-model",dimension,32,url,"","vt_test",1.2f,.75f,.4,"");
    }

    private static IndexSettings model(String revision, int dim, float k1) {
        return new IndexSettings("http://127.0.0.1:11434/v1","","bge-m3",dim,32,
                "http://127.0.0.1:16333","","vt_test",k1,.75f,.4,revision);
    }

    @Test void changingBm25ReusesVectorsButEncoderRevisionOrDimensionSeparatesThem() {
        var initial = model("model-A",1024,1.2f);
        var bm25Only = model("model-A",1024,1.6f);
        assertNotEquals(initial.version(),bm25Only.version());
        assertEquals(initial.collection,bm25Only.collection);
        assertEquals(initial.vectorSpace(),bm25Only.vectorSpace());
        for (var newEncoder : List.of(model("model-B",1024,1.2f),model("model-A",768,1.2f))) {
            assertNotEquals(initial.version(),newEncoder.version());
            assertNotEquals(initial.collection,newEncoder.collection);
            assertNotEquals(initial.vectorSpace(),newEncoder.vectorSpace());
        }
    }

    @Test void invalidEndpointsNeverRevealSecretsAndRemoteKeysRequireHttps() {
        for (String base : List.of("http://remote.example", "http://127.evil.example", "https://u:secret@example.org",
                "https://example.org?token=secret", "https://example.org#secret", "http://bad host/secret")) {
            var error = assertThrows(IllegalArgumentException.class,() -> settings(base,2));
            assertFalse(error.getMessage().contains("secret"));
        }
        assertDoesNotThrow(() -> settings("http://[::1]:8199",2));
        assertThrows(IllegalArgumentException.class,() -> new IndexSettings("https://host/v1","key","bge-m3",3,32,
                "http://remote.example","key","vt_test",1.2f,.75f,.4,"v1"));
    }

    @Test void legacyWorkerOnlyServesDurableOrManuallyRequestedJobs() {
        var jobs = mock(IndexJobs.class);
        var parser = mock(DeepSeekSettings.class);
        when(parser.pipeline()).thenReturn("legacy","timeline");
        new IndexService(jobs,null,null,null,null,null,null,null,null,parser).poll();
        verify(jobs,never()).discover();
        verify(jobs).claim();
        new IndexService(jobs,null,null,null,null,null,null,null,null,parser).poll();
        verify(jobs).discover();
        verify(jobs,times(2)).claim();
    }

    @Test void globalAndChapterBm25KeepBoundaryHitsAndRejectUnrelatedRows() throws Exception {
        var rows = List.of(new LuceneBm25Index.Row(1,0,0,30,"橘子预算 45891"),
                new LuceneBm25Index.Row(2,1,60,65,"橘子预算"),
                new LuceneBm25Index.Row(3,1,90,120,"橘子预算"));
        var chapters = List.of(new VideoChapter(0,0,60,"前","",List.of()),new VideoChapter(1,60,120,"后","",List.of()));
        try (var index = new LuceneBm25Index(rows,1.2f,.75f)) {
            assertEquals(List.of(1),index.search("45891",List.of(),chapters,12));
            var hits = index.search("橘子",List.of(0),chapters,12);
            assertTrue(hits.containsAll(List.of(1,2)));
            assertFalse(hits.contains(3));
            assertEquals(List.of(),index.search("不存在的流水号",List.of(),chapters,12));
        }
    }

    @Test void embeddingUsesRealPositionsChecksDimensionAndChargesEachRetry() throws Exception {
        var attempts = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/v1/embeddings", exchange -> {
            int n = attempts.incrementAndGet();
            byte[] body = JSON.writeValueAsBytes(Map.of("data",List.of(
                    Map.of("index",1,"embedding",List.of(0,1)),Map.of("index",0,"embedding",List.of(1,0)))));
            exchange.sendResponseHeaders(n == 1 ? 503 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var limits = mock(ParseLimits.class);
            String url = "http://127.0.0.1:" + server.getAddress().getPort();
            var client = new EmbeddingClient(settings(url,2), JSON, limits);
            assertEquals(List.of(List.of(1.0,0.0),List.of(0.0,1.0)),client.embed(List.of("甲","乙"),false));
            var wrongDim = new EmbeddingClient(settings(url,3), JSON, limits);
            assertThrows(java.io.IOException.class,() -> wrongDim.embed(List.of("甲","乙"),true));
            verify(limits,times(3)).embeddingWaitMillis();
        } finally { server.stop(0); }
    }

    @Test void qdrantFiltersAndIdsUseTheUniversalQueryContract() throws Exception {
        var sent = new AtomicReference<com.fasterxml.jackson.databind.JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var config = settings("http://127.0.0.1:" + server.getAddress().getPort(),2);
        server.createContext("/collections/" + config.collection + "/points/query", exchange -> {
            sent.set(JSON.readTree(exchange.getRequestBody()));
            byte[] body = JSON.writeValueAsBytes(Map.of("result",Map.of("points",List.of(Map.of("payload",Map.of("seq",17))))));
            exchange.sendResponseHeaders(200,body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var qdrant = new QdrantIndex(config,JSON);
            assertEquals(List.of(17),qdrant.search(5,2,List.of(1.,0.),"timeline",List.of(),12));
            assertEquals(3,sent.get().at("/filter/must").size());
            assertEquals(5,sent.get().at("/filter/must/0/match/value").asInt());
            assertEquals(2,sent.get().at("/filter/must/1/match/value").asInt());
            assertEquals("timeline",sent.get().at("/filter/must/2/match/value").asText());
            qdrant.search(5,2,List.of(1.,0.),"timeline",List.of(7),12);
            assertEquals(7,sent.get().at("/filter/must/3/match/any/0").asInt());
            qdrant.search(5,2,List.of(1.,0.),"chapter",List.of(),3);
            assertEquals(.4,sent.get().path("score_threshold").asDouble());
            var a = new QdrantIndex.Item(5,2,"chapter",0,0,0,30,"说明");
            var b = new QdrantIndex.Item(5,2,"timeline",0,0,0,30,"说明");
            assertEquals(5,UUID.fromString(a.id()).version());
            assertNotEquals(a.id(),b.id());
            assertNotEquals(config.collection,settings(config.qdrant.toString(),3).collection);
        } finally { server.stop(0); }
    }

    @Test void expiredTaskRemovalCoversAllOwnedEmbeddingVersionsAndOnlyItsTaskId() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var config = settings("http://127.0.0.1:" + server.getAddress().getPort(), 2);
        var old = "vt_test_fedcba9876543210";
        var removed = new java.util.concurrent.CopyOnWriteArrayList<String>();
        server.createContext("/collections", exchange -> {
            var path = exchange.getRequestURI().getPath();
            byte[] response;
            if (path.equals("/collections")) {
                var names = List.of(config.collection,old,"neighbor_fedcba9876543210","vt_test_backup");
                response = JSON.writeValueAsBytes(Map.of("result",Map.of("collections",names.stream()
                        .map(name -> Map.of("name",name)).toList())));
            } else {
                var body = JSON.readTree(exchange.getRequestBody());
                removed.add(path + " " + body.path("filter").toString());
                response = JSON.writeValueAsBytes(Map.of("result",Map.of()));
            }
            exchange.sendResponseHeaders(200,response.length);
            exchange.getResponseBody().write(response);
            exchange.close();
        });
        server.start();
        try {
            new QdrantIndex(config,JSON).deleteTask(17);
            var filter = "{\"must\":[{\"key\":\"task_id\",\"match\":{\"value\":17}}]}";
            assertEquals(2,removed.size());
            for (var name : List.of(old, config.collection)) {
                String request = removed.stream().filter(r -> r.startsWith("/collections/" + name + "/points/delete ")).findFirst().orElseThrow();
                assertEquals(JSON.readTree(filter), JSON.readTree(request.substring(request.indexOf(' ') + 1)));
            }
        } finally { server.stop(0); }
    }

    @Test void rebuildingSameJobSkipsAllPersistedEmbeddingsAndFailureLeavesParseUntouched() throws Exception {
        var jobs = mock(IndexJobs.class);
        var qdrant = mock(QdrantIndex.class);
        var embeddings = mock(EmbeddingClient.class);
        var chapters = mock(ChapterStore.class);
        var timeline = mock(TimelineStore.class);
        var service = new IndexService(jobs, settings("http://127.0.0.1",2),embeddings,qdrant,
                mock(Bm25IndexCache.class),timeline,chapters,mock(StringRedisTemplate.class),JSON,mock(DeepSeekSettings.class));
        var job = new IndexJobs.Job(4,2,3);
        when(chapters.outline(4)).thenReturn(List.of(new VideoChapter(0,0,30,"介绍","预算",List.of())));
        when(timeline.all(4,2)).thenReturn(List.of(new TimelineEntry(0,0,30,"预算是 41871",
                List.of(new TimelineSource(VideoContext.Source.ASR,"T1",null)))));
        var hashes = new java.util.HashMap<String,String>();
        when(qdrant.existingHashes(anyList())).thenAnswer(call -> Map.copyOf(hashes));
        when(embeddings.embed(anyList(),eq(false))).thenReturn(List.of(List.of(0.,1.),List.of(1.,0.)));
        doAnswer(call -> {
            List<QdrantIndex.Item> items = call.getArgument(0);
            for (var item : items) hashes.put(item.id(),item.hash());
            return null;
        }).when(qdrant).upsert(anyList(),anyList());
        doAnswer(call -> {
            call.getArgument(1, IndexJobs.BatchWriter.class).write();
            return null;
        }).when(jobs).writeCurrent(eq(job), any());
        service.build(job);
        service.build(job);
        verify(jobs,times(2)).finish(job,null);
        verify(embeddings).embed(anyList(),eq(false));
        verify(qdrant).upsert(anyList(),anyList());
        doThrow(new java.io.IOException("offline")).when(qdrant).prepare();
        service.build(job);
        verify(jobs).finish(eq(job),contains("失败"));
    }
}
