package com.videotrace.upload;

import com.videotrace.parse.VideoParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.Proxy;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.stream.Stream;
import okhttp3.Call;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.util.DigestUtils;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.server.ResponseStatusException;
import org.wildfly.common.net.CidrAddress;
import org.wildfly.common.net.Inet;

@Service
class VideoLinkImporter {
    private final UploadService uploads;
    private final VideoParser parser;
    private final BilibiliDownloader bilibili;
    private final Call.Factory client;
    private final Semaphore slot = new Semaphore(1);

    @Autowired
    VideoLinkImporter(UploadService uploads, VideoParser parser, BilibiliDownloader bilibili) {
        this(uploads, parser, bilibili, new OkHttpClient.Builder()
                .proxy(Proxy.NO_PROXY)
                .dns(VideoLinkImporter::publicAddresses)
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .callTimeout(Duration.ofMinutes(15))
                .readTimeout(Duration.ofSeconds(30))
                .build());
    }

    VideoLinkImporter(UploadService uploads, VideoParser parser, BilibiliDownloader bilibili, Call.Factory client) {
        this.uploads = uploads;
        this.parser = parser;
        this.bilibili = bilibili;
        this.client = client;
    }

    UploadController.UploadStatus importVideo(String value) throws Exception {
        HttpUrl url = value == null || value.length() > 8192 ? null : HttpUrl.parse(value.strip());
        if (!slot.tryAcquire()) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "已有视频正在导入，请稍后重试");
        try {
            Path directory = Files.createTempDirectory("videotrace-import-");
            try {
                return downloadAndStore(url, directory);
            } finally {
                FileSystemUtils.deleteRecursively(directory);
            }
        } finally {
            slot.release();
        }
    }

    private record Download(String name, String id) {}

    private UploadController.UploadStatus downloadAndStore(HttpUrl url, Path directory) throws Exception {
        Path input = directory.resolve("input");
        Download result;
        try {
            result = download(url, input);
        } catch (IOException failure) {
            // Signed links can contain credentials. Never log the upstream URL or response.
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "视频下载失败，请检查链接是否有效、可公开访问且未过期");
        }
        try {
            parser.validateInput(directory);
        } catch (VideoParser.InvalidMediaException invalid) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, invalid.getMessage());
        }
        String name = result.name();
        if (!UploadService.validFilename(name)) name = "视频-" + result.id().substring(0, 12);
        return uploads.storeDownloaded(result.id(), name, Files.size(input), input);
    }

    private Download download(HttpUrl url, Path input) throws Exception {
        HttpUrl original = url;
        boolean shortLink = false;
        for (int redirects = 0; redirects <= 3; redirects++) {
            if (url == null || !url.username().isEmpty() || !url.password().isEmpty()
                    || url.port() != HttpUrl.defaultPort(url.scheme())) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请输入使用标准端口的 B 站视频链接或公网视频直链");
            }
            if (shortLink && original.queryParameter("p") != null && url.queryParameter("p") == null) {
                url = url.newBuilder().addQueryParameter("p", original.queryParameter("p")).build();
            }
            String page = BilibiliDownloader.videoPage(url);
            if (page != null) {
                String name = bilibili.download(page, input);
                try (InputStream video = Files.newInputStream(input)) {
                    return new Download(name, DigestUtils.md5DigestAsHex(video));
                }
            }
            if (url.host().equals("b23.tv")) {
                shortLink = true;
                url = url.newBuilder().scheme("https").port(443).build();
            } else if (shortLink) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "该 B 站短链未指向普通视频，请粘贴原播放页链接");
            }
            // Literal IPs may bypass the HTTP client's DNS callback.
            if (url.host().contains(":") || url.host().matches("[0-9.]+")) publicAddresses(url.host());
            Request request = new Request.Builder().url(url).header("Accept-Encoding", "identity").build();
            try (Response response = client.newCall(request).execute()) {
                if (response.isRedirect()) {
                    String location = response.header("Location");
                    HttpUrl next = location == null ? null : url.resolve(location);
                    if (next == null || (url.isHttps() && !next.isHttps())) break;
                    url = next;
                    continue;
                }
                if (response.code() != 200 || response.body() == null || response.header("Content-Range") != null) {
                    throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "无法获取完整视频，请检查链接和访问权限");
                }
                if (shortLink) break;
                MessageDigest digest = MessageDigest.getInstance("MD5");
                copy(response.body(), input, digest);
                return new Download(original.pathSegments().getLast(), HexFormat.of().formatHex(digest.digest()));
            }
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "链接跳转异常，请直接粘贴最终视频地址");
    }

    private static void copy(ResponseBody body, Path input, MessageDigest digest) throws IOException {
        long length = body.contentLength();
        if (length > UploadService.MAX_BYTES) throw tooLarge();
        if (body.contentType() != null && body.contentType().type().equals("text")) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY, "链接返回了文本或网页，请粘贴视频文件直链");
        }
        long size = 0;
        try (InputStream source = body.byteStream(); var output = Files.newOutputStream(input)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = source.read(buffer)) != -1) {
                size += read;
                if (size > UploadService.MAX_BYTES) throw tooLarge();
                digest.update(buffer, 0, read);
                output.write(buffer, 0, read);
            }
        }
        if (size == 0 || (length >= 0 && size != length)) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "视频文件为空或下载不完整");
        }
    }

    static ResponseStatusException tooLarge() {
        return new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "单个文件最大为 2,050 MiB");
    }

    // OkHttp connects to these exact addresses, with no second resolution after validation.
    private static List<InetAddress> publicAddresses(String host) throws UnknownHostException {
        List<InetAddress> addresses = Dns.SYSTEM.lookup(host);
        if (!addresses.stream().allMatch(VideoLinkImporter::isPublic)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "仅支持公网视频直链");
        }
        return addresses;
    }

    private static final CidrAddress GLOBAL_IPV6 = Inet.parseCidrAddress("2000::/3");
    private static final List<CidrAddress> RESERVED = Stream.of(
            "0.0.0.0/8", "10.0.0.0/8", "100.64.0.0/10", "127.0.0.0/8", "169.254.0.0/16",
            "172.16.0.0/12", "192.0.0.0/24", "192.0.2.0/24", "192.88.99.0/24", "192.168.0.0/16",
            "198.18.0.0/15", "198.51.100.0/24", "203.0.113.0/24", "224.0.0.0/3",
            "2001::/23", "2001:db8::/32", "2002::/16", "3fff::/20"
    ).map(Inet::parseCidrAddress).toList();

    static boolean isPublic(InetAddress address) {
        return (address instanceof Inet4Address || GLOBAL_IPV6.matches(address))
                && RESERVED.stream().noneMatch(range -> range.matches(address));
    }
}
