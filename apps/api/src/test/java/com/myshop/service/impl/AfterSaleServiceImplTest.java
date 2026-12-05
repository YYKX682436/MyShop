package com.myshop.service.impl;

import com.myshop.constant.AfterSaleRequestStatus;
import com.myshop.constant.AfterSaleMessageSenderType;
import com.myshop.constant.AfterSaleWaitingFor;
import com.myshop.constant.ErrorCode;
import com.myshop.constant.OrderStatus;
import com.myshop.constant.OrderType;
import com.myshop.constant.UserRole;
import com.myshop.context.RequestContext;
import com.myshop.entity.AfterSaleAttachment;
import com.myshop.entity.AfterSaleMessage;
import com.myshop.entity.AfterSaleRequest;
import com.myshop.entity.Order;
import com.myshop.entity.User;
import com.myshop.exception.BusinessException;
import com.myshop.model.response.AdminOrderRefundResponse;
import com.myshop.repository.AfterSaleAttachmentRepository;
import com.myshop.repository.AfterSaleMessageRepository;
import com.myshop.repository.AfterSaleRequestRepository;
import com.myshop.repository.OrderRepository;
import com.myshop.repository.UserRepository;
import com.myshop.service.OperationLogService;
import com.myshop.service.OrderRefundService;
import com.myshop.service.AfterSaleAttachmentService;
import com.myshop.service.PrivateUploadStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.web.multipart.MultipartFile;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AfterSaleServiceImplTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID ADMIN_ID = UUID.randomUUID();
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 13, 12, 30);

    @Mock private org.springframework.jdbc.core.JdbcTemplate jdbc;
    @Mock private OrderRepository orderRepository;
    @Mock private UserRepository userRepository;
    @Mock private AfterSaleRequestRepository requestRepository;
    @Mock private AfterSaleAttachmentRepository attachmentRepository;
    @Mock private PrivateUploadStorage privateUploadStorage;
    @Mock private AfterSaleMessageRepository messageRepository;
    private AfterSaleAttachmentService attachmentService;
    @Mock private OperationLogService operationLogService;
    @Mock private OrderRefundService orderRefundService;

    private AfterSaleServiceImpl service;

    @BeforeEach
    void setUp() {
        attachmentService = new AfterSaleAttachmentServiceImpl(attachmentRepository, privateUploadStorage);
        service = new AfterSaleServiceImpl(
                orderRepository, userRepository, requestRepository, attachmentRepository,
                messageRepository, attachmentService, operationLogService, orderRefundService,
                Clock.fixed(NOW.toInstant(ZoneOffset.UTC), ZoneOffset.UTC));
        service.setJdbcTemplate(jdbc);
        lenient().when(jdbc.queryForObject(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq(Integer.class), org.mockito.ArgumentMatchers.any(UUID.class))).thenReturn(1);
        RequestContext.set(new RequestContext.UserInfo(USER_ID, "buyer", "USER"));
        lenient().when(userRepository.findById(USER_ID))
                .thenReturn(Optional.of(user(USER_ID, UserRole.USER)));
    }

    @AfterEach
    void tearDown() {
        RequestContext.clear();
    }

    @Test
    void appliesWithoutAttachmentsAndMovesOnlyPaidOrDeliveredToAfterSale() {
        for (OrderStatus source : List.of(OrderStatus.PAID, OrderStatus.DELIVERED)) {
            UUID orderId = UUID.randomUUID();
            Order order = order(orderId, source);
            when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
            when(requestRepository.findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                    orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.empty());

            Map<String, Object> result = service.apply(orderId, USER_ID, "  商品存在质量问题  ", List.of());

            assertEquals(OrderStatus.AFTER_SALE, order.getStatus());
            assertEquals(OrderStatus.AFTER_SALE.name(), result.get("status"));
            Map<?, ?> requestView = (Map<?, ?>) result.get("after_sale");
            assertEquals(AfterSaleRequestStatus.PENDING.name(), requestView.get("status"));
            assertEquals(source.name(), requestView.get("source_order_status"));
            assertEquals("商品存在质量问题", requestView.get("reason"));
            assertEquals(List.of(), requestView.get("attachments"));
            verify(orderRepository).save(order);
        }
    }

    @Test
    void trimsReasonAndAcceptsFiveAndOneThousandCodePoints() {
        ArgumentCaptor<AfterSaleRequest> requestCaptor = ArgumentCaptor.forClass(AfterSaleRequest.class);
        for (String reason : List.of("  12345  ", "字".repeat(1000))) {
            UUID orderId = UUID.randomUUID();
            Order order = order(orderId, OrderStatus.PAID);
            when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
            when(requestRepository.findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                    orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.empty());

            service.apply(orderId, USER_ID, reason, null);
        }
        verify(requestRepository, times(2)).saveAndFlush(requestCaptor.capture());
        assertEquals("12345", requestCaptor.getAllValues().get(0).getReason());
        assertEquals("字".repeat(1000), requestCaptor.getAllValues().get(1).getReason());
    }

    @Test
    void rejectsBlankShortAndLongReasonsBeforeAnyMutation() {
        for (String reason : Arrays.asList(null, "", "    ", "1234", "字".repeat(1001))) {
            BusinessException exception = assertThrows(BusinessException.class,
                    () -> service.apply(UUID.randomUUID(), USER_ID, reason, List.of()));
            assertEquals(ErrorCode.BAD_REQUEST, exception.getCode());
        }
        verifyNoInteractions(orderRepository, requestRepository, attachmentRepository,
                privateUploadStorage, operationLogService);
    }

    @Test
    void requiresTheCurrentOrdinaryUserAndOwnRegisteredNormalOrder() {
        UUID orderId = UUID.randomUUID();
        Order otherOwner = order(orderId, OrderStatus.PAID);
        otherOwner.setUserId(UUID.randomUUID());
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(otherOwner));

        BusinessException otherOwnerException = assertThrows(BusinessException.class,
                () -> service.apply(orderId, USER_ID, "有效售后说明", List.of()));
        assertEquals(ErrorCode.FORBIDDEN, otherOwnerException.getCode());

        RequestContext.set(new RequestContext.UserInfo(USER_ID, "admin", "ADMIN"));
        BusinessException roleException = assertThrows(BusinessException.class,
                () -> service.apply(orderId, USER_ID, "有效售后说明", List.of()));
        assertEquals(ErrorCode.FORBIDDEN, roleException.getCode());

        RequestContext.set(new RequestContext.UserInfo(USER_ID, "buyer", "USER"));
        Order guest = order(UUID.randomUUID(), OrderStatus.PAID);
        guest.setUserId(null);
        when(orderRepository.findByIdForUpdate(guest.getId())).thenReturn(Optional.of(guest));
        BusinessException guestException = assertThrows(BusinessException.class,
                () -> service.apply(guest.getId(), USER_ID, "有效售后说明", List.of()));
        assertEquals(ErrorCode.FORBIDDEN, guestException.getCode());
    }

    @Test
    void rejectsEveryIllegalOrderStateAndDuplicatePendingRequest() {
        for (OrderStatus status : List.of(OrderStatus.PENDING, OrderStatus.EXPIRED,
                OrderStatus.REFUNDED, OrderStatus.AFTER_SALE)) {
            UUID orderId = UUID.randomUUID();
            when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order(orderId, status)));

            BusinessException exception = assertThrows(BusinessException.class,
                    () -> service.apply(orderId, USER_ID, "有效售后说明", List.of()));
            assertEquals(status == OrderStatus.REFUNDED
                    ? ErrorCode.ORDER_ALREADY_REFUNDED :
                    status == OrderStatus.EXPIRED ? ErrorCode.ORDER_EXPIRED : ErrorCode.BAD_REQUEST,
                    exception.getCode());
        }

        UUID duplicateOrderId = UUID.randomUUID();
        when(orderRepository.findByIdForUpdate(duplicateOrderId))
                .thenReturn(Optional.of(order(duplicateOrderId, OrderStatus.PAID)));
        AfterSaleRequest pending = request(duplicateOrderId, OrderStatus.PAID, AfterSaleRequestStatus.PENDING);
        when(requestRepository.findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                duplicateOrderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.of(pending));

        BusinessException duplicate = assertThrows(BusinessException.class,
                () -> service.apply(duplicateOrderId, USER_ID, "有效售后说明", List.of()));
        assertEquals(ErrorCode.BAD_REQUEST, duplicate.getCode());
        verify(requestRepository, never()).saveAndFlush(any(AfterSaleRequest.class));
        verify(orderRepository, never()).save(any(Order.class));
    }

    @Test
    void validatesAttachmentCountSizeExtensionMimeAndMagicBytes() {
        UUID orderId = UUID.randomUUID();
        List<MultipartFile> sixFiles = List.of(
                image("a.jpg", "image/jpeg", jpegBytes()), image("b.jpg", "image/jpeg", jpegBytes()),
                image("c.jpg", "image/jpeg", jpegBytes()), image("d.jpg", "image/jpeg", jpegBytes()),
                image("e.jpg", "image/jpeg", jpegBytes()), image("f.jpg", "image/jpeg", jpegBytes()));
        BusinessException tooMany = assertThrows(BusinessException.class,
                () -> service.apply(orderId, USER_ID, "有效售后说明", sixFiles));
        assertEquals(ErrorCode.BAD_REQUEST, tooMany.getCode());

        BusinessException tooLarge = assertThrows(BusinessException.class,
                () -> service.apply(orderId, USER_ID, "有效售后说明",
                        List.of(image("large.png", "image/png", new byte[10 * 1024 * 1024 + 1]))));
        assertEquals(ErrorCode.BAD_REQUEST, tooLarge.getCode());

        for (MultipartFile invalid : List.of(
                image("e.gif", "image/gif", pngBytes()),
                image("e.png", "image/jpeg", pngBytes()),
                image("e.png", "image/png", "not-a-png".getBytes()))) {
            BusinessException exception = assertThrows(BusinessException.class,
                    () -> service.apply(orderId, USER_ID, "有效售后说明", List.of(invalid)));
            assertEquals(ErrorCode.BAD_REQUEST, exception.getCode());
        }
        verifyNoInteractions(orderRepository, requestRepository, attachmentRepository, privateUploadStorage);
    }

    @Test
    void acceptsGifAndSafeSvgButRejectsScriptableSvg() {
        var gif=image("proof.gif","image/gif",new byte[]{0x47,0x49,0x46,0x38,0x39,0x61});
        var svg=image("proof.svg","image/svg+xml",("<svg xmlns=\"http://www.w3.org/2000/svg\"><rect width=\"1\" height=\"1\"/></svg>").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(2,attachmentService.validate(List.of(gif,svg)).size());
        for (String unsafe:List.of(
                "<svg xmlns=\"http://www.w3.org/2000/svg\" onload=\"alert(1)\"/>",
                "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>",
                "<!DOCTYPE svg [<!ENTITY x SYSTEM 'file:///etc/passwd'>]><svg xmlns=\"http://www.w3.org/2000/svg\">&x;</svg>")) {
            assertThrows(BusinessException.class,() -> attachmentService.validate(List.of(image("bad.svg","image/svg+xml",unsafe.getBytes(java.nio.charset.StandardCharsets.UTF_8)))));
        }
    }

    @Test
    void acceptsJpegPngAndWebpAndNeverReturnsStorageKeyToTheClient() {
        UUID orderId = UUID.randomUUID();
        Order order = order(orderId, OrderStatus.DELIVERED);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(requestRepository.findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.empty());

        Map<String, Object> result = service.apply(orderId, USER_ID, "交付内容与描述不符", List.of(
                image("proof.JPG", "image/jpeg", jpegBytes()),
                image("proof.png", "image/png", pngBytes()),
                image("proof.webp", "image/webp", webpBytes())));

        assertEquals(OrderStatus.AFTER_SALE, order.getStatus());
        Map<?, ?> requestView = (Map<?, ?>) result.get("after_sale");
        List<?> attachmentViews = (List<?>) requestView.get("attachments");
        assertEquals(3, attachmentViews.size());
        for (Object value : attachmentViews) {
            Map<?, ?> attachmentView = (Map<?, ?>) value;
            assertTrue(String.valueOf(attachmentView.get("url")).startsWith("/api/after-sale-attachments/"));
            assertFalse(attachmentView.containsKey("storage_key"));
        }
        verify(privateUploadStorage, org.mockito.Mockito.times(3))
                .write(any(String.class), any(MultipartFile.class));
        verify(attachmentRepository).saveAllAndFlush(anyList());
    }

    @Test
    void fileOrAttachmentDatabaseFailureCleansStoredFilesAndDoesNotSaveTheOrderState() {
        UUID orderId = UUID.randomUUID();
        Order order = order(orderId, OrderStatus.PAID);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(requestRepository.findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("database failure"))
                .when(attachmentRepository).saveAllAndFlush(anyList());

        assertThrows(IllegalStateException.class, () -> service.apply(orderId, USER_ID,
                "附件保存失败时保持一致", List.of(image("proof.png", "image/png", pngBytes()))));

        assertEquals(OrderStatus.PAID, order.getStatus());
        verify(privateUploadStorage).deleteManagedFile(any(String.class));
        verify(orderRepository, never()).save(order);
    }

    @Test
    void rejectionRestoresTheCapturedPaidOrDeliveredStateAndRequiresReply() {
        RequestContext.set(new RequestContext.UserInfo(ADMIN_ID, "admin", "ADMIN"));
        for (OrderStatus source : List.of(OrderStatus.PAID, OrderStatus.DELIVERED)) {
            UUID orderId = UUID.randomUUID();
            Order order = order(orderId, OrderStatus.AFTER_SALE);
            AfterSaleRequest request = request(orderId, source, AfterSaleRequestStatus.PENDING);
            when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
            when(requestRepository.findFirstByOrderIdAndStatusForUpdate(
                    orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.of(request));

            service.reject(orderId, "  请补充完整凭证  ");

            assertEquals(AfterSaleRequestStatus.REJECTED, request.getStatus());
            assertEquals("请补充完整凭证", request.getRejectionReason());
            assertEquals(ADMIN_ID, request.getHandledBy());
            assertEquals(NOW, request.getHandledAt());
            assertEquals(source, order.getStatus());
            verify(requestRepository).save(request);
            verify(orderRepository).save(order);
        }
    }

    @Test
    void rejectionReplyIsValidatedBeforeLockingAndApprovalUsesUnifiedRefundService() {
        UUID orderId = UUID.randomUUID();
        RequestContext.set(new RequestContext.UserInfo(ADMIN_ID, "admin", "ADMIN"));
        assertThrows(BusinessException.class, () -> service.reject(orderId, ""));
        assertThrows(BusinessException.class, () -> service.reject(orderId, "字".repeat(501)));
        verifyNoInteractions(orderRepository, requestRepository);

        AdminOrderRefundResponse response = new AdminOrderRefundResponse(
                orderId, 1000000001L, OrderStatus.REFUNDED, new BigDecimal("9.00"),
                NOW, "BALANCE", BigDecimal.ZERO, new BigDecimal("9.00"), 0);
        when(orderRefundService.approveAfterSale(orderId, true, false)).thenReturn(response);

        assertEquals(response, service.approve(orderId, true, false));
        verify(orderRefundService).approveAfterSale(orderId, true, false);
    }

    @Test
    void orderViewContainsHistoricalStatusAndPrivateAttachmentUrlsOnly() {
        UUID orderId = UUID.randomUUID();
        AfterSaleRequest rejected = request(orderId, OrderStatus.PAID, AfterSaleRequestStatus.REJECTED);
        rejected.setRejectionReason("不符合售后条件");
        rejected.setHandledBy(ADMIN_ID);
        rejected.setHandledAt(NOW.plusHours(1));
        AfterSaleRequest pending = request(orderId, OrderStatus.DELIVERED, AfterSaleRequestStatus.PENDING);
        AfterSaleAttachment attachment = new AfterSaleAttachment();
        attachment.setId(UUID.randomUUID());
        attachment.setRequestId(pending.getId());
        attachment.setStorageKey("after-sales/secret/physical.png");
        attachment.setOriginalFilename("凭证.png");
        attachment.setContentType("image/png");
        attachment.setFileSize(12);
        when(requestRepository.findByOrderIdOrderBySubmittedAtDesc(orderId))
                .thenReturn(List.of(pending, rejected));
        when(attachmentRepository.findByRequestIdInOrderByCreatedAtAsc(
                List.of(pending.getId(), rejected.getId()))).thenReturn(List.of(attachment));

        Map<String, Object> view = service.buildOrderView(orderId);
        assertEquals(2, ((List<?>) view.get("after_sale_history")).size());
        Map<?, ?> current = (Map<?, ?>) view.get("after_sale");
        Map<?, ?> currentAttachment = (Map<?, ?>) ((List<?>) current.get("attachments")).get(0);
        assertFalse(currentAttachment.containsKey("storage_key"));
        assertTrue(String.valueOf(currentAttachment.get("url")).contains(attachment.getId().toString()));
        Map<?, ?> old = (Map<?, ?>) ((List<?>) view.get("after_sale_history")).get(1);
        assertEquals("不符合售后条件", old.get("rejection_reason"));
    }

    @Test
    void customerAndAdministratorRepliesAppendImmutableTimelineEntriesAndFlipWaitingSide() {
        UUID orderId = UUID.randomUUID();
        Order order = order(orderId, OrderStatus.AFTER_SALE);
        AfterSaleRequest request = request(orderId, OrderStatus.PAID, AfterSaleRequestStatus.PENDING);
        request.setWaitingFor(AfterSaleWaitingFor.ADMIN);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(requestRepository.findFirstByOrderIdAndStatusForUpdate(
                orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.of(request));
        when(requestRepository.findByOrderIdOrderBySubmittedAtDesc(orderId)).thenReturn(List.of(request));
        when(attachmentRepository.findByRequestIdInOrderByCreatedAtAsc(List.of(request.getId())))
                .thenReturn(List.of());
        when(messageRepository.findByRequestIdInOrderByCreatedAtAscIdAsc(List.of(request.getId())))
                .thenReturn(List.of());

        Map<String, Object> customerResult = service.replyFromCustomerWithContext(orderId, request.getId(), 1, USER_ID, "  补充了新的证据  ", List.of(), UUID.randomUUID());

        assertNotNull(customerResult);
        assertEquals(AfterSaleWaitingFor.ADMIN, request.getWaitingFor());
        assertEquals(NOW, request.getLastActivityAt());
        ArgumentCaptor<AfterSaleMessage> messageCaptor = ArgumentCaptor.forClass(AfterSaleMessage.class);
        verify(messageRepository).saveAndFlush(messageCaptor.capture());
        AfterSaleMessage customerMessage = messageCaptor.getValue();
        assertEquals(request.getId(), customerMessage.getRequestId());
        assertEquals(AfterSaleMessageSenderType.CUSTOMER, customerMessage.getSenderType());
        assertEquals(USER_ID, customerMessage.getSenderUserId());
        assertEquals("补充了新的证据", customerMessage.getContent());
        assertEquals(NOW, customerMessage.getCreatedAt());

        RequestContext.set(new RequestContext.UserInfo(ADMIN_ID, "admin", "ADMIN"));
        request.setWaitingFor(AfterSaleWaitingFor.CUSTOMER);
        service.replyFromAdminWithContext(orderId, request.getId(), 1, "  商家已收到  ", List.of(), UUID.randomUUID());

        assertEquals(AfterSaleWaitingFor.CUSTOMER, request.getWaitingFor());
        verify(messageRepository, times(2)).saveAndFlush(any(AfterSaleMessage.class));
        ArgumentCaptor<String> audit = ArgumentCaptor.forClass(String.class);
        verify(operationLogService, times(2)).logCurrentRequest(
                eq("order.after_sale.message"), eq("ORDER"), eq(orderId.toString()), audit.capture());
        assertTrue(audit.getAllValues().stream().allMatch(detail ->
                detail.contains("售后申请ID=" + request.getId()) && detail.contains("消息ID=")));
        assertTrue(audit.getAllValues().stream().noneMatch(detail ->
                detail.contains("新的证据") || detail.contains("商家已收到")
                        || detail.contains("after-sales/")));

        var locks = inOrder(orderRepository, requestRepository);
        locks.verify(orderRepository).findByIdForUpdate(orderId);
        locks.verify(requestRepository).findFirstByOrderIdAndStatusForUpdate(
                orderId, AfterSaleRequestStatus.PENDING);
        locks.verify(orderRepository).findByIdForUpdate(orderId);
        locks.verify(requestRepository).findFirstByOrderIdAndStatusForUpdate(
                orderId, AfterSaleRequestStatus.PENDING);
    }

    @Test
    void messageAttachmentsBindToTheKnownMessageIdAndTerminalRequestsRejectReplies() {
        UUID orderId = UUID.randomUUID();
        Order order = order(orderId, OrderStatus.AFTER_SALE);
        AfterSaleRequest request = request(orderId, OrderStatus.DELIVERED, AfterSaleRequestStatus.PENDING);
        when(orderRepository.findByIdForUpdate(orderId)).thenReturn(Optional.of(order));
        when(requestRepository.findFirstByOrderIdAndStatusForUpdate(
                orderId, AfterSaleRequestStatus.PENDING)).thenReturn(Optional.of(request));
        when(requestRepository.findByOrderIdOrderBySubmittedAtDesc(orderId)).thenReturn(List.of(request));
        when(attachmentRepository.findByRequestIdInOrderByCreatedAtAsc(List.of(request.getId())))
                .thenReturn(List.of());
        when(messageRepository.findByRequestIdInOrderByCreatedAtAscIdAsc(List.of(request.getId())))
                .thenReturn(List.of());

        service.replyFromCustomerWithContext(orderId, request.getId(), 1, USER_ID, "补充凭证", List.of(
                image("reply.png", "image/png", pngBytes())), UUID.randomUUID());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<AfterSaleAttachment>> attachments = ArgumentCaptor.forClass(List.class);
        verify(attachmentRepository).saveAllAndFlush(attachments.capture());
        assertEquals(1, attachments.getValue().size());
        AfterSaleAttachment attachment = attachments.getValue().get(0);
        assertEquals(request.getId(), attachment.getRequestId());
        assertNotNull(attachment.getMessageId());
        assertFalse(attachment.getStorageKey().contains("secret"));
        verify(privateUploadStorage).write(eq(attachment.getStorageKey()), any(MultipartFile.class));

        request.setStatus(AfterSaleRequestStatus.REJECTED);
        request.setWaitingFor(null);
        order.setStatus(OrderStatus.PAID);
        BusinessException exception = assertThrows(BusinessException.class,
                () -> service.replyFromCustomerWithContext(orderId, request.getId(), 1, USER_ID, "不应写入", List.of(), UUID.randomUUID()));
        assertEquals(ErrorCode.BAD_REQUEST, exception.getCode());
        verify(messageRepository, times(1)).saveAndFlush(any(AfterSaleMessage.class));
        assertNull(request.getWaitingFor());
    }

    @Test
    void buildsAllPendingOrderSummariesThroughOneRepositoryQuery() {
        UUID firstOrderId = UUID.randomUUID();
        UUID secondOrderId = UUID.randomUUID();
        AfterSaleRequest first = request(firstOrderId, OrderStatus.PAID,
                AfterSaleRequestStatus.PENDING);
        AfterSaleRequest second = request(secondOrderId, OrderStatus.DELIVERED,
                AfterSaleRequestStatus.PENDING);
        when(requestRepository.findByOrderIdInAndStatusOrderByLastActivityAtDescIdDesc(
                List.of(firstOrderId, secondOrderId), AfterSaleRequestStatus.PENDING))
                .thenReturn(List.of(second, first));

        Map<UUID, Map<String, Object>> summaries = service.buildOrderSummaries(
                List.of(firstOrderId, secondOrderId, firstOrderId));

        assertEquals(List.of(secondOrderId, firstOrderId), List.copyOf(summaries.keySet()));
        assertEquals(second.getId(), summaries.get(secondOrderId).get("id"));
        assertEquals(AfterSaleRequestStatus.PENDING.name(), summaries.get(firstOrderId).get("status"));
        verify(requestRepository).findByOrderIdInAndStatusOrderByLastActivityAtDescIdDesc(
                List.of(firstOrderId, secondOrderId), AfterSaleRequestStatus.PENDING);
        verify(requestRepository, never()).findFirstByOrderIdAndStatusOrderBySubmittedAtDesc(
                any(UUID.class), eq(AfterSaleRequestStatus.PENDING));
    }

    @Test
    void attentionCountUsesOnlyPendingRequestsWaitingForAdministrator() {
        when(requestRepository.countByStatusAndWaitingFor(
                AfterSaleRequestStatus.PENDING, AfterSaleWaitingFor.ADMIN)).thenReturn(3L);

        assertEquals(3L, service.countNeedsAdminAttention());
        verify(requestRepository).countByStatusAndWaitingFor(
                AfterSaleRequestStatus.PENDING, AfterSaleWaitingFor.ADMIN);
    }

    private Order order(UUID id, OrderStatus status) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo(1000000001L);
        order.setUserId(USER_ID);
        order.setOrderType(OrderType.NORMAL);
        order.setStatus(status);
        order.setActualAmount(new BigDecimal("9.00"));
        order.setTotalAmount(new BigDecimal("9.00"));
        return order;
    }

    private User user(UUID id, UserRole role) {
        User user = new User();
        user.setId(id);
        user.setUsername("buyer");
        user.setRole(role);
        return user;
    }

    private AfterSaleRequest request(UUID orderId, OrderStatus source, AfterSaleRequestStatus status) {
        AfterSaleRequest request = new AfterSaleRequest();
        request.setId(UUID.randomUUID());
        request.setOrderId(orderId);
        request.setUserId(USER_ID);
        request.setSourceOrderStatus(source);
        request.setStatus(status);
        request.setReason("有效售后说明");
        request.setSubmittedAt(NOW.minusMinutes(5));
        request.setLastActivityAt(NOW.minusMinutes(5));
        request.setWaitingFor(status == AfterSaleRequestStatus.PENDING
                ? com.myshop.constant.AfterSaleWaitingFor.ADMIN : null);
        return request;
    }

    private MockMultipartFile image(String filename, String contentType, byte[] bytes) {
        return new MockMultipartFile("attachments", filename, contentType, bytes);
    }

    private byte[] jpegBytes() {
        return new byte[]{(byte) 0xff, (byte) 0xd8, (byte) 0xff, 0x00};
    }

    private byte[] pngBytes() {
        return new byte[]{(byte) 0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0x00};
    }

    private byte[] webpBytes() {
        return new byte[]{0x52, 0x49, 0x46, 0x46, 0x00, 0x00, 0x00, 0x00,
                0x57, 0x45, 0x42, 0x50};
    }
}
