package com.vaultsens.sdk;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLConnection;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Synchronous Java client for the VaultSens API. Responses retain the API's JSON envelope. */
public final class VaultSensClient {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String API = "/api/v1";
    /** Files larger than this are uploaded in parts automatically (the single-request limit is 50 MB). */
    public static final long CHUNKED_UPLOAD_THRESHOLD = 45L * 1024 * 1024;
    /** Time allowed for one part (16 MB) or for joining the parts. */
    private static final Duration PART_TIMEOUT = Duration.ofSeconds(120);
    private final String baseUrl;
    private final HttpClient http;
    private String apiKey;
    private String apiSecret;
    private Duration timeout = Duration.ofSeconds(30);
    private int retries = 2;

    public VaultSensClient(String baseUrl, String apiKey, String apiSecret) {
        this(baseUrl, apiKey, apiSecret, HttpClient.newHttpClient());
    }

    public VaultSensClient(String baseUrl, String apiKey, String apiSecret, HttpClient http) {
        String value = Objects.requireNonNull(baseUrl, "baseUrl").replaceAll("/+$", "");
        URI uri = URI.create(value);
        if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("baseUrl must be an HTTP(S) origin or base path");
        }
        this.baseUrl = value;
        this.apiKey = apiKey;
        this.apiSecret = apiSecret;
        this.http = Objects.requireNonNull(http, "http");
    }

    public void setAuth(String apiKey, String apiSecret) {
        this.apiKey = apiKey;
        this.apiSecret = apiSecret;
    }

    public void setTimeout(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.timeout = timeout;
    }

    /** Number of retries for GET requests after 429, 5xx, timeout, or transport failure. */
    public void setRetries(int retries) {
        if (retries < 0) throw new IllegalArgumentException("retries must be nonnegative");
        this.retries = retries;
    }

    public JsonNode uploadFile(Path file) { return uploadFile(file, new UploadOptions()); }

    /**
     * Upload one file. Files over 45 MB are sent in parts automatically, so files up to your plan's limit work.
     * Set {@link UploadOptions#onProgress} to follow large uploads.
     */
    public JsonNode uploadFile(Path file, UploadOptions options) {
        if (sizeOf(file) > CHUNKED_UPLOAD_THRESHOLD) return uploadLargeFile(file, options);
        Multipart form = new Multipart();
        form.file("file", file, options);
        form.fields(options, true);
        return request("POST", API + "/files/upload", form.body(), form.contentType());
    }

    /**
     * Upload a file in parts (any size up to your plan's limit). Each part is retried up to 3 times on
     * network or server errors. If the upload fails, its parts are deleted on the server.
     */
    public JsonNode uploadLargeFile(Path file, UploadOptions options) {
        Objects.requireNonNull(options, "options");
        long size = sizeOf(file);
        String filename = options.filename == null ? file.getFileName().toString() : options.filename;
        int dot = filename.lastIndexOf('.');
        String ext = dot >= 0 ? filename.substring(dot) : "";
        // Same rule as single uploads: a custom name without an extension keeps the original one.
        String finalName = options.name == null ? filename : (options.name.contains(".") ? options.name : options.name + ext);
        String mime = options.mimeType != null ? options.mimeType : detectMimeType(file, filename);
        JsonNode session = startUpload(finalName, size, mime, options.folderId, options.compression, options.visibility).path("data");
        String uploadId = session.path("id").asText();
        int totalParts = session.path("totalParts").asInt();
        int partSize = session.path("partSize").asInt();
        try (RandomAccessFile in = new RandomAccessFile(file.toFile(), "r")) {
            long uploaded = 0;
            for (int n = 1; n <= totalParts; n++) {
                byte[] data = new byte[(int) Math.min(partSize, size - uploaded)];
                in.readFully(data);
                for (int attempt = 1; ; attempt++) {
                    try {
                        uploadPart(uploadId, n, data);
                        break;
                    } catch (VaultSensException e) {
                        int status = e.getStatus();
                        boolean retryable = status == 0 || status == 408 || status == 429 || status >= 500;
                        if (attempt >= 3 || !retryable) throw e;
                        delay();
                    }
                }
                uploaded += data.length;
                if (options.onProgress != null) options.onProgress.onProgress(uploaded, size);
            }
            return completeUpload(uploadId);
        } catch (IOException | RuntimeException e) {
            try { abortUpload(uploadId); } catch (RuntimeException ignored) { /* best effort */ }
            if (e instanceof IOException io) throw new UncheckedIOException(io);
            throw (RuntimeException) e;
        }
    }

    /** Low-level chunked upload: start a session. Most apps should use uploadFile. */
    public JsonNode startUpload(String filename, long size, String mimeType, String folderId, String compression) {
        return startUpload(filename, size, mimeType, folderId, compression, "public");
    }

    public JsonNode startUpload(String filename, long size, String mimeType, String folderId, String compression, String visibility) {
        ObjectNode body = JSON.createObjectNode().put("filename", filename).put("size", size);
        if (mimeType != null) body.put("mimeType", mimeType);
        if (folderId != null) body.put("folderId", folderId);
        if (compression != null) body.put("compression", compression);
        body.put("visibility", visibility);
        return request("POST", API + "/uploads", jsonBody(body), "application/json");
    }

    /** Send part {@code partNumber} (1-based). Every part is {@code partSize} bytes except the last. */
    public JsonNode uploadPart(String uploadId, int partNumber, byte[] data) {
        return request("PUT", API + "/uploads/" + segment(uploadId) + "/parts/" + partNumber,
                HttpRequest.BodyPublishers.ofByteArray(data), "application/octet-stream", PART_TIMEOUT);
    }

    /** Status of a chunked upload, including {@code receivedParts} (to resume after an interruption). */
    public JsonNode getUpload(String uploadId) {
        return request("GET", API + "/uploads/" + segment(uploadId), null, null);
    }

    /**
     * Join the parts and store the file. Safe to retry; returns the same file record as uploadFile.
     * Large files are finished in the background: the API answers 202 and this method waits, checking the
     * upload every 3 seconds (for up to 6 hours), until the file is ready.
     */
    public JsonNode completeUpload(String uploadId) {
        return completeUpload(uploadId, Duration.ofSeconds(3), Duration.ofHours(6));
    }

    /** {@link #completeUpload(String)} with a custom polling interval and maximum wait. */
    public JsonNode completeUpload(String uploadId, Duration pollInterval, Duration waitTimeout) {
        long deadline = System.nanoTime() + waitTimeout.toNanos();
        int resumes = 0;
        JsonNode done = callComplete(uploadId);
        while (done == null) {
            if (System.nanoTime() > deadline) {
                throw new VaultSensException("Timed out waiting for the upload to finish", 408, (JsonNode) null);
            }
            try {
                Thread.sleep(pollInterval.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new VaultSensException("Interrupted while waiting for the upload to finish", 0, e);
            }
            JsonNode session;
            try {
                session = getUpload(uploadId).path("data");
            } catch (VaultSensException e) {
                if (e.getStatus() == 0 || e.getStatus() == 408 || e.getStatus() >= 500) continue;
                throw e;
            }
            String status = session.path("status").asText("");
            JsonNode error = session.path("error");
            int errorStatus = error.path("status").asInt(0);
            if (status.equals("completed") && session.hasNonNull("file")) {
                ObjectNode result = JSON.createObjectNode();
                result.put("status", 200);
                result.put("message", "File uploaded successfully");
                result.set("data", session.get("file"));
                return result;
            }
            if (status.equals("completed")) {
                done = callComplete(uploadId); // older API: ask for the file again
            } else if (status.equals("failed") || status.equals("aborted")) {
                throw new VaultSensException(error.path("message").asText("Upload " + status),
                        errorStatus != 0 ? errorStatus : 410, session);
            } else if (status.equals("open")) {
                // Completing was interrupted (e.g. a server restart) or parts are missing.
                if (errorStatus == 400 || resumes >= 5) {
                    throw new VaultSensException(error.path("message").asText("The upload could not be completed"),
                            errorStatus != 0 ? errorStatus : 500, session);
                }
                resumes++;
                done = callComplete(uploadId); // resumes where it stopped
            }
        }
        return done;
    }

    /** The response with the file, or null while the server is still working on it (202 or a proxy timeout). */
    private JsonNode callComplete(String uploadId) {
        JsonNode result;
        try {
            result = request("POST", API + "/uploads/" + segment(uploadId) + "/complete", null, null, PART_TIMEOUT);
        } catch (VaultSensException e) {
            int s = e.getStatus();
            if (s == 0 || s == 408 || s == 502 || s == 503 || s == 504 || s == 524) return null;
            throw e;
        }
        JsonNode data = result.path("data");
        if (data.isObject() && "completing".equals(data.path("status").asText()) && data.has("totalParts")) {
            return null;
        }
        return result;
    }

    /** Cancel a chunked upload and delete its parts. */
    public JsonNode abortUpload(String uploadId) {
        return request("DELETE", API + "/uploads/" + segment(uploadId), null, null);
    }

    private static long sizeOf(Path file) {
        try { return Files.size(Objects.requireNonNull(file, "file")); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    /**
     * The OS lookup returns null on many Linux servers (no mime database); fall back to the file name so
     * images and PDFs aren't sent as application/octet-stream, which the API rejects as a type mismatch.
     */
    private static String detectMimeType(Path path, String filename) {
        String mime = null;
        try { mime = Files.probeContentType(path); }
        catch (IOException ignored) { /* fall back below */ }
        if (mime == null) mime = URLConnection.guessContentTypeFromName(filename);
        return mime == null ? "application/octet-stream" : mime;
    }

    public JsonNode uploadFiles(List<Path> files) { return uploadFiles(files, new UploadOptions()); }

    /** Upload up to 20 files using each path's filename and detected MIME type. */
    public JsonNode uploadFiles(List<Path> files, UploadOptions options) {
        if (files == null || files.isEmpty() || files.size() > 20) {
            throw new IllegalArgumentException("files must contain between 1 and 20 paths");
        }
        Multipart form = new Multipart();
        for (Path file : files) form.file("files", file, new UploadOptions());
        form.fields(options, true);
        return request("POST", API + "/files/upload", form.body(), form.contentType());
    }

    /** Upload files with an optional filename and MIME type for each item. */
    public JsonNode uploadFilesWithMetadata(List<FileUpload> files, UploadOptions options) {
        if (files == null || files.isEmpty() || files.size() > 20) {
            throw new IllegalArgumentException("files must contain between 1 and 20 items");
        }
        Multipart form = new Multipart();
        for (FileUpload file : files) {
            form.file("files", file.path(), new UploadOptions()
                    .filename(file.filename()).mimeType(file.mimeType()));
        }
        form.fields(options, true);
        return request("POST", API + "/files/upload", form.body(), form.contentType());
    }

    public JsonNode listFiles() { return request("GET", API + "/files", null, null); }

    /** Pass "root" for files in the root folder. */
    public JsonNode listFiles(String folderId) {
        return request("GET", API + "/files?folderId=" + encode(folderId), null, null);
    }

    public JsonNode getFileMetadata(String fileId) {
        return request("GET", API + "/files/metadata/" + segment(fileId), null, null);
    }

    public JsonNode setFileVisibility(String fileId, String visibility) {
        ObjectNode body = JSON.createObjectNode().put("visibility", visibility);
        return request("PATCH", API + "/files/" + segment(fileId) + "/visibility", jsonBody(body), "application/json");
    }

    public JsonNode createPlaybackGrant(String fileId, int expiresInSeconds) {
        ObjectNode body = JSON.createObjectNode().put("expiresInSeconds", expiresInSeconds);
        return request("POST", API + "/files/" + segment(fileId) + "/playback-grants", jsonBody(body), "application/json");
    }

    public JsonNode createMediaPackage(String entrypoint, List<Map<String, String>> files) {
        ObjectNode body = JSON.createObjectNode().put("entrypoint", entrypoint);
        body.set("files", JSON.valueToTree(files));
        return request("POST", API + "/media/packages", jsonBody(body), "application/json");
    }

    public JsonNode setMediaPackageVisibility(String packageId, String visibility) {
        ObjectNode body = JSON.createObjectNode().put("visibility", visibility);
        return request("PATCH", API + "/media/packages/" + segment(packageId) + "/visibility", jsonBody(body), "application/json");
    }

    public JsonNode deleteMediaPackage(String packageId) {
        return request("DELETE", API + "/media/packages/" + segment(packageId), null, null);
    }

    public JsonNode createMediaPackagePlaybackGrant(String packageId, int expiresInSeconds) {
        ObjectNode body = JSON.createObjectNode().put("expiresInSeconds", expiresInSeconds);
        return request("POST", API + "/media/packages/" + segment(packageId) + "/playback-grants", jsonBody(body), "application/json");
    }

    public JsonNode updateFile(String fileId, Path file) {
        return updateFile(fileId, file, new UploadOptions());
    }

    public JsonNode updateFile(String fileId, Path file, UploadOptions options) {
        Multipart form = new Multipart();
        form.file("file", file, options);
        form.fields(options, false);
        return request("PUT", API + "/files/" + segment(fileId), form.body(), form.contentType());
    }

    public JsonNode deleteFile(String fileId) {
        return request("DELETE", API + "/files/" + segment(fileId), null, null);
    }

    public JsonNode listFolders() { return request("GET", API + "/folders", null, null); }

    public JsonNode createFolder(String name) { return createFolder(name, null); }

    public JsonNode createFolder(String name, String parentId) {
        ObjectNode body = JSON.createObjectNode().put("name", Objects.requireNonNull(name, "name"));
        if (parentId != null) body.put("parentId", parentId);
        return request("POST", API + "/folders", jsonBody(body), "application/json");
    }

    public JsonNode renameFolder(String folderId, String name) {
        ObjectNode body = JSON.createObjectNode().put("name", Objects.requireNonNull(name, "name"));
        return request("PATCH", API + "/folders/" + segment(folderId), jsonBody(body), "application/json");
    }

    public JsonNode deleteFolder(String folderId) {
        return request("DELETE", API + "/folders/" + segment(folderId), null, null);
    }

    public JsonNode getMetrics() { return request("GET", API + "/metrics", null, null); }

    public String buildFileUrl(String fileId) { return buildFileUrl(fileId, Map.of()); }

    /** Build a public file URL with optional width, height, format, quality, and fit parameters. */
    public String buildFileUrl(String fileId, Map<String, ?> transforms) {
        StringBuilder url = new StringBuilder(baseUrl).append(API).append("/files/").append(segment(fileId));
        for (Map.Entry<String, ?> entry : Objects.requireNonNull(transforms, "transforms").entrySet()) {
            if (!List.of("width", "height", "format", "quality", "fit").contains(entry.getKey())) {
                throw new IllegalArgumentException("Unsupported transform: " + entry.getKey());
            }
            if (entry.getValue() != null) {
                url.append(url.indexOf("?") < 0 ? '?' : '&')
                        .append(encode(entry.getKey())).append('=').append(encode(entry.getValue().toString()));
            }
        }
        return url.toString();
    }

    private JsonNode request(String method, String path, HttpRequest.BodyPublisher body, String contentType) {
        return request(method, path, body, contentType, timeout);
    }

    private JsonNode request(String method, String path, HttpRequest.BodyPublisher body, String contentType, Duration requestTimeout) {
        if (apiKey == null || apiKey.isBlank() || apiSecret == null || apiSecret.isBlank()) {
            throw new VaultSensException("API key and secret are required", 401, (JsonNode) null);
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
                .timeout(requestTimeout.compareTo(timeout) > 0 ? requestTimeout : timeout)
                .header("x-api-key", apiKey)
                .header("x-api-secret", apiSecret)
                .header("Accept", "application/json");
        if (contentType != null) builder.header("Content-Type", contentType);
        HttpRequest req = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : body).build();
        int maxAttempts = method.equals("GET") ? retries + 1 : 1;
        for (int attempt = 0; attempt < maxAttempts; attempt++) {
            try {
                HttpResponse<String> response = http.send(req, HttpResponse.BodyHandlers.ofString());
                int status = response.statusCode();
                if (attempt + 1 < maxAttempts && (status == 429 || status >= 500)) {
                    delay();
                    continue;
                }
                JsonNode payload = parse(response.body());
                if (status < 200 || status >= 300) {
                    String message = payload.isObject()
                            ? payload.path("message").asText(payload.path("error").asText("HTTP " + status))
                            : "HTTP " + status;
                    throw new VaultSensException(message, status, payload);
                }
                return payload;
            } catch (HttpTimeoutException e) {
                if (attempt + 1 < maxAttempts) { delay(); continue; }
                throw new VaultSensException("Request timed out", 408, e);
            } catch (IOException e) {
                if (attempt + 1 < maxAttempts) { delay(); continue; }
                throw new VaultSensException("Request failed: " + e.getMessage(), 0, e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new VaultSensException("Request interrupted", 0, e);
            }
        }
        throw new IllegalStateException("No request attempt was made");
    }

    private static JsonNode parse(String body) {
        if (body == null || body.isEmpty()) return NullNode.instance;
        try { return JSON.readTree(body); }
        catch (IOException ignored) { return TextNode.valueOf(body); }
    }

    private static HttpRequest.BodyPublisher jsonBody(JsonNode body) {
        try { return HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)); }
        catch (IOException e) { throw new UncheckedIOException(e); }
    }

    private static String segment(String value) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException("ID is required");
        return encode(value);
    }

    private static String encode(String value) {
        return URLEncoder.encode(Objects.requireNonNull(value, "value"), StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static void delay() {
        try { Thread.sleep(400); }
        catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new VaultSensException("Request interrupted", 0, e);
        }
    }

    public static final class UploadOptions {
        private String name;
        private String compression;
        private String folderId;
        private String filename;
        private String mimeType;
        private String visibility = "public";
        private ProgressListener onProgress;

        public UploadOptions name(String value) { name = value; return this; }
        /** Called as a large file uploads in parts. */
        public UploadOptions onProgress(ProgressListener value) { onProgress = value; return this; }
        public UploadOptions compression(String value) { compression = value; return this; }
        public UploadOptions folderId(String value) { folderId = value; return this; }
        public UploadOptions filename(String value) { filename = value; return this; }
        public UploadOptions mimeType(String value) { mimeType = value; return this; }
        public UploadOptions visibility(String value) { visibility = value; return this; }
    }

    /** Progress of a chunked upload. */
    @FunctionalInterface
    public interface ProgressListener {
        void onProgress(long uploadedBytes, long totalBytes);
    }

    public record FileUpload(Path path, String filename, String mimeType) {
        public FileUpload {
            Objects.requireNonNull(path, "path");
        }
    }

    private static final class Multipart {
        private final String boundary = "vaultsens-" + UUID.randomUUID();
        private final List<HttpRequest.BodyPublisher> parts = new ArrayList<>();

        void file(String field, Path path, UploadOptions options) {
            Objects.requireNonNull(path, "file");
            Objects.requireNonNull(options, "options");
            if (!Files.isRegularFile(path)) throw new IllegalArgumentException("Not a regular file: " + path);
            String filename = options.filename == null ? path.getFileName().toString() : options.filename;
            String mime = options.mimeType != null ? options.mimeType : detectMimeType(path, filename);
            String header = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field
                    + "\"; filename=\"" + quoted(filename) + "\"\r\nContent-Type: " + safeHeader(mime) + "\r\n\r\n";
            parts.add(bytes(header));
            try { parts.add(HttpRequest.BodyPublishers.ofFile(path)); }
            catch (IOException e) { throw new UncheckedIOException(e); }
            parts.add(bytes("\r\n"));
        }

        void fields(UploadOptions options, boolean includeFolder) {
            Objects.requireNonNull(options, "options");
            field("name", options.name);
            field("compression", options.compression);
            if (includeFolder) field("folderId", options.folderId);
            if (includeFolder) field("visibility", options.visibility);
        }

        void field(String name, String value) {
            if (value != null) {
                parts.add(bytes("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + name
                        + "\"\r\n\r\n" + value + "\r\n"));
            }
        }

        HttpRequest.BodyPublisher body() {
            parts.add(bytes("--" + boundary + "--\r\n"));
            return HttpRequest.BodyPublishers.concat(parts.toArray(HttpRequest.BodyPublisher[]::new));
        }

        String contentType() { return "multipart/form-data; boundary=" + boundary; }

        private static HttpRequest.BodyPublisher bytes(String text) {
            return HttpRequest.BodyPublishers.ofByteArray(text.getBytes(StandardCharsets.UTF_8));
        }

        private static String quoted(String value) {
            return safeHeader(value).replace("\\", "\\\\").replace("\"", "\\\"");
        }

        private static String safeHeader(String value) {
            if (value.contains("\r") || value.contains("\n")) {
                throw new IllegalArgumentException("Multipart header contains a newline");
            }
            return value;
        }
    }
}
