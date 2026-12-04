package com.myshop.service.impl;

import com.myshop.constant.ErrorCode;
import com.myshop.entity.AfterSaleAttachment;
import com.myshop.exception.BusinessException;
import com.myshop.repository.AfterSaleAttachmentRepository;
import com.myshop.service.AfterSaleAttachmentService;
import com.myshop.service.PrivateImageValidation;
import com.myshop.service.PrivateUploadStorage;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Service
public class AfterSaleAttachmentServiceImpl implements AfterSaleAttachmentService {

    private final AfterSaleAttachmentRepository attachmentRepository;
    private final PrivateUploadStorage privateUploadStorage;

    public AfterSaleAttachmentServiceImpl(AfterSaleAttachmentRepository attachmentRepository,
                                          PrivateUploadStorage privateUploadStorage) {
        this.attachmentRepository = attachmentRepository;
        this.privateUploadStorage = privateUploadStorage;
    }

    @Override
    public List<ValidatedAttachment> validate(List<MultipartFile> files) {
        if (files == null) {
            return List.of();
        }
        List<ValidatedAttachment> validated = new ArrayList<>(files.size());
        for (MultipartFile file : files) {
            if (file == null) {
                continue;
            }
            if (validated.size() >= MAX_ATTACHMENTS) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "最多上传 5 张售后凭证");
            }
            var image = PrivateImageValidation.validate(file, true, "售后凭证");
            validated.add(new ValidatedAttachment(file, image.extension(), image.contentType(), image.originalFilename()));
        }
        return List.copyOf(validated);
    }

    @Override
    public StoredAttachments store(UUID requestId, UUID messageId,
                                   List<ValidatedAttachment> files) {
        if (requestId == null) {
            throw new IllegalArgumentException("after-sale request id is required");
        }
        if (files == null || files.isEmpty()) {
            return new StoredAttachments(List.of(), List.of());
        }
        List<AfterSaleAttachment> saved = new ArrayList<>(files.size());
        List<String> storageKeys = new ArrayList<>(files.size());
        try {
            for (ValidatedAttachment validated : files) {
                String storageKey = "after-sales/" + requestId + "/"
                        + UUID.randomUUID() + "." + validated.extension();
                privateUploadStorage.write(storageKey, validated.file());
                storageKeys.add(storageKey);

                AfterSaleAttachment attachment = new AfterSaleAttachment();
                attachment.setId(UUID.randomUUID());
                attachment.setRequestId(requestId);
                attachment.setMessageId(messageId);
                attachment.setStorageKey(storageKey);
                attachment.setOriginalFilename(validated.originalFilename());
                attachment.setContentType(validated.contentType());
                attachment.setFileSize(validated.file().getSize());
                saved.add(attachment);
            }
            attachmentRepository.saveAllAndFlush(saved);
            return new StoredAttachments(List.copyOf(saved), List.copyOf(storageKeys));
        } catch (RuntimeException exception) {
            cleanup(storageKeys);
            throw exception;
        }
    }

    @Override
    public void cleanup(Collection<String> storageKeys) {
        if (storageKeys == null) {
            return;
        }
        for (String storageKey : storageKeys) {
            privateUploadStorage.deleteManagedFile(storageKey);
        }
    }
}
