# VaultSens Java SDK

Java 17+ client for VaultSens. It supports API key authentication, file uploads, folder management, metrics, and image transform URLs.

## Install

Version `0.1.3` is available from Maven Central. Add it to a Maven project:

```xml
<dependency>
  <groupId>io.github.lutheralien</groupId>
  <artifactId>vaultsens-sdk</artifactId>
  <version>0.1.3</version>
</dependency>
```

For Gradle:

```gradle
implementation 'io.github.lutheralien:vaultsens-sdk:0.1.3'
```

The only runtime dependency is Jackson Databind. The client uses the JDK HTTP client.

## Quick start

```java
import com.vaultsens.sdk.VaultSensClient;
import java.nio.file.Path;

VaultSensClient client = new VaultSensClient(
    "https://api.vaultsens.com",
    System.getenv("VAULTSENS_API_KEY"),
    System.getenv("VAULTSENS_API_SECRET")
);

var result = client.uploadFile(Path.of("photo.png"),
    new VaultSensClient.UploadOptions().name("hero").compression("low"));
String fileId = result.path("data").path("_id").asText();
System.out.println(client.buildFileUrl(fileId));
```

Responses are Jackson `JsonNode` values with the API's `status`, `message`, and `data` fields. Request methods are synchronous.

## Authentication and configuration

The client sends `x-api-key` and `x-api-secret` on every API request. Do not put secrets in source code or in public file URLs.

```java
client.setAuth("new-key", "new-secret");
client.setTimeout(java.time.Duration.ofSeconds(15));
client.setRetries(2);
```

GET requests retry HTTP 429 and 5xx responses, timeouts, and transport failures. Writes are sent once so an upload or mutation is not duplicated after an uncertain network failure.

## Files

```java
var all = client.listFiles();
var root = client.listFiles("root");
var inFolder = client.listFiles("folder-id");
var metadata = client.getFileMetadata("file-id");

var options = new VaultSensClient.UploadOptions()
    .name("hero")
    .filename("photo.png")
    .mimeType("image/png")
    .compression("medium")
    .folderId("folder-id");
var uploaded = client.uploadFile(Path.of("photo.png"), options);
var batch = client.uploadFiles(java.util.List.of(Path.of("a.png"), Path.of("b.png")),
    new VaultSensClient.UploadOptions().compression("low"));
var batchWithTypes = client.uploadFilesWithMetadata(java.util.List.of(
    new VaultSensClient.FileUpload(Path.of("a.png"), "a.png", "image/png"),
    new VaultSensClient.FileUpload(Path.of("b.jpg"), "b.jpg", "image/jpeg")
), new VaultSensClient.UploadOptions().folderId("folder-id"));

client.updateFile("file-id", Path.of("replacement.png"),
    new VaultSensClient.UploadOptions().name("replacement"));
client.deleteFile("file-id");
```

For single uploads, `filename` and `mimeType` override the multipart filename and content type. Otherwise the filename comes from the path and the MIME type from the operating system, falling back to `application/octet-stream`. Batch uploads accept 1–20 paths. Use `uploadFilesWithMetadata` when individual files need filename or MIME overrides. `folderId` applies to new uploads; updates keep the file in its existing folder.

### Large files

Files over 45 MB (`VaultSensClient.CHUNKED_UPLOAD_THRESHOLD`) are uploaded in parts automatically, so files
up to your plan's limit work (for example 200 MB on Business) without any change to your code. Memory use
stays at one 16 MB part at a time. Set `onProgress` to follow the upload:

```java
client.uploadFile(Path.of("launch.mp4"), new VaultSensClient.UploadOptions()
        .onProgress((uploaded, total) -> System.out.println(uploaded * 100 / total + "%")));
```

Each part is retried up to 3 times on network or server errors. If the upload fails, its parts are deleted
on the server. For custom flows the low-level calls are available: `startUpload(filename, size, mimeType, folderId, compression)`,
`uploadPart(uploadId, partNumber, bytes)`, `getUpload(uploadId)` (shows `receivedParts`),
`completeUpload(uploadId)` and `abortUpload(uploadId)`.

Very large files are joined and stored in the background: the API answers `202` to the complete call, and
`completeUpload` (and `uploadFile`/`uploadLargeFile`) wait for the file, checking every 3 seconds, so you still
get the file record back. Tune it with `completeUpload(uploadId, Duration pollInterval, Duration waitTimeout)`.

## Folders and metrics

```java
client.listFolders();
client.createFolder("Designs");
client.createFolder("Drafts", "parent-folder-id");
client.renameFolder("folder-id", "Archived");
client.deleteFolder("folder-id");
client.getMetrics();
```

## Image URLs

```java
import java.util.LinkedHashMap;

var transforms = new LinkedHashMap<String, Object>();
transforms.put("width", 400);
transforms.put("format", "webp");
transforms.put("quality", 80);
String url = client.buildFileUrl("file-id", transforms);
```

Supported keys: `width`, `height`, `format`, `quality`, and `fit`. This URL points to the public file endpoint and does not include API credentials.

## Errors

```java
import com.vaultsens.sdk.VaultSensException;

try {
    client.getFileMetadata("file-id");
} catch (VaultSensException e) {
    System.err.println(e.getStatus() + " " + e.getCode() + ": " + e.getMessage());
    // e.getData() contains the API error response, when available.
}
```

Error codes follow the other VaultSens SDKs, including `FILE_TOO_LARGE`, `STORAGE_LIMIT`, `MIME_TYPE_NOT_ALLOWED`, `UNAUTHORIZED`, `NOT_FOUND`, and `TIMEOUT`. Network failures have status `0` and code `UNKNOWN`.

## Build and test

```bash
mvn test
mvn package
```

The tests use a local HTTP server. No VaultSens account is needed.

## Publish to Maven Central

The Java SDK uses a tag-triggered [GitHub Actions release workflow](.github/workflows/publish.yml). Add these repository Actions secrets before the next release:

- `CENTRAL_TOKEN_USERNAME` and `CENTRAL_TOKEN_PASSWORD`: the Maven Central Portal user token pair.
- `GPG_PRIVATE_KEY`: the ASCII-armored export of the release signing key `AD9623D2D1946FB89E2D82B59FBCDE933CCAD8F6`.
- `GPG_PASSPHRASE`: the passphrase for that signing key.

Keep these values out of the repository and terminal history. The matching public key is available on supported keyservers. After changing the version in `pom.xml`, push the source change, create a `v<version>` tag on that commit, and push the tag. The workflow checks that the tag matches the POM, runs tests, signs the JAR, sources, Javadoc, and POM, and waits for publication. Maven Central versions cannot be replaced.

For a local release, use private `~/.m2/settings.xml` credentials and an unlocked signing key, then run:

```bash
mvn -P release -Dgpg.keyname=AD9623D2D1946FB89E2D82B59FBCDE933CCAD8F6 clean deploy
```

A local check without uploading or signing is:

```bash
mvn -P release -Dgpg.skip=true clean verify
```
# Private media

Uploads are public by default. Use `new UploadOptions().visibility("private")` when calling `uploadFile` or `uploadFiles`, or the six-argument `startUpload` overload. Use `setFileVisibility(fileId, "private")` for an existing file, then `createPlaybackGrant(fileId, 900)` on a trusted server for a temporary browser URL. For HLS, upload every asset privately, call `createMediaPackage(entrypoint, files)`, then `createMediaPackagePlaybackGrant(packageId, 900)`. `setMediaPackageVisibility` and `deleteMediaPackage` manage the package lifecycle. Keep API credentials on the server.
