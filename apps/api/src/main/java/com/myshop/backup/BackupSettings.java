package com.myshop.backup;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.myshop.constant.ErrorCode;
import com.myshop.exception.BusinessException;
import com.myshop.supplier.SupplierSecretCipher;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class BackupSettings {
    private final JdbcTemplate db;
    private final SupplierSecretCipher cipher;

    public record Status(boolean enabled, @JsonProperty("backup_password_configured") boolean passwordConfigured) {}

    public Status status() {
        return db.queryForObject("SELECT enabled, encrypted_password FROM backup_settings WHERE id = 1",
                (rs, row) -> new Status(rs.getBoolean(1), password(rs.getString(2)) != null));
    }

    @Transactional
    public Status setEnabled(boolean enabled) {
        db.update("UPDATE backup_settings SET enabled = ? WHERE id = 1", enabled);
        return status();
    }

    @Transactional
    public Status setPassword(String password) {
        // OpenSSL passphrase sources are single-line strings.
        if (password == null || password.isBlank() || password.length() < 8 || password.length() > 256
                || password.chars().anyMatch(Character::isISOControl)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "备份密码须为 8–256 个字符，且不能含控制字符");
        }
        db.update("UPDATE backup_settings SET encrypted_password = ? WHERE id = 1", cipher.encrypt(password));
        return status();
    }

    public String exportPassword() {
        return db.queryForObject("SELECT enabled, encrypted_password FROM backup_settings WHERE id = 1", (rs, row) -> {
            if (!rs.getBoolean(1)) throw new BusinessException(ErrorCode.FORBIDDEN, "备份总开关已关闭", HttpStatus.FORBIDDEN);
            String password = password(rs.getString(2));
            if (password == null) throw new BusinessException(ErrorCode.BAD_REQUEST, "请先配置备份加密密码", HttpStatus.CONFLICT);
            return password;
        });
    }
    private String password(String encrypted) {
        if (encrypted == null) return null;
        try { return cipher.decrypt(encrypted); }
        catch (com.myshop.supplier.SupplierException unavailable) { return null; }
    }
}
