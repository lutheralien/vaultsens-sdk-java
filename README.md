# VaultSens Java SDK

Java 17+ client for VaultSens. It supports API key authentication, file uploads, folder management, metrics, and image transform URLs.

## Install

Version `0.1.0` is available from Maven Central. Add it to a Maven project:

```xml
<dependency>
  <groupId>io.github.lutheralien</groupId>
  <artifactId>vaultsens-sdk</artifactId>
  <version>0.1.0</version>
</dependency>
```

For Gradle:

```gradle
implementation 'io.github.lutheralien:vaultsens-sdk:0.1.0'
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

## Folders and metrics

```java
client.listFolders();
client.createFolder("Designs");
client.createFolder("Drafts", "parent-folder-id");
client.renameFolder("folder-id", "Archived");
client.deleteFolder("folder-id");
client.getMetrics();
```

## Imports (migrate from S3 or Cloudinary)

Copy existing files into VaultSens from any S3-compatible bucket (AWS S3, Cloudflare R2, Backblaze B2,
Supabase Storage, MinIO) or from Cloudinary. VaultSens copies the files in the background.

- The source credentials are tested before the import starts, so a wrong key or bucket fails immediately.
- Files go through the same type checks and plan limits as uploads. Originals are kept (`compression: none`).
- The folder structure is recreated. Re-running an import skips files that were already imported and are unchanged.
- Credentials are encrypted at rest and deleted when the import finishes, fails or is cancelled.
- If a plan limit is reached the import is `paused` (see `reason`); resume it after upgrading.
- Use a read-only key for the source. Only one import per workspace can be active (`CONFLICT` otherwise).
- Requires the `imports.manage` workspace permission (API keys have it).

```java
import java.time.Duration;
import java.util.Map;

var job = client.createImport(
        Map.of("type", "s3", "bucket", "my-uploads", "region", "eu-west-1", "prefix", "images/"),
        Map.of("accessKeyId", System.getenv("AWS_ACCESS_KEY_ID"), "secretAccessKey", System.getenv("AWS_SECRET_ACCESS_KEY")))
    .path("data");
String importId = job.path("id").asText();

var done = client.waitForImport(importId, Duration.ofSeconds(2), null, j ->
        System.out.println(j.path("counters").path("imported").asInt() + "/" + j.path("counters").path("discovered").asInt() + " imported"));
if (done.path("status").asText().equals("paused")) {
    // e.g. reason.code == STORAGE_LIMIT; upgrade, then client.resumeImport(importId);
}

var failed = client.listImportItems(importId, "failed", null, null).path("data").path("items");

// Old URL -> new URL, to update the URLs stored in your database
for (var row : client.getImportMapping(importId).path("data")) {
    for (var oldUrl : row.path("oldUrls")) {
        // UPDATE products SET image_url = row.newUrl WHERE image_url = oldUrl
    }
}

// Cloudinary
client.createImport(Map.of("type", "cloudinary", "cloudName", "my-cloud"), Map.of("apiKey", "...", "apiSecret", "..."));
```

Other sources use `endpoint`:
Cloudflare R2 `https://<account-id>.r2.cloudflarestorage.com` (region `auto`),
Backblaze B2 `https://s3.<region>.backblazeb2.com`,
Supabase Storage `https://<project-ref>.supabase.co/storage/v1/s3`.
If your app served the files from a CDN or custom domain, add `publicBaseUrl` so those URLs are in the mapping too.

Methods: `createImport`, `getImport`, `listImports`, `waitForImport(id[, interval, timeout, onProgress])`,
`cancelImport`, `resumeImport`, `listImportItems(id, status, page, limit)`, `getImportMapping`, `getImportMappingCsv`.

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

Error codes follow the other VaultSens SDKs, including `FILE_TOO_LARGE`, `STORAGE_LIMIT`, `MIME_TYPE_NOT_ALLOWED`, `UNAUTHORIZED`, `NOT_FOUND`, `CONFLICT` (e.g. another import is already in progress), and `TIMEOUT`. Network failures have status `0` and code `UNKNOWN`.

## Build and test

```bash
mvn test
mvn package
```

The tests use a local HTTP server. No VaultSens account is needed.

## Publish to Maven Central

Version `0.1.0` was published under the verified `io.github.lutheralien` namespace. Future versions require a PGP signing key. You can upload a signed bundle in the Central Portal without a Portal token.

For future command-line releases, generate a Portal user token and configure it in your private `~/.m2/settings.xml` file (never commit it):

```xml
<settings>
  <servers>
    <server>
      <id>central</id>
      <username>PORTAL_TOKEN_USERNAME</username>
      <password>PORTAL_TOKEN_PASSWORD</password>
    </server>
  </servers>
</settings>
```

Import or create a GPG signing key, publish its public key to a key server, and make it available to `gpg`. Then run:

```bash
mvn -P release clean deploy
```

The `release` profile creates source and Javadoc JARs, signs the artifacts, uploads through Sonatype's Central Publishing plugin, and waits for publication. Bump the version before each release; Maven Central releases cannot be replaced. A local check without uploading or signing is:

```bash
mvn -P release -Dgpg.skip=true clean verify
```
