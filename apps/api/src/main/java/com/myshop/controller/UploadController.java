package com.myshop.controller;

import com.myshop.common.ApiResponse;
import com.myshop.service.ImageUploadService;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.Map;

@RestController
@RequestMapping("/upload")
public class UploadController {

    private final ImageUploadService imageUploadService;
    private final com.myshop.service.MediaAssetRegistry assets;

    public UploadController(ImageUploadService imageUploadService, com.myshop.service.MediaAssetRegistry assets) {
        this.imageUploadService = imageUploadService;
        this.assets = assets;
    }

    @PostMapping("/image")
    public ApiResponse<?> uploadImage(@RequestParam("file") MultipartFile file) {
        var result = imageUploadService.uploadAdminImage(file);
        var data = new java.util.LinkedHashMap<String, Object>();
        data.put("url", result.url()); data.put("original_size", result.originalSize());
        data.put("public_url", assets.publicUrl(result.assetId(), result.url()));
        data.put("stored_size", result.storedSize()); data.put("reason", result.reason());
        data.put("asset_id", result.assetId()); data.put("reused", result.reused());
        data.put("thumbnail_url", result.thumbnailUrl()); data.put("clear_url", result.clearUrl());
        return ApiResponse.success(data);
    }
}
