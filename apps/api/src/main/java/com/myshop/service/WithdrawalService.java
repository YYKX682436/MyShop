package com.myshop.service;

import com.myshop.common.PageResult;
import com.myshop.constant.ErrorCode;
import com.myshop.constant.UserRole;
import com.myshop.context.RequestContext;
import com.myshop.context.SiteRequestContext;
import com.myshop.entity.User;
import com.myshop.exception.BusinessException;
import com.myshop.repository.SiteConfigRepository;
import com.myshop.repository.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class WithdrawalService {
    public enum Status { PENDING, COMPLETED, REJECTED, CANCELLED }

    public record View(UUID id, UUID userId, String username, BigDecimal amount, String payeeName,
                       Status status, String rejectReason, UUID withdrawTransactionId, UUID refundTransactionId,
                       UUID conversationId, LocalDateTime createdAt, LocalDateTime handledAt) {}

    public record QrDownload(Resource resource, String contentType, long size) {}

    private record Qr(String key, String contentType, long size, String filename) {}
    private record LockedRequest(BigDecimal amount, Status status) {}

    private static final String SELECT_VIEW = """
            SELECT w.id, w.user_id, u.username, w.amount, w.payee_name,
                   w.status, w.reject_reason, w.withdraw_transaction_id, w.refund_transaction_id,
                   event.conversation_id, w.created_at, w.handled_at
            FROM withdrawal_requests w
            JOIN users u ON u.id = w.user_id
            JOIN support_system_events event
              ON event.withdrawal_id = w.id AND event.event_type = 'WITHDRAWAL_SUBMITTED'
            """;
    private static final RowMapper<View> VIEW = (rs, row) -> new View(rs.getObject("id", UUID.class),
            rs.getObject("user_id", UUID.class), rs.getString("username"), rs.getBigDecimal("amount"),
            rs.getString("payee_name"), Status.valueOf(rs.getString("status")), rs.getString("reject_reason"),
            rs.getObject("withdraw_transaction_id", UUID.class), rs.getObject("refund_transaction_id", UUID.class),
            rs.getObject("conversation_id", UUID.class), rs.getObject("created_at", LocalDateTime.class),
            rs.getObject("handled_at", LocalDateTime.class));

    private final UserRepository users;
    private final SiteConfigRepository configs;
    private final BalanceTransactionService ledger;
    private final JdbcTemplate jdbc;
    private final PrivateUploadStorage storage;

    @Transactional
    public View submit(BigDecimal amount, String payeeName, MultipartFile file, UUID reuseId) {
        UUID userId = requireUserId();
        User user = lockUser(userId);
        if (user.getIsDeleted() != 0 || user.getRole() != UserRole.USER) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "当前账号无法提现", HttpStatus.FORBIDDEN);
        }
        var site = SiteRequestContext.getSite();
        if (!SubsiteAccess.permits(user) || (site != null && !site.isEnabled())) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "当前账号不属于该站点", HttpStatus.FORBIDDEN);
        }

        WithdrawalSettings settings = WithdrawalSettings.read(configs);
        if (!settings.enabled()) throw bad("余额提现暂未开放");
        if (amount == null || amount.scale() > 2 || amount.compareTo(settings.minAmount()) < 0
                || amount.compareTo(settings.maxAmount()) > 0) {
            throw bad("提现金额须在 " + settings.minAmount().toPlainString() + " 至 "
                    + settings.maxAmount().toPlainString() + " 元之间，最多保留两位小数");
        }
        BigDecimal requested = amount.setScale(2);
        String name = normalizedText(payeeName, 50, "收款人姓名");
        if (name == null) throw bad("请输入收款人姓名");
        if (Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM withdrawal_requests WHERE user_id=? AND status='PENDING')
                """, Boolean.class, userId))) {
            throw bad("已有一笔待打款的提现申请");
        }
        if (user.getBalance().compareTo(requested) < 0) {
            throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE, "可用余额不足");
        }

        if ((file == null) == (reuseId == null)) throw bad("请上传或沿用一张收款码");
        UUID id = UUID.randomUUID();
        Qr qr = file == null ? latestQr(userId, reuseId) : storeQr(id, file);
        BigDecimal before = user.getBalance();
        user.setBalance(before.subtract(requested));
        UUID debitId = ledger.recordWithdrawal(userId, requested, before, user.getBalance(), userId, false).getId();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                INSERT INTO withdrawal_requests(id, user_id, site_id, amount, payee_name,
                    qr_storage_key, qr_content_type, qr_file_size, qr_original_filename, withdraw_transaction_id,
                    created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, userId, user.getSubsiteId(), requested, name, qr.key(), qr.contentType(),
                qr.size(), qr.filename(), debitId, now, now);
        return view(id);
    }

    @Transactional(readOnly = true)
    public PageResult<View> listMine(int page, int size) {
        return list(Math.max(1, page), Math.clamp(size, 1, 100), "w.user_id=?", requireUserId());
    }

    @Transactional(readOnly = true)
    public PageResult<View> listAdmin(Status status, int page, int size) {
        requireAdmin();
        return list(Math.max(1, page), Math.clamp(size, 1, 100), "w.status=?", status.name());
    }

    @Transactional
    public View cancel(UUID id) {
        UUID ownerId = requireUserId();
        return resolve(id, ownerId, ownerId, Status.CANCELLED, null);
    }

    @Transactional
    public View complete(UUID id) {
        UUID adminId = requireAdmin();
        return resolve(id, adminId, ownerOf(id), Status.COMPLETED, null);
    }

    @Transactional
    public View reject(UUID id, String reason) {
        UUID adminId = requireAdmin();
        return resolve(id, adminId, ownerOf(id), Status.REJECTED, normalizedText(reason, 200, "驳回原因"));
    }

    @Transactional(readOnly = true)
    public QrDownload openQr(UUID id, boolean admin) {
        UUID viewer = admin ? requireAdmin() : requireUserId();
        String query = """
                SELECT qr_storage_key, qr_content_type, qr_file_size, qr_original_filename
                FROM withdrawal_requests WHERE id=?
                """;
        List<Qr> files = admin ? jdbc.query(query, (rs, n) -> qr(rs), id)
                : jdbc.query(query + " AND user_id=?", (rs, n) -> qr(rs), id, viewer);
        Qr file = files.stream().findFirst().orElseThrow(WithdrawalService::notFound);
        try {
            return new QrDownload(new FileSystemResource(storage.resolveForRead(file.key())),
                    file.contentType(), file.size());
        } catch (IllegalArgumentException exception) {
            throw notFound();
        }
    }

    private View resolve(UUID id, UUID actor, UUID ownerId, Status result, String reason) {
        // All writers lock the user before the request. The owner predicate also protects cancellation.
        User user = lockUser(ownerId);
        LockedRequest request = jdbc.query("""
                SELECT amount, status FROM withdrawal_requests WHERE id=? AND user_id=? FOR UPDATE
                """, (rs, n) -> new LockedRequest(rs.getBigDecimal("amount"), Status.valueOf(rs.getString("status"))),
                id, ownerId).stream().findFirst().orElseThrow(WithdrawalService::notFound);
        if (request.status() != Status.PENDING) throw bad("该提现申请已处理");

        UUID refundId = null;
        if (result == Status.REJECTED || result == Status.CANCELLED) {
            BigDecimal before = user.getBalance();
            user.setBalance(before.add(request.amount()));
            refundId = ledger.recordWithdrawal(ownerId, request.amount(), before, user.getBalance(), actor, true).getId();
        }
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
                UPDATE withdrawal_requests SET status=?, reject_reason=?, refund_transaction_id=?,
                    handled_by=?, handled_at=?, updated_at=?
                WHERE id=?
                """, result.name(), reason, refundId, actor, now, now, id);
        return view(id);
    }

    private User lockUser(UUID ownerId) {
        return users.findByIdForUpdate(ownerId).orElseThrow(WithdrawalService::notFound);
    }

    private UUID ownerOf(UUID id) {
        return jdbc.query("SELECT user_id FROM withdrawal_requests WHERE id=?",
                (rs, n) -> rs.getObject("user_id", UUID.class), id)
                .stream().findFirst().orElseThrow(WithdrawalService::notFound);
    }

    private Qr latestQr(UUID userId, UUID reuseId) {
        Qr latest = jdbc.query("""
                SELECT id, qr_storage_key, qr_content_type, qr_file_size, qr_original_filename
                FROM withdrawal_requests WHERE user_id=? ORDER BY created_at DESC, id DESC LIMIT 1
                """, (rs, n) -> {
                    if (!reuseId.equals(rs.getObject("id", UUID.class))) {
                        throw bad("上次收款信息已变化，请刷新或重新上传");
                    }
                    return qr(rs);
                }, userId).stream().findFirst().orElseThrow(() -> bad("请上传收款码"));
        try {
            storage.resolveForRead(latest.key());
            return latest;
        } catch (IllegalArgumentException exception) {
            throw bad("上次的收款码已不可用，请重新上传");
        }
    }

    private Qr storeQr(UUID id, MultipartFile file) {
        var image = PrivateImageValidation.validate(file, false, "收款码");
        String key = "withdrawals/" + id + "." + image.extension();
        storage.write(key, file);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                if (status == STATUS_ROLLED_BACK) storage.deleteManagedFile(key);
            }
        });
        return new Qr(key, image.contentType(), file.getSize(), image.originalFilename());
    }

    private static Qr qr(ResultSet rs) throws SQLException {
        return new Qr(rs.getString("qr_storage_key"), rs.getString("qr_content_type"),
                rs.getLong("qr_file_size"), rs.getString("qr_original_filename"));
    }

    private View view(UUID id) {
        return jdbc.queryForObject(SELECT_VIEW + " WHERE w.id=?", VIEW, id);
    }

    private PageResult<View> list(int page, int size, String predicate, Object value) {
        long total = jdbc.queryForObject("SELECT count(*) FROM withdrawal_requests w WHERE " + predicate,
                Long.class, value);
        List<View> items = jdbc.query(SELECT_VIEW + " WHERE " + predicate
                + " ORDER BY w.created_at DESC, w.id DESC LIMIT ? OFFSET ?", VIEW, value, size, (page - 1L) * size);
        return PageResult.of(items, page, size, total);
    }

    private static UUID requireUserId() {
        UUID id = RequestContext.getUserId();
        if (id == null) throw new BusinessException(ErrorCode.UNAUTHORIZED, "请先登录", HttpStatus.UNAUTHORIZED);
        return id;
    }

    private static UUID requireAdmin() {
        UUID id = requireUserId();
        String role = RequestContext.getRole();
        if (!UserRole.ADMIN.name().equals(role) && !UserRole.SUPER_ADMIN.name().equals(role)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "无权访问提现审核", HttpStatus.FORBIDDEN);
        }
        return id;
    }

    private static String normalizedText(String value, int maxLength, String label) {
        if (value == null || value.isBlank()) return null;
        String text = value.strip();
        if (text.codePointCount(0, text.length()) > maxLength || text.indexOf(0) >= 0) {
            throw bad(label + "格式无效或超过 " + maxLength + " 字");
        }
        return text;
    }

    private static BusinessException notFound() {
        return new BusinessException(ErrorCode.NOT_FOUND, "提现申请或收款码不存在", HttpStatus.NOT_FOUND);
    }

    private static BusinessException bad(String message) {
        return new BusinessException(ErrorCode.BAD_REQUEST, message);
    }
}
