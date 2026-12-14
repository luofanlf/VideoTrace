package com.videotrace.upload;

import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/upload")
public class UploadController {
    public record CheckRequest(String identifier, String filename, long totalSize, int totalChunks) {}
    public record MergeRequest(String identifier) {}
    public record LinkRequest(String url) {}
    public record UploadStatus(String status, List<Integer> uploadedChunks, Long mediaId) {
        static UploadStatus completed(long id) {
            return new UploadStatus("COMPLETED", List.of(), id);
        }
    }

    private static final Logger log = LoggerFactory.getLogger(UploadController.class);
    private final UploadService uploads;
    private final VideoLinkImporter links;

    public UploadController(UploadService uploads, VideoLinkImporter links) {
        this.uploads = uploads;
        this.links = links;
    }

    @PostMapping("/import")
    public UploadStatus importVideo(@RequestBody LinkRequest request) throws Exception {
        return links.importVideo(request.url());
    }

    @PostMapping("/check")
    public UploadStatus check(@RequestBody CheckRequest request) {
        return uploads.check(request);
    }

    @PostMapping(value = "/chunk", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Void> chunk(@RequestParam String identifier, @RequestParam int chunkNumber,
                                      @RequestParam String chunkMd5, @RequestParam MultipartFile file) throws Exception {
        uploads.putChunk(identifier, chunkNumber, chunkMd5, file);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/merge")
    public UploadStatus merge(@RequestBody MergeRequest request) throws Exception {
        return uploads.merge(request.identifier());
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> protocolError(ResponseStatusException error) {
        return ResponseEntity.status(error.getStatusCode()).body(Map.of("message", error.getReason()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, String>> tooLarge() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of("message", "分片大小超过上限"));
    }

    @ExceptionHandler({
        org.springframework.web.bind.MissingServletRequestParameterException.class,
        org.springframework.web.multipart.support.MissingServletRequestPartException.class,
        org.springframework.web.method.annotation.MethodArgumentTypeMismatchException.class,
        org.springframework.http.converter.HttpMessageNotReadableException.class
    })
    public ResponseEntity<Map<String, String>> badRequest() {
        return ResponseEntity.badRequest().body(Map.of("message", "上传参数缺失或格式错误"));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, String>> infrastructureError(Exception error) {
        log.error("Upload operation failed", error);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("message", "上传服务暂时不可用，请稍后重试"));
    }
}
