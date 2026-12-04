package com.myshop.service;

import com.myshop.constant.ErrorCode;
import com.myshop.exception.BusinessException;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class PrivateImageValidation {
    private PrivateImageValidation() {}

    public record Image(String extension, String contentType, String originalFilename) {}

    public static Image validate(MultipartFile file, boolean allowSvg, String label) {
        if (file.isEmpty() || file.getSize() <= 0) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, label + "不能为空");
        }
        if (file.getSize() > AfterSaleAttachmentService.MAX_ATTACHMENT_SIZE) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, label + "不能超过 10MB");
        }
        String extension = extensionOf(file.getOriginalFilename(), label);
        String contentType = normalizedContentType(file);
        String expectedType = switch (extension) {
            case "jpg", "jpeg" -> "image/jpeg";
            case "png" -> "image/png";
            case "webp" -> "image/webp";
            case "gif" -> "image/gif";
            case "svg" -> allowSvg ? "image/svg+xml" : null;
            default -> null;
        };
        if (expectedType == null || !expectedType.equals(contentType)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    label + "仅支持 JPG、PNG、GIF、WebP" + (allowSvg ? "、SVG" : "")
                            + "，且扩展名与 MIME 必须匹配");
        }
        validateMagic(file, extension, label);
        return new Image(extension, contentType, safeOriginalFilename(file.getOriginalFilename(), extension, label));
    }

    private static void validateMagic(MultipartFile file, String extension, String label) {
        if (extension.equals("svg")) {
            try { if (PrivateSvgValidator.safe(file.getBytes())) return; }
            catch (IOException ignored) { }
            throw new BusinessException(ErrorCode.BAD_REQUEST,"SVG 凭证格式无效或含不安全内容");
        }
        try (InputStream input = file.getInputStream()) {
            byte[] header = input.readNBytes(12);
            if (!magicMatches(extension, header)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        label + "文件内容与声明格式不一致");
            }
        } catch (IOException exception) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, label + "读取失败");
        }
    }

    private static boolean magicMatches(String extension, byte[] header) {
        return switch (extension) {
            case "jpg", "jpeg" -> header.length >= 3
                    && (header[0] & 0xff) == 0xff
                    && (header[1] & 0xff) == 0xd8
                    && (header[2] & 0xff) == 0xff;
            case "png" -> header.length >= 8
                    && startsWith(header, new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47,
                    0x0d, 0x0a, 0x1a, 0x0a});
            case "webp" -> header.length >= 12
                    && startsWith(header, 0, "RIFF".getBytes(StandardCharsets.US_ASCII))
                    && startsWith(header, 8, "WEBP".getBytes(StandardCharsets.US_ASCII));
            case "gif" -> startsWith(header,"GIF87a".getBytes(StandardCharsets.US_ASCII))
                    || startsWith(header,"GIF89a".getBytes(StandardCharsets.US_ASCII));
            default -> false;
        };
    }

    private static boolean startsWith(byte[] value, byte[] prefix) {
        return startsWith(value, 0, prefix);
    }

    private static boolean startsWith(byte[] value, int offset, byte[] prefix) {
        if (value.length < offset + prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (value[offset + i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static String normalizedContentType(MultipartFile file) {
        return file.getContentType() == null
                ? ""
                : file.getContentType().trim().toLowerCase(Locale.ROOT);
    }

    private static String extensionOf(String originalFilename, String label) {
        String name = originalFilename == null ? "" : originalFilename.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        name = slash >= 0 ? name.substring(slash + 1) : name;
        int dot = name.lastIndexOf('.');
        if (dot < 1 || dot == name.length() - 1) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    label + "必须带有受支持的图片扩展名");
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private static String safeOriginalFilename(String originalFilename, String extension, String label) {
        String name = originalFilename == null ? label + "." + extension
                : originalFilename.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.strip().replaceAll("[\\p{Cntrl}]", "_");
        if (name.isBlank()) {
            name = label + "." + extension;
        }
        return name.length() > 255 ? name.substring(0, 255) : name;
    }
}
