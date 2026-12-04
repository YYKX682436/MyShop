package com.myshop.service;

import com.myshop.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class PrivateImageValidationTest {
    private static final byte[] PNG = {(byte) 0x89, 'P', 'N', 'G', 13, 10, 26, 10};

    @Test void validatesRasterExtensionsMimeAndMagicBytes() {
        assertImage("../sample.JPG", "image/jpeg", new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff},
                "jpg", "sample.JPG");
        assertImage("sample.png", "image/png", PNG, "png", "sample.png");
        assertImage("sample.webp", "image/webp", "RIFF1234WEBP".getBytes(StandardCharsets.US_ASCII),
                "webp", "sample.webp");
        assertImage("sample.gif", "image/gif", "GIF89a".getBytes(StandardCharsets.US_ASCII),
                "gif", "sample.gif");

        invalid("sample.jpg", "image/png", PNG);
        invalid("sample.jpg", "image/jpeg", PNG);
        invalid("sample.svg", "image/svg+xml", "<svg/>".getBytes(StandardCharsets.UTF_8));
        invalid("sample.png", "image/png", new byte[0]);
    }

    @Test void acceptsExactlyTenMegabytesAndRejectsOneByteMore() {
        byte[] data = new byte[(int) AfterSaleAttachmentService.MAX_ATTACHMENT_SIZE + 1];
        System.arraycopy(PNG, 0, data, 0, PNG.length);
        assertImage("sample.png", "image/png", java.util.Arrays.copyOf(data, data.length - 1), "png", "sample.png");
        invalid("sample.png", "image/png", data);
    }

    private static void assertImage(String filename, String mime, byte[] content, String extension, String name) {
        var image = PrivateImageValidation.validate(new MockMultipartFile("qr", filename, mime, content), false, "收款码");
        assertEquals(new PrivateImageValidation.Image(extension, mime, name), image);
    }

    private static void invalid(String filename, String mime, byte[] content) {
        assertThrows(BusinessException.class, () ->
                PrivateImageValidation.validate(new MockMultipartFile("qr", filename, mime, content), false, "收款码"));
    }
}
