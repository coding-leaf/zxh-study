package com.zxh.infrastructure.storage;

import com.zxh.domain.common.BizException;
import com.zxh.domain.common.ErrorCode;
import com.zxh.domain.material.StoredObject;
import com.zxh.domain.port.StoragePort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

@Component
public class LocalDiskStorageAdapter implements StoragePort {

    private static final Logger log = LoggerFactory.getLogger(LocalDiskStorageAdapter.class);
    private static final int BUFFER_SIZE = 8192;

    private final Path rootPath;

    public LocalDiskStorageAdapter(@Value("${zxh.storage.local-root-dir:./storage}") String localRootDir) {
        if (localRootDir == null || localRootDir.isBlank()) {
            throw new IllegalArgumentException("zxh.storage.local-root-dir must not be blank");
        }
        this.rootPath = Path.of(localRootDir).toAbsolutePath().normalize();
    }

    @Override
    public StoredObject storeStreamWithSha256(String objectKey, InputStream content, long maxAllowedBytes) {
        if (content == null) {
            throw new BizException(ErrorCode.BAD_REQUEST, "上传文件流不能为空", "content InputStream is null");
        }
        if (maxAllowedBytes <= 0) {
            throw new IllegalArgumentException("maxAllowedBytes must be positive");
        }

        Path targetPath = resolveSafePath(objectKey);
        try {
            Path parent = targetPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Failed to create storage directory for objectKey=" + objectKey,
                    ex
            );
        }

        MessageDigest digest = newSha256Digest();
        long totalBytes = 0;
        boolean exceeded = false;

        try (DigestInputStream digestStream = new DigestInputStream(content, digest);
             OutputStream out = Files.newOutputStream(targetPath)) {
            byte[] buffer = new byte[BUFFER_SIZE];
            int read;
            while ((read = digestStream.read(buffer)) != -1) {
                totalBytes += read;
                if (totalBytes > maxAllowedBytes) {
                    exceeded = true;
                    break;
                }
                out.write(buffer, 0, read);
            }
        } catch (IOException ex) {
            deleteQuietlyPath(targetPath, objectKey);
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Failed to persist object stream for objectKey=" + objectKey,
                    ex
            );
        }

        if (exceeded) {
            deleteQuietlyPath(targetPath, objectKey);
            throw new BizException(
                    ErrorCode.MATERIAL_TOO_LARGE,
                    ErrorCode.MATERIAL_TOO_LARGE.userMessage(),
                    "Uploaded stream exceeded maxAllowedBytes=" + maxAllowedBytes + " for objectKey=" + objectKey
            );
        }

        if (totalBytes <= 0) {
            deleteQuietlyPath(targetPath, objectKey);
            throw new BizException(
                    ErrorCode.BAD_REQUEST,
                    "上传文件不能为空",
                    "Uploaded stream contained 0 bytes for objectKey=" + objectKey
            );
        }

        String sha256Hex = HexFormat.of().formatHex(digest.digest());
        return new StoredObject(objectKey, sha256Hex, totalBytes);
    }

    @Override
    public InputStream openStream(String objectKey) {
        Path path = resolveSafePath(objectKey);
        if (!Files.isRegularFile(path)) {
            throw new BizException(
                    ErrorCode.NOT_FOUND,
                    "资料原文件不存在",
                    "Stored file not found on disk: objectKey=" + objectKey
            );
        }
        try {
            return Files.newInputStream(path);
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Failed to open stored file: objectKey=" + objectKey,
                    ex
            );
        }
    }

    @Override
    public boolean exists(String objectKey) {
        Path path = resolveSafePath(objectKey);
        return Files.isRegularFile(path);
    }

    @Override
    public void writeText(String objectKey, String textContent) {
        if (textContent == null) {
            throw new IllegalArgumentException("textContent must not be null");
        }
        Path targetPath = resolveSafePath(objectKey);
        Path tempPath = null;
        try {
            Path parent = targetPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            tempPath = parent.resolve(targetPath.getFileName() + "." + UUID.randomUUID() + ".tmp");
            Files.writeString(tempPath, textContent, StandardCharsets.UTF_8);
            try {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tempPath, targetPath, StandardCopyOption.REPLACE_EXISTING);
            }
            tempPath = null;
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Failed to write text sidecar for objectKey=" + objectKey,
                    ex
            );
        } finally {
            if (tempPath != null) {
                deleteQuietlyPath(tempPath, objectKey + ".tmp");
            }
        }
    }

    @Override
    public Optional<String> readText(String objectKey) {
        Path path = resolveSafePath(objectKey);
        if (!Files.isRegularFile(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException ex) {
            throw new BizException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    ErrorCode.SYS_INTERNAL_ERROR.userMessage(),
                    "Failed to read text sidecar for objectKey=" + objectKey,
                    ex
            );
        }
    }

    @Override
    public void deleteQuietly(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            return;
        }
        try {
            Path path = resolveSafePath(objectKey);
            deleteQuietlyPath(path, objectKey);
        } catch (RuntimeException ex) {
            log.warn("Ignored unsafe or invalid objectKey during deleteQuietly: {}", objectKey);
        }
    }

    Path resolveSafePath(String objectKey) {
        if (objectKey == null || objectKey.isBlank()) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法存储路径", "objectKey is blank");
        }
        String normalized = objectKey.trim().replace('\\', '/');
        if (normalized.startsWith("/")
                || normalized.contains("\0")
                || normalized.contains(":")
                || normalized.contains("..")) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法存储路径", "Unsafe objectKey rejected: " + objectKey);
        }
        Path resolved = rootPath.resolve(normalized).normalize();
        if (!resolved.startsWith(rootPath) || resolved.equals(rootPath)) {
            throw new BizException(ErrorCode.BAD_REQUEST, "非法存储路径", "Path traversal rejected: " + objectKey);
        }
        return resolved;
    }

    private static MessageDigest newSha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", ex);
        }
    }

    private static void deleteQuietlyPath(Path path, String objectKey) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            log.warn("Failed to delete storage file quietly: objectKey={}", objectKey, ex);
        }
    }
}
