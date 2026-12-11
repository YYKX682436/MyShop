package com.myshop.service.impl;

import com.myshop.constant.CardKeyStatus;
import com.myshop.constant.ErrorCode;
import com.myshop.constant.FulfillmentStatus;
import com.myshop.constant.OrderStatus;
import com.myshop.constant.OrderPaymentMethod;
import com.myshop.constant.OrderType;
import com.myshop.constant.PricingSource;
import com.myshop.constant.StockMode;
import com.myshop.constant.UserRole;
import com.myshop.context.SiteRequestContext;
import com.myshop.entity.*;
import com.myshop.exception.BusinessException;
import com.myshop.exception.OrderExpiredException;
import com.myshop.model.pricing.PriceResolution;
import com.myshop.repository.*;
import com.myshop.service.OrderService;
import com.myshop.service.OrderExpiryService;
import com.myshop.service.AutoFulfillmentService;
import com.myshop.service.BalanceOrderPaymentService;
import com.myshop.service.ManualStockService;
import com.myshop.service.PaymentService;
import com.myshop.service.ProductRules;
import com.myshop.service.PricingService;
import com.myshop.service.SubsitePricingService;
import com.myshop.service.SubsiteAccess;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import com.myshop.supplier.SupplierCheckout;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;

@Slf4j
@Service
public class OrderServiceImpl implements OrderService {
    @Autowired private com.myshop.service.PublicImageResolver publicImageResolver;

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final ProductRepository productRepository;
    private final ProductSpecRepository productSpecRepository;
    private final CardKeyRepository cardKeyRepository;
    private final SiteConfigRepository siteConfigRepository;
    private final PaymentChannelRepository paymentChannelRepository;
    private final OrderExpiryService orderExpiryService;
    private final PaymentService paymentService;
    private final BalanceOrderPaymentService balanceOrderPaymentService;
    private final ManualStockService manualStockService;
    private final UserRepository userRepository;
    private final UserLevelRepository userLevelRepository;
    private final AutoFulfillmentService autoFulfillmentService;
    private final PricingService pricingService;
    private SupplierCheckout supplierCheckout;
    private SubsitePricingService subsitePricingService;
    private SubsiteRepository subsiteRepository;
    @Autowired public void setSubsitePricingService(SubsitePricingService service) { this.subsitePricingService = service; }
    @Autowired public void setSubsiteRepository(SubsiteRepository repository) { this.subsiteRepository = repository; }
    private TransactionTemplate transactions;
    @Autowired public void setTransactionManager(PlatformTransactionManager manager) { transactions = new TransactionTemplate(manager); }

    @Autowired
    public void setSupplierCheckout(SupplierCheckout supplierCheckout) { this.supplierCheckout=supplierCheckout; }

    @Autowired
    public OrderServiceImpl(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
                             ProductRepository productRepository, ProductSpecRepository productSpecRepository,
                             CardKeyRepository cardKeyRepository, SiteConfigRepository siteConfigRepository,
                             PaymentChannelRepository paymentChannelRepository,
                             OrderExpiryService orderExpiryService, PaymentService paymentService,
                             BalanceOrderPaymentService balanceOrderPaymentService,
                             ManualStockService manualStockService,
                             UserRepository userRepository,
                             UserLevelRepository userLevelRepository,
                             AutoFulfillmentService autoFulfillmentService,
                             PricingService pricingService) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.productRepository = productRepository;
        this.productSpecRepository = productSpecRepository;
        this.cardKeyRepository = cardKeyRepository;
        this.siteConfigRepository = siteConfigRepository;
        this.paymentChannelRepository = paymentChannelRepository;
        this.orderExpiryService = orderExpiryService;
        this.paymentService = paymentService;
        this.balanceOrderPaymentService = balanceOrderPaymentService;
        this.manualStockService = manualStockService;
        this.userRepository = userRepository;
        this.userLevelRepository = userLevelRepository;
        this.autoFulfillmentService = autoFulfillmentService;
        this.pricingService = pricingService;
    }

    @Override
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public Map<String, Object> createDirectOrder(Map<String, Object> req, UUID userId, String clientIp, String sessionToken) {
        Map<String, Object> result;
        try {
            result = createOrderTransaction(req, userId, clientIp, sessionToken);
        } catch (DataIntegrityViolationException exception) {
            // A concurrent request may have committed the same idempotency key
            // while this transaction was inserting. Re-read only after rollback.
            String key = clean((String) req.get("idempotency_key"));
            if (key == null || orderRepository.findByIdempotencyKey(key).isEmpty()) throw exception;
            result = createOrderTransaction(req, userId, clientIp, sessionToken);
        }
        @SuppressWarnings("unchecked") Map<String, Object> payment = (Map<String, Object>) result.get("payment");
        Object paymentId = payment.get("payment_id");
        if (paymentId instanceof UUID id) {
            Map<String, Object> dispatched;
            try { dispatched = paymentService.dispatchPayment(id); }
            catch (RuntimeException exception) {
                // The order and intent already committed; keep them accessible
                // even if the subsequent claim or status read cannot commit.
                dispatched = new LinkedHashMap<>(payment);
                dispatched.put("creation_status", "UNKNOWN");
                dispatched.put("next_action", null);
                dispatched.put("can_retry", false);
            }
            result.put("payment", dispatched);
            @SuppressWarnings("unchecked") Map<String, Object> order = (Map<String, Object>) result.get("order");
            if (dispatched.get("order_status") != null) order.put("status", dispatched.get("order_status").toString());
        }
        return result;
    }

    private Map<String, Object> createOrderTransaction(Map<String, Object> req, UUID userId, String clientIp, String sessionToken) {
        java.util.concurrent.atomic.AtomicReference<OrderExpiredException> expired = new java.util.concurrent.atomic.AtomicReference<>();
        Map<String, Object> result = transactions.execute(status -> {
            try { return createDirectOrderLocked(req, userId, clientIp, sessionToken, null); }
            catch (OrderExpiredException exception) { expired.set(exception); return null; }
        });
        if (expired.get() != null) throw expired.get();
        return result;
    }

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public UUID createMerchantBalanceOrder(com.myshop.openapi.MerchantOrders.Purchase purchase, UUID userId, String clientIp) {
        if (userId == null || SiteRequestContext.getSite() != null)
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅支持主站普通用户");
        var catalogProduct = productRepository.findIdByBusinessNumber(purchase.productNo());
        if (catalogProduct.isEmpty() && purchase.specId() != null) {
            // Mixed upstream goods cannot share a single type and multiple, but one spec can.
            catalogProduct = productRepository.findIdBySpecBusinessNumber(purchase.productNo(), purchase.specId());
        }
        UUID productId = catalogProduct
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "商品不存在"));
        Map<String,Object> req = new LinkedHashMap<>();
        req.put("payment_method", "BALANCE");
        req.put("product_id", productId.toString());
        req.put("spec_id", purchase.specId() == null ? null : purchase.specId().toString());
        req.put("quantity", purchase.quantity());
        var result = createDirectOrderLocked(req, userId, clientIp, null, purchase);
        return (UUID) ((Map<?,?>) result.get("order")).get("id");
    }

    private Map<String, Object> createDirectOrderLocked(Map<String, Object> req, UUID userId, String clientIp,
            String sessionToken, com.myshop.openapi.MerchantOrders.Purchase purchase) {
        String device = (String) req.get("device");
        Object requestedPaymentMethod = req.get("payment_method");
        String guestSession = userId == null ? clean(sessionToken) : null;
        if (userId == null && guestSession == null) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "游客会话无效");
        }
        String idempotencyKey = clean((String) req.get("idempotency_key"));
        String idempotencyFingerprint = clean((String) req.get("idempotency_fingerprint"));
        if (idempotencyKey != null) {
            Optional<Order> existing = orderRepository.findByIdempotencyKeyForUpdate(idempotencyKey);
            if (existing.isPresent()) {
                Order existingOrder = existing.get();
                if (!Objects.equals(existingOrder.getSubsiteId(), SiteRequestContext.getSiteId()))
                    throw new BusinessException(ErrorCode.FORBIDDEN, "订单不属于当前站点");
                boolean sameOwner = sameIdempotencyOwner(existingOrder, userId, sessionToken);
                if (sameOwner) {
                    verifyIdempotencyFingerprint(existingOrder, idempotencyFingerprint);
                    // Existing-order mutations always lock order before user,
                    // matching refunds. Load it under the first lock so the
                    // persistence context cannot retain a stale payment state.
                    User replayUser = reloadAuthenticatedUser(userId,
                            isBalancePaymentRequested(requestedPaymentMethod) || SiteRequestContext.getSiteId() != null);
                    if (replayUser != null && !SubsiteAccess.permits(replayUser))
                        throw new BusinessException(ErrorCode.FORBIDDEN, "账号不属于当前站点");
                    return buildOrderResult(existingOrder, device, true);
                }
                throw new BusinessException(ErrorCode.FORBIDDEN, "幂等键不属于当前用户或会话");
            }
        }
        Subsite site = SiteRequestContext.getSite();
        if (site != null) {
            if (subsiteRepository == null || subsitePricingService == null) throw new IllegalStateException("分站服务不可用");
            site = subsiteRepository.findByIdForUpdate(site.getId())
                    .filter(Subsite::isEnabled)
                    .orElseThrow(() -> new BusinessException(ErrorCode.FORBIDDEN, "分站已停用，暂不能下单"));
        }
        UUID productId = UUID.fromString((String) req.get("product_id"));
        UUID specId = req.get("spec_id") != null ? UUID.fromString((String) req.get("spec_id")) : null;
        int quantity = ((Number) req.get("quantity")).intValue();

        int maxQuantityPerOrder = getConfigInt("max_purchase_per_user");
        if (quantity < 1 || quantity > maxQuantityPerOrder) {
            throw new BusinessException(ErrorCode.PURCHASE_LIMIT_EXCEEDED, "购买数量无效，允许范围 1~" + maxQuantityPerOrder,
                    Map.of("max", maxQuantityPerOrder));
        }

        // Guests can never be administrators, so preserve the existing payment
        // validation errors before looking up inventory. Authenticated users
        // must first be reloaded under the appropriate lock to recognize admin pickup.
        OrderPaymentMethod guestPaymentMethod = null;
        String guestPaymentChannel = null;
        if (userId == null) {
            guestPaymentMethod = parsePaymentMethod(requestedPaymentMethod);
            guestPaymentChannel = clean(asString(req.get("payment_channel_code")));
            validatePaymentRequest(req, guestPaymentMethod, guestPaymentChannel);
        }

        // The supplier claim path locks Product -> Order; refunds and delivery
        // lock Order -> User. Taking Product before User prevents the cycle
        // User -> Product -> Order -> User across independent orders.
        Product product = productRepository.findByIdForUpdate(productId)
                .filter(p -> p.getIsDeleted() == 0 && p.isEnabled())
                .orElseThrow(() -> new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "商品不存在或已下架"));
        if (site != null && subsitePricingService.isHidden(site.getId(), productId))
            throw new BusinessException(ErrorCode.PRODUCT_NOT_FOUND, "商品不存在或已下架");
        User currentUser = reloadAuthenticatedUser(userId, isBalancePaymentRequested(requestedPaymentMethod) || site != null);
        if (currentUser != null && !SubsiteAccess.permits(currentUser))
            throw new BusinessException(ErrorCode.FORBIDDEN, "账号不属于当前站点");
        if (purchase != null && currentUser.getRole() != UserRole.USER)
            throw new BusinessException(ErrorCode.FORBIDDEN, "仅支持主站普通用户");
        boolean adminPickup = isEnabledAdministrator(currentUser);

        OrderPaymentMethod paymentMethod = null;
        String paymentChannelCode = null;
        if (adminPickup) {
            // ADMIN_PICKUP is expressed only by order_type. Both payment
            // columns remain null regardless of client-supplied values.
        } else {
            paymentMethod = userId == null ? guestPaymentMethod : parsePaymentMethod(req.get("payment_method"));
            paymentChannelCode = userId == null ? guestPaymentChannel : clean(asString(req.get("payment_channel_code")));
            if (userId != null) validatePaymentRequest(req, paymentMethod, paymentChannelCode);
        }

        boolean supplierProduct=product.getStockMode() == StockMode.SUPPLIER;
        if (supplierProduct && (supplierCheckout==null || adminPickup)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "该货源商品暂未开放购买");
        }

        ProductSpec spec = resolveSellableSpec(product, specId);

        if (purchase != null) {
            var fields = new ArrayList<>(ProductRules.currentFields(product));
            if (supplierProduct) fields.addAll(supplierCheckout.fields(productId, specId));
            req.put("customer_inputs", purchase.customerInputs(fields));
        }

        List<com.myshop.model.CustomerInputValue> customerInputs = supplierProduct ? null
                : ProductRules.normalizeCustomerInputs(product, req);

        UserLevel userLevel = null;
        if (!adminPickup && currentUser != null && currentUser.getRole() == UserRole.USER) {
            userLevel = pricingService.requireActiveLevel(currentUser);
        }
        BigDecimal supplyPrice = null;
        PriceResolution price;
        if (site != null) {
            var subsitePrice = subsitePricingService.resolve(site, product, spec, userLevel, userId);
            supplyPrice = subsitePrice.supplyPrice();
            if (supplyPrice == null || supplyPrice.signum() < 0 || subsitePrice.unitPrice().compareTo(supplyPrice) < 0)
                throw new BusinessException(ErrorCode.BAD_REQUEST, "分站售价低于拿货价，请联系站长调整");
            price = new PriceResolution(subsitePrice.unitPrice(), subsitePrice.costPrice(), subsitePrice.retailPrice(),
                    subsitePrice.pricingSource(), false, subsitePrice.unitPrice(),
                    userLevel == null ? null : userLevel.getId(), userLevel == null ? null : userLevel.getName());
        } else {
            price = userLevel != null
                    ? pricingService.resolveForUser(product, spec, userLevel, currentUser.getId())
                    : pricingService.resolve(product, spec, userLevel);
        }
        BigDecimal unitPrice = price.price();
        boolean freeOrder = site != null && userId != null && price.pricingSource() == PricingSource.SUBSITE
                && supplyPrice != null && supplyPrice.signum() == 0 && unitPrice.signum() == 0
                && paymentMethod == OrderPaymentMethod.BALANCE && !supplierProduct;
        if (!adminPickup && purchase == null) {
            BigDecimal expectedUnitPrice = parseExpectedUnitPrice(req.get("expected_unit_price"), freeOrder);
            if (expectedUnitPrice == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "expected_unit_price 必填");
            }
            if (expectedUnitPrice.compareTo(unitPrice) != 0) {
                throw new BusinessException(ErrorCode.PRICE_CHANGED, "商品价格已变化，请刷新后重新确认",
                        Map.of("reason", "PRICE_CHANGED", "current_unit_price", unitPrice));
            }
        }

        StockMode stockMode = product.getStockMode();
        BigDecimal totalAmount = unitPrice.multiply(BigDecimal.valueOf(quantity));
        if (purchase != null && purchase.safePrice().signum() > 0 && totalAmount.compareTo(purchase.safePrice()) > 0)
            throw new BusinessException(ErrorCode.PRICE_CHANGED, "订单总金额超过 safePrice");
        if (totalAmount.signum() < 0 || (totalAmount.signum() == 0 && !freeOrder)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "订单金额异常，请联系客服");
        }
        SupplierCheckout.Prepared supplierPrepared=null;
        if (supplierProduct) {
            BigDecimal supplierRevenue = site == null ? totalAmount : supplyPrice.multiply(BigDecimal.valueOf(quantity));
            supplierPrepared=supplierCheckout.prepare(product,specId,quantity,supplierRevenue,req.get("customer_inputs"));
            customerInputs=supplierPrepared.inputs().values();
        } else {
            StockView stock = getStock(product, specId);
            if (!stock.unlimited() && stock.available() < quantity) {
                throw new BusinessException(ErrorCode.INSUFFICIENT_STOCK, "库存不足",
                        Map.of("available", stock.available()));
            }
        }
        reserveManualStock(product, specId, stockMode, quantity);
        int expireMinutes = getConfigInt("order_expire_minutes");

        Order order = new Order();
        order.setUserId(userId);
        if (site != null) {
            order.setSubsiteId(site.getId());
            order.setSubsiteOwnerIdSnapshot(site.getOwnerId());
            order.setSubsiteProfit(unitPrice.subtract(supplyPrice).multiply(BigDecimal.valueOf(quantity)));
        }
        order.setTotalAmount(totalAmount);
        order.setActualAmount(adminPickup ? BigDecimal.ZERO.setScale(2) : totalAmount);
        order.setOrderType(adminPickup ? OrderType.ADMIN_PICKUP : OrderType.NORMAL);
        order.setStatus(adminPickup ? OrderStatus.PAID : OrderStatus.PENDING);
        order.setPaymentMethod(paymentMethod);
        order.setPaymentChannelCode(paymentChannelCode);
        LocalDateTime now = LocalDateTime.now();
        order.setExpiresAt(adminPickup ? null : now.plusMinutes(expireMinutes));
        order.setPaidAt(adminPickup ? now : null);
        order.setIdempotencyKey(idempotencyKey);
        order.setIdempotencyFingerprint(idempotencyFingerprint);
        order.setClientIp(clientIp);
        order.setSessionToken(guestSession);
        setUserLevelSnapshot(order, userLevel, adminPickup);
        // Flush the INSERT now so Hibernate can read the database-generated
        // order_no before the response is assembled. PostgreSQL remains the
        // sole source of the business number; no entry point allocates one.
        orderRepository.saveAndFlush(order);

        String specName = null;
        if (spec != null) specName = spec.getName();

        OrderItem item = new OrderItem();
        item.setOrderId(order.getId());
        item.setProductId(productId);
        item.setProductNo(product.getProductNo());
        item.setSpecId(specId);
        item.setProductTitle(product.getTitle());
        item.setSpecName(specName);
        item.setQuantity(quantity);
        item.setUnitPrice(unitPrice);
        item.setSubsiteSupplyPriceSnapshot(supplyPrice);
        item.setCostPriceSnapshot(price.costPrice());
        item.setRetailPriceSnapshot(price.retailPrice());
        item.setPricingSource(price.pricingSource());
        item.setSubtotal(totalAmount);
        setItemSnapshot(item, product, customerInputs, quantity, stockMode);
        if (supplierProduct) {
            orderItemRepository.saveAndFlush(item);
            supplierCheckout.persist(item,supplierPrepared);
        } else orderItemRepository.save(item);

        if (!adminPickup && paymentMethod == OrderPaymentMethod.BALANCE) {
            balanceOrderPaymentService.pay(order, currentUser);
        }

        return buildOrderResult(order, device, false);
    }

    @Override
    @Scheduled(fixedRate = 60000)
    public void expireOrders() {
        // IDs avoid loading stale entities before the per-order lock. Each
        // order has its own short transaction and releases its locks promptly.
        for (UUID orderId : orderRepository.findExpiredOrderIds(LocalDateTime.now())) {
            try {
                orderExpiryService.expireById(orderId);
            } catch (RuntimeException exception) {
                // The failed order's transaction rolls back independently. A
                // damaged reservation must not block unrelated orders forever.
                log.error("Failed to expire order {}; continuing the expiry scan", orderId, exception);
            }
        }
    }

    @Override
    public void expireIfNeeded(Order order) {
        orderExpiryService.expireLockedOrder(order);
    }

    private void setUserLevelSnapshot(Order order, UserLevel level, boolean adminPickup) {
        if (adminPickup || level == null) {
            return;
        }
        order.setUserLevelIdSnapshot(level.getId());
        order.setUserLevelNameSnapshot(level.getName());
    }

    private Map<String, Object> buildOrderResult(Order order, String device, boolean replay) {
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        Map<String, Object> payment;
        if (isAdminPickup(order)) {
            payment = new LinkedHashMap<>();
            payment.put("order_id", order.getId());
            payment.put("order_no", order.getOrderNo());
            payment.put("order_type", OrderType.ADMIN_PICKUP);
            payment.put("admin_pickup", true);
            payment.put("paid", true);
            payment.put("expires_at", null);
            triggerAdminPickupAfterCommit(order);
        } else if (order.getPaymentMethod() == OrderPaymentMethod.BALANCE) {
            payment = balanceOrderPaymentService.buildPaymentResult(order);
        } else if (order.getStatus() == OrderStatus.PENDING) {
            payment = replay ? paymentService.inspectPayment(order.getId()) : null;
            if (payment == null) payment = paymentService.preparePayment(
                    order.getId(), order.getPaymentChannelCode(), order.getActualAmount(), device);
        } else {
            payment = new LinkedHashMap<>();
            payment.put("order_id", order.getId());
            payment.put("order_no", order.getOrderNo());
            payment.put("status", order.getStatus());
            payment.put("next_action", null);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        // BALANCE completion changes the managed order to PAID before the
        // response is built; serialize the order only after every payment
        // branch has reached its final synchronous state.
        result.put("order", toOrderDetail(order, items));
        result.put("payment", payment);
        return result;
    }

    private Map<String, Object> toOrderDetail(Order o, List<OrderItem> items) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", o.getId());
        map.put("order_no", o.getOrderNo());
        map.put("total_amount", o.getTotalAmount());
        map.put("actual_amount", o.getActualAmount());
        map.put("status", o.getStatus().name());
        map.put("order_type", o.getOrderType());
        map.put("payment_method", o.getPaymentMethod() == null ? null : o.getPaymentMethod().name());
        map.put("payment_channel_code", o.getPaymentChannelCode());
        map.put("created_at", o.getCreatedAt());
        map.put("expires_at", o.getExpiresAt());
        map.put("paid_at", o.getPaidAt());
        map.put("delivered_at", o.getDeliveredAt());
        map.put("refunded_at", o.getRefundedAt());
        map.put("items", items.stream().map(i -> {
            Map<String, Object> im = new LinkedHashMap<>();
            im.put("id", i.getId());
            im.put("product_id", i.getProductId());
            im.put("product_no", i.getProductNo());
            im.put("product_title", i.getProductTitle());
            im.put("product_cover_url", publicImageResolver == null ? i.getProductCoverUrl() : publicImageResolver.visible(i.getProductCoverUrl()));
            im.put("spec_name", i.getSpecName());
            im.put("quantity", i.getQuantity());
            im.put("unit_price", i.getUnitPrice());
            im.put("subtotal", i.getSubtotal());
            im.put("delivery_type", i.getDeliveryType());
            im.put("customer_inputs", i.getCustomerInputs() == null ? List.of() : i.getCustomerInputs());
            im.put("stock_mode", i.getStockMode());
            im.put("fulfillment_status", i.getFulfillmentStatus());
            im.put("delivered_at", i.getDeliveredAt());
            if (i.getFulfillmentStatus() == FulfillmentStatus.DELIVERED) {
                im.put("customer_delivery_content", i.getCustomerDeliveryContent());
            }
            return im;
        }).toList());
        return map;
    }

    /**
     * F18: 规格模式安全校验
     * - specEnabled=true 且有规格时，必须提供 spec_id（防止跨池分配卡密）
     * - specEnabled=false 时，不允许传 spec_id（防止绕过模式获取规格价格）
     */
    private ProductSpec resolveSellableSpec(Product product, UUID specId) {
        if (product.isSpecEnabled()) {
            if (specId == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "该商品需要选择规格");
            }
            return productSpecRepository.findById(specId)
                    .filter(spec -> product.getId().equals(spec.getProductId())
                            && spec.getIsDeleted() == 0 && spec.isVisible())
                    .orElseThrow(() -> new BusinessException(ErrorCode.SPEC_NOT_FOUND, "商品规格不存在、已隐藏或与商品不匹配"));
        } else {
            if (specId != null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "该商品不支持规格选择");
            }
            return null;
        }
    }

    private BigDecimal parseExpectedUnitPrice(Object raw, boolean allowZero) {
        if (raw == null) return null;
        String text = String.valueOf(raw).trim();
        if (text.isBlank()) return null;
        try {
            BigDecimal value = new BigDecimal(text);
            if (value.signum() < 0 || (value.signum() == 0 && !allowZero) || value.scale() > 2) throw new NumberFormatException();
            return value.setScale(2);
        } catch (NumberFormatException exception) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "expected_unit_price 无效");
        }
    }

    private OrderPaymentMethod parsePaymentMethod(Object raw) {
        String value = clean(asString(raw));
        if (value == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "支付方式不能为空");
        }
        try {
            return OrderPaymentMethod.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "支付方式只能是 BALANCE 或 ONLINE");
        }
    }

    /** Validates the normal-order method/channel protocol before reserving stock. */
    private void validatePaymentRequest(Map<String, Object> request,
                                        OrderPaymentMethod paymentMethod,
                                        String paymentChannelCode) {
        if (paymentMethod == OrderPaymentMethod.ONLINE) {
            if (paymentChannelCode == null) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        "在线支付必须提供 payment_channel_code");
            }
            paymentChannelRepository.findByChannelCodeAndIsDeleted(paymentChannelCode, 0)
                    .filter(PaymentChannel::isEnabled)
                    .orElseThrow(() -> new BusinessException(ErrorCode.CHANNEL_UNAVAILABLE, "支付渠道不可用"));
            return;
        }
        if (request.containsKey("payment_channel_code")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "余额支付不能提供 payment_channel_code");
        }
    }

    private boolean sameIdempotencyOwner(Order order, UUID userId, String sessionToken) {
        if (userId != null) return userId.equals(order.getUserId());
        String providedSession = clean(sessionToken);
        return order.getUserId() == null
                && providedSession != null
                && providedSession.equals(order.getSessionToken());
    }

    /**
     * Loads the authenticated shopper before any price or balance decision.
     * Balance orders and subsite orders lock this row so balance changes,
     * customer transfer and level changes serialize with the checkout.
     */
    private User reloadAuthenticatedUser(UUID userId, boolean lockForBalance) {
        if (userId == null) return null;
        if (userRepository == null) {
            throw new IllegalStateException("Authenticated order creation requires the user repository");
        }
        Optional<User> loadedUser = lockForBalance
                ? userRepository.findByIdForUpdate(userId)
                : userRepository.findById(userId);
        return loadedUser
                .filter(candidate -> candidate.getIsDeleted() == 0)
                .orElseThrow(() -> new BusinessException(ErrorCode.UNAUTHORIZED, "登录账号不存在或已被禁用"));
    }

    private boolean isBalancePaymentRequested(Object rawPaymentMethod) {
        return rawPaymentMethod != null
                && "BALANCE".equalsIgnoreCase(String.valueOf(rawPaymentMethod).trim());
    }

    private boolean isEnabledAdministrator(User user) {
        return user != null && user.getIsDeleted() == 0
                && (user.getRole() == com.myshop.constant.UserRole.ADMIN
                || user.getRole() == com.myshop.constant.UserRole.SUPER_ADMIN);
    }

    private boolean isAdminPickup(Order order) {
        return order.getOrderType() == OrderType.ADMIN_PICKUP;
    }

    private void triggerAdminPickupAfterCommit(Order order) {
        if (autoFulfillmentService == null) {
            throw new IllegalStateException("Administrator pickup fulfillment service is not configured");
        }
        Runnable trigger = () -> autoFulfillmentService.trigger(order.getId());
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    trigger.run();
                }
            });
        } else {
            trigger.run();
        }
    }

    private void verifyIdempotencyFingerprint(Order order, String fingerprint) {
        if (order.getIdempotencyFingerprint() != null
                && !Objects.equals(order.getIdempotencyFingerprint(), fingerprint)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "幂等键对应的订单内容已改变，请重新提交");
        }
    }

    private String clean(String value) {
        if (value == null) return null;
        String result = value.trim();
        return result.isEmpty() ? null : result;
    }

    private String asString(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private int getConfigInt(String key) {
        return siteConfigRepository.findByConfigKey(key)
                .map(config -> com.myshop.config.RiskConfigPolicy.runtimeInteger(key, config.getConfigValue()))
                .orElseGet(() -> com.myshop.config.RiskConfigPolicy.runtimeInteger(key, null));
    }

    private StockView getStock(Product product, UUID specId) {
        StockMode stockMode = product.getStockMode();
        if (stockMode == StockMode.UNLIMITED) return new StockView(Long.MAX_VALUE, true);
        if (stockMode == StockMode.MANUAL) {
            return new StockView(manualStockService.getAvailable(product.getId(), specId), false);
        }
        long available = specId != null
                ? cardKeyRepository.countByProductIdAndSpecIdAndStatus(product.getId(), specId, CardKeyStatus.AVAILABLE)
                : cardKeyRepository.countByProductIdAndSpecIdIsNullAndStatus(product.getId(), CardKeyStatus.AVAILABLE);
        return new StockView(available, false);
    }

    private void reserveManualStock(Product product, UUID specId, StockMode stockMode, int quantity) {
        if (stockMode == StockMode.MANUAL) {
            manualStockService.reserveOrThrow(product.getId(), specId, quantity);
        }
    }

    private void setItemSnapshot(OrderItem item, Product product,
                                 List<com.myshop.model.CustomerInputValue> customerInputs,
                                 int quantity, StockMode stockMode) {
        item.setDeliveryType(product.getDeliveryType());
        item.setProductCoverUrl(product.getCoverUrl());
        item.setCustomerInputs(customerInputs == null ? List.of() : List.copyOf(customerInputs));
        item.setStockMode(stockMode);
        item.setFulfillmentStatus(FulfillmentStatus.PENDING);
        item.setManualStockReserved(stockMode == StockMode.MANUAL ? quantity : 0);
    }

    private record StockView(long available, boolean unlimited) {
    }

}
