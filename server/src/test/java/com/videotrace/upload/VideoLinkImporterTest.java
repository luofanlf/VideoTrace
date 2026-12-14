package com.videotrace.upload;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.videotrace.parse.VideoParser;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RReadWriteLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.util.DigestUtils;
import org.springframework.web.server.ResponseStatusException;

class VideoLinkImporterTest {
    private final UploadService uploads = mock(UploadService.class);
    private final VideoParser parser = mock(VideoParser.class);
    private final BilibiliDownloader bilibili = mock(BilibiliDownloader.class);

    private VideoLinkImporter importer(Interceptor upstream) {
        return new VideoLinkImporter(uploads, parser, bilibili, new OkHttpClient.Builder().addInterceptor(upstream).build());
    }

    private static Response.Builder response(Request request, int status) {
        return new Response.Builder().protocol(Protocol.HTTP_1_1).request(request).code(status).message("fixture")
                .body(ResponseBody.create("", null));
    }

    @Test void shortLinkSelectsOnlyTheRequestedPartAndPublishesTheMergedBytes() throws Exception {
        var service = importer(chain -> {
            assertEquals("https://b23.tv/abc?p=13", chain.request().url().toString());
            return response(chain.request(), 302).header("Location",
                    "https://m.bilibili.com/video/BV1JA411c7VT?share_source=copy&t=90").build();
        });
        byte[] merged = {1, 2, 3, 4};
        when(bilibili.download(eq("https://www.bilibili.com/video/BV1JA411c7VT/?p=13"), any())).thenAnswer(call -> {
            Files.write(call.getArgument(1, Path.class), merged);
            return "课程 p13.mp4";
        });
        when(uploads.storeDownloaded(eq(DigestUtils.md5DigestAsHex(merged)), eq("课程 p13.mp4"), eq(4L), any()))
                .thenReturn(UploadController.UploadStatus.completed(42));
        assertEquals(42L, service.importVideo("http://b23.tv/abc?p=13").mediaId());
        verify(parser).validateInput(any());
    }

    @Test void restrictsTheExtractorToCanonicalVideoPages() throws Exception {
        assertEquals("https://www.bilibili.com/video/av123/",
                BilibiliDownloader.videoPage(okhttp3.HttpUrl.get("https://bilibili.com/video/av123/?foo=1")));
        var service = importer(chain -> response(chain.request(), 302)
                .header("Location", "https://www.bilibili.com.example.org/video/av123").build());
        for (String url : new String[]{"https://b23.tv/abc", "https://www.bilibili.com/video/av123?p=-1",
                "https://www.bilibili.com/video/av123?p=1%20--exec", "https://www.bilibili.com/bangumi/play/ep12"}) {
            assertThrows(ResponseStatusException.class, () -> service.importVideo(url));
        }
        verifyNoInteractions(bilibili, uploads, parser);
    }

    @Test void rejectsLocalAndReservedDestinationsBeforeConnecting() throws Exception {
        var service = importer(chain -> fail("unexpected request"));
        for (String url : new String[]{"file:///video", "http://127.1/v", "http://[::1]/v",
                "https://[::ffff:127.0.0.1]/v", "http://169.254.169.254/v", "http://10.1.1.1/v",
                "https://user:pass@example.com/v", "http://example.com:9010/v"}) {
            var error = assertThrows(ResponseStatusException.class, () -> service.importVideo(url), url);
            assertEquals(400, error.getStatusCode().value());
        }
        assertFalse(VideoLinkImporter.isPublic(InetAddress.getByName("fc00::1")));
        assertFalse(VideoLinkImporter.isPublic(InetAddress.getByName("100.64.12.34")));
        assertTrue(VideoLinkImporter.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(VideoLinkImporter.isPublic(InetAddress.getByName("2606:4700:4700::1111")));
    }

    @Test void validatesEveryRedirectAndDoesNotPublishWebPagesOrOversizedFiles() {
        var service = importer(chain -> switch (chain.request().url().encodedPath()) {
            case "/redirect" -> response(chain.request(), 302).header("Location", "https://192.168.0.1/v").build();
            case "/html" -> response(chain.request(), 200).body(ResponseBody.create("page", MediaType.get("text/html"))).build();
            case "/large" -> response(chain.request(), 200)
                    .body(ResponseBody.create(new okio.Buffer(), null, UploadService.MAX_BYTES + 1)).build();
            default -> fail("unexpected request");
        });
        assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> service.importVideo("https://example.com/redirect")).getStatusCode().value());
        assertEquals(422, assertThrows(ResponseStatusException.class,
                () -> service.importVideo("https://example.com/html")).getStatusCode().value());
        assertEquals(413, assertThrows(ResponseStatusException.class,
                () -> service.importVideo("https://example.com/large")).getStatusCode().value());
        verifyNoInteractions(uploads, parser);
    }

    @Test @EnabledIfEnvironmentVariable(named = "VT_PARSE_FIXTURES", matches = ".+")
    void probesRealVideoAndDiscardsSignatureAndScratchFiles() throws Exception {
        var realParser = new VideoParser(null, "test", new ObjectMapper(), "ffmpeg",
                System.getenv().getOrDefault("VT_FFPROBE", "ffprobe"), 20, 0.4, 2, 12, null);
        Path fixtures = Path.of(System.getenv("VT_PARSE_FIXTURES"));
        byte[] video = Files.readAllBytes(fixtures.resolve("still-silent.mp4"));
        var client = new OkHttpClient.Builder().addInterceptor(chain -> {
            String path = chain.request().url().encodedPath();
            byte[] bytes = path.equals("/invalid") ? new byte[]{1, 2, 3} : video;
            return response(chain.request(), 200).body(ResponseBody.create(bytes, null)).build();
        }).build();
        var service = new VideoLinkImporter(uploads, realParser, bilibili, client);
        assertThrows(ResponseStatusException.class, () -> service.importVideo("https://example.com/invalid"));
        verifyNoInteractions(uploads);
        service.importVideo("https://example.com/%E8%AF%BE.mp4?sig=secret");
        var input = ArgumentCaptor.forClass(Path.class);
        verify(uploads).storeDownloaded(eq(DigestUtils.md5DigestAsHex(video)), eq("课.mp4"), eq((long) video.length), input.capture());
        assertFalse(Files.exists(input.getValue().getParent()));
    }

    @Test void completedLocalFileReusesItsMediaIdUnderTheSameWriterLock() throws Exception {
        var locks = mock(RedissonClient.class);
        var lock = mock(RReadWriteLock.class);
        var writer = mock(RLock.class);
        when(locks.getReadWriteLock(UploadService.stateLock("digest"))).thenReturn(lock);
        when(lock.writeLock()).thenReturn(writer);
        var retention = mock(SourceRetention.class);
        when(retention.retireLocked("digest")).thenReturn(new MediaMapper.StoredSource(7, 12, "existing", "COMPLETED", true));
        var objects = mock(UploadObjects.class);
        var service = new UploadService(null, locks, objects, null, retention);
        assertEquals(7L, service.storeDownloaded("digest", "remote.mp4", 12, Path.of("input")).mediaId());
        verify(writer).lockInterruptibly();
        verify(writer).unlock();
        verifyNoInteractions(objects);
    }

    @Test void publicationRequiresVerifiedStorageAndRestoresAnExpiredSource() throws Exception {
        var locks = mock(RedissonClient.class, RETURNS_DEEP_STUBS);
        var redis = mock(StringRedisTemplate.class, RETURNS_DEEP_STUBS);
        when(redis.opsForHash().entries(anyString())).thenReturn(Map.of());
        var retention = mock(SourceRetention.class);
        when(retention.retireLocked("digest")).thenReturn(new MediaMapper.StoredSource(7, 12, "old", "EXPIRED", false));
        var objects = mock(UploadObjects.class);
        var media = mock(MediaMapper.class);
        var service = new UploadService(redis, locks, objects, media, retention);
        var input = Path.of("input");
        when(objects.putAndVerify("digest", input, "old")).thenReturn(null, "replacement");
        var failure = assertThrows(ResponseStatusException.class, () -> service.storeDownloaded("digest", "file.mp4", 12, input));
        assertEquals(422, failure.getStatusCode().value());
        verifyNoInteractions(media);
        when(media.findCompleted("digest")).thenReturn(new MediaMapper.CompletedMedia(7, 12));
        assertEquals(7L, service.storeDownloaded("digest", "file.mp4", 12, input).mediaId());
        verify(media).recordCompletion("digest", "file.mp4", 12, "replacement");
    }
}
