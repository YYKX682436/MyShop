package com.myshop.openapi.kayixin;

import static com.myshop.openapi.MerchantCredentials.bad;

import com.myshop.config.RiskConfigPolicy;
import com.myshop.entity.ProductCategory;
import com.myshop.entity.SupplierProductMapping;
import com.myshop.model.CustomerInputField;
import com.myshop.model.response.PublicProductResponse;
import com.myshop.model.response.PublicProductSpecResponse;
import com.myshop.openapi.MerchantOrders;
import com.myshop.repository.ProductCategoryRepository;
import com.myshop.repository.SiteConfigRepository;
import com.myshop.repository.SupplierProductMappingRepository;
import com.myshop.service.PublicProductService;

import lombok.RequiredArgsConstructor;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(
        readOnly = true,
        isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
public class KayixinCatalog {
    private final JdbcTemplate jdbc;
    private final PublicProductService products;
    private final ProductCategoryRepository categories;
    private final SiteConfigRepository config;
    private final SupplierProductMappingRepository mappings;

    @Value("${app.public-site-url:http://localhost:3000}")
    private URI origin;

    public record Directory(
            long id, String name, String img, List<Directory> children, List<Object> brands) {}

    public record Listing(long id, String name, String imageUrl, long categoryId, String categoryName) {}

    public record CatalogDetail(
            Map<String, Object> fields, long categoryId, String categoryName,
            BigDecimal buyerPrice, long buyerStock) {}

    public List<Directory> directories() {
        var rows = categories.findByIsDeletedOrderBySortOrderAscIdAsc(0);
        Map<UUID, List<Directory>> children = new HashMap<>();
        for (var row : rows)
            if (row.getParentId() != null)
                children.computeIfAbsent(row.getParentId(), ignored -> new ArrayList<>())
                        .add(directory(row, List.of()));
        return rows.stream()
                .filter(c -> c.getParentId() == null)
                .map(c -> directory(c, children.getOrDefault(c.getId(), List.of())))
                .toList();
    }

    private Directory directory(ProductCategory c, List<Directory> children) {
        return new Directory(c.getCategoryNo(), c.getName(), "", children, List.of());
    }

    private record Goods(
            UUID id, long number, int type, int multiple, long dir, Long parent, UUID specId) {}

    private static final String STANDARD_GOODS =
            """
            SELECT id,product_no,goods_type,multiple,category_no,parent_no,title,spec_enabled,
                   sort_weight,NULL::uuid AS spec_id,NULL::text AS spec_name,
                   product_no AS parent_product_no,0 AS spec_sort_order
            FROM open_api_catalog_goods
            """;
    private static final String VARIANT_GOODS =
            """
            SELECT id,product_no,goods_type,multiple,category_no,parent_no,title,spec_enabled,
                   sort_weight,spec_id,spec_name,parent_product_no,spec_sort_order
            FROM open_api_catalog_variants
            """;
    private static final String FROM_STANDARD = " FROM (" + STANDARD_GOODS + ") p";
    private static final String FROM_SPLIT =
            " FROM (" + STANDARD_GOODS + " WHERE NOT spec_enabled UNION ALL " + VARIANT_GOODS
                    + ") p";
    private static final String FROM_BOTH =
            " FROM (" + STANDARD_GOODS + " UNION ALL " + VARIANT_GOODS + ") p WHERE p.product_no=?";
    private static final String SELECT =
            "SELECT id,product_no,goods_type,multiple,category_no,parent_no,spec_id";
    private static final String STANDARD_ORDER = " ORDER BY p.sort_weight DESC,p.product_no";
    private static final String SPLIT_ORDER =
            " ORDER BY p.sort_weight DESC,p.parent_product_no,p.spec_sort_order,p.product_no";

    private List<Goods> rows(String sql, List<Object> args) {
        return jdbc.query(
                SELECT + sql,
                (r, n) ->
                        new Goods(
                                r.getObject(1, UUID.class),
                                r.getLong(2),
                                r.getInt(3),
                                r.getInt(4),
                                r.getLong(5),
                                r.getObject(6, Long.class),
                                r.getObject(7, UUID.class)),
                args.toArray());
    }

    public List<Listing> listingsBySpecification() {
        return jdbc.query(
                "SELECT p.product_no,p.title,p.spec_name,products.cover_url,p.category_no,c.name"
                        + FROM_SPLIT
                        + " JOIN products ON products.id=p.id"
                        + " JOIN product_categories c ON c.category_no=p.category_no"
                        + SPLIT_ORDER,
                (row, n) -> new Listing(
                        row.getLong(1),
                        listingName(row.getString(2), row.getString(3)),
                        imageUrl(row.getString(4)),
                        row.getLong(5),
                        row.getString(6)));
    }

    public Object list(
            UUID user,
            boolean splitSpecs,
            int page,
            Integer type,
            Integer sku,
            String keyword,
            Long dir,
            boolean showDir) {
        StringBuilder sql = new StringBuilder(splitSpecs ? FROM_SPLIT : FROM_STANDARD)
                .append(" WHERE true");
        List<Object> args = new ArrayList<>();
        if (type != null) {
            sql.append(" AND p.goods_type=?");
            args.add(type);
        }
        if (sku != null) {
            sql.append(" AND p.spec_enabled=?");
            args.add(sku == 1);
        }
        if (keyword != null) {
            sql.append(" AND (strpos(lower(p.title), lower(?))>0 OR p.product_no::text=?");
            args.add(keyword);
            args.add(keyword);
            if (splitSpecs) {
                sql.append(
                        " OR strpos(lower(p.title || ' - ' || p.spec_name), lower(?))>0"
                                + " OR p.parent_product_no::text=?");
                args.add(keyword);
                args.add(keyword);
            }
            sql.append(")");
        }
        if (dir != null) {
            sql.append(" AND (p.category_no=? OR p.parent_no=?)");
            args.add(dir);
            args.add(dir);
        }
        long count = jdbc.queryForObject("SELECT count(*) " + sql, Long.class, args.toArray());
        args.add((long) (page - 1) * 50);
        var selected = rows(sql + (splitSpecs ? SPLIT_ORDER : STANDARD_ORDER) + " LIMIT 50 OFFSET ?", args);
        boolean includeSpecs = selected.stream().anyMatch(g -> g.specId() != null);
        var summaries =
                products.summaries(
                                selected.stream().map(Goods::id).distinct().toList(),
                                user,
                                includeSpecs)
                        .stream()
                        .collect(Collectors.toMap(PublicProductResponse::id, Function.identity()));
        var specsById =
                summaries.values().stream()
                        .flatMap(p -> p.specs().stream())
                        .collect(Collectors.toMap(PublicProductSpecResponse::id, Function.identity()));
        return Map.of(
                "allCount",
                count,
                "allPage",
                (count + 49) / 50,
                "items",
                selected.stream()
                        .map(g -> summary(g, summaries.get(g.id()),
                                g.specId() == null ? null : specsById.get(g.specId()), showDir))
                        .toList());
    }

    private Map<String, Object> summary(
            Goods g, PublicProductResponse p, PublicProductSpecResponse spec, boolean showDir) {
        if (g.specId() != null && spec == null) throw bad("商品规格不存在");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("goodsId", g.number());
        result.put("name", listingName(p.title(), spec == null ? null : spec.name()));
        result.put("faceValue", 0);
        result.put("salesPrice", unitPrice(spec == null ? p.price() : spec.price(), g.multiple()));
        result.put("goodsType", g.type());
        result.put("multiple", g.multiple());
        result.put("status", 1);
        result.put("skuType", spec == null && p.specEnabled() ? 1 : 0);
        result.put("isRepeat", 1);
        result.put("isRefOrder", 0);
        result.put("isRefMoney", 0);
        result.put("warrantyDays", 0);
        result.put("warrantyTime", 0);
        result.put("warrantyUnit", 0);
        result.put("imgUrl", imageUrl(p.coverUrl()));
        if (showDir)
            result.put(
                    "dirIds", g.parent() == null ? List.of(g.dir()) : List.of(g.parent(), g.dir()));
        return result;
    }

    private String listingName(String title, String variant) {
        return variant == null ? title : title + " - " + variant;
    }

    private String imageUrl(String coverUrl) {
        return coverUrl == null || coverUrl.isBlank()
                ? ""
                : origin.resolve(coverUrl.replace(" ", "%20")).toASCIIString();
    }

    public Map<String, Object> detail(UUID user, long number) {
        return catalogDetail(user, number).fields();
    }

    public CatalogDetail catalogDetail(UUID user, long number) {
        var g =
                rows(FROM_BOTH, List.of(number)).stream()
                        .findFirst().orElseThrow(() -> bad("商品不存在"));
        var p = products.getProduct(g.id(), user);
        var variant =
                g.specId() == null
                        ? null
                        : p.specs().stream()
                                .filter(spec -> g.specId().equals(spec.id()))
                                .findFirst()
                                .orElseThrow(() -> bad("商品规格不存在"));
        var result = summary(g, p, variant, true);
        int siteMax =
                RiskConfigPolicy.runtimeInteger(
                        "max_purchase_per_user",
                        config.findByConfigKey("max_purchase_per_user")
                                .map(c -> c.getConfigValue())
                                .orElse(null));
        Map<UUID, SupplierProductMapping> supply = new HashMap<>();
        if ("SUPPLIER".equals(p.stockMode())) {
            for (var row : mappings.findByProductId(g.id())) supply.put(row.getSpecId(), row);
        }
        Integer minimum = variant == null ? p.minQuantity() : variant.minQuantity();
        Integer maximum = variant == null ? p.maxQuantity() : variant.maxQuantity();
        result.put("minQuantity", Math.max(1, Objects.requireNonNullElse(minimum, 1)));
        result.put("maxQuantity", maxQuantity(maximum, siteMax));
        result.put(
                "stockCount",
                variant == null
                        ? stock(p.stockAvailable(), p.unlimited(), supply.get(null))
                        : stock(variant.stockAvailable(), variant.unlimited(), supply.get(variant.id())));
        result.put("goodsDescribe", Objects.toString(p.description(), ""));
        result.put("goodsDetail", Objects.toString(p.detailMd(), ""));
        result.put("buyNotice", "");
        result.put("brands", List.of());
        result.put("limitBalance", 0);
        Map<String, CustomerInputField> fields = new LinkedHashMap<>();
        p.customerInputFields().forEach(f -> fields.put(f.label(), f));
        if (variant != null) {
            if (variant.supplierInputFields() != null) {
                variant.supplierInputFields().forEach(f -> fields.putIfAbsent(f.label(), f));
            }
        } else if (p.specEnabled()) {
            var details = new ArrayList<Map<String, Object>>();
            var names = new ArrayList<Map<String, String>>();
            int min = Integer.MAX_VALUE, max = 0;
            long total = 0;
            Map<String, Integer> uses = new HashMap<>();
            for (var spec : p.specs()) {
                long count = stock(spec.stockAvailable(), spec.unlimited(), supply.get(spec.id()));
                total = Long.MAX_VALUE - total < count ? Long.MAX_VALUE : total + count;
                min = Math.min(min, Math.max(1, Objects.requireNonNullElse(spec.minQuantity(), 1)));
                max = Math.max(max, maxQuantity(spec.maxQuantity(), siteMax));
                names.add(Map.of("name", spec.name()));
                details.add(
                        Map.of(
                                "sku",
                                spec.id().toString(),
                                "money",
                                unitPrice(spec.price(), g.multiple()),
                                "count",
                                count,
                                "status",
                                count > 0 ? 1 : 0,
                                "names",
                                List.of(Map.of("title", "规格", "value", spec.name()))));
                if (spec.supplierInputFields() != null)
                    for (var field : spec.supplierInputFields()) {
                        fields.putIfAbsent(field.label(), field);
                        uses.merge(field.label(), 1, Integer::sum);
                    }
            }
            // The protocol has one template per product. Variant-only fields become required at
            // checkout for that SKU.
            uses.forEach(
                    (label, variants) -> {
                        if (variants < p.specs().size())
                            fields.computeIfPresent(
                                    label,
                                    (k, f) ->
                                            new CustomerInputField(
                                                    f.id(),
                                                    f.label(),
                                                    f.type(),
                                                    false,
                                                    f.placeholder(),
                                                    f.regex(),
                                                    f.options()));
                    });
            result.put("minQuantity", min);
            result.put("maxQuantity", max);
            result.put("stockCount", total);
            result.put(
                    "goodsSku",
                    Map.of(
                            "typeNames",
                            List.of(Map.of("name", "规格", "skuNames", names)),
                            "details",
                            details));
        }
        result.put("rechargeTemplates", fields.values().stream().map(this::template).toList());
        BigDecimal buyerPrice = variant == null ? p.price() : variant.price();
        Long available = variant == null ? p.stockAvailable() : variant.stockAvailable();
        boolean unlimited = variant == null ? p.unlimited() : variant.unlimited();
        long buyerStock = unlimited ? 999999 : Objects.requireNonNullElse(available, 0L);
        return new CatalogDetail(result, g.dir(), Objects.toString(p.categoryName(), ""), buyerPrice, buyerStock);
    }

    private record PurchaseAlias(long productNo, UUID specId) {}

    public MerchantOrders.Purchase normalizePurchase(MerchantOrders.Purchase request) {
        // Historical aliases must still produce the same fingerprint after a spec is archived.
        // Checkout checks eligibility for new orders, after the idempotency check.
        var aliases =
                jdbc.query(
                        """
                        SELECT p.product_no,s.id
                        FROM product_specs s JOIN products p ON p.id=s.product_id
                        WHERE s.open_api_goods_no=?
                        """,
                        (r, n) -> new PurchaseAlias(r.getLong(1), r.getObject(2, UUID.class)),
                        request.productNo());
        if (aliases.isEmpty()) return request;
        var alias = aliases.getFirst();
        if (request.specId() != null && !alias.specId().equals(request.specId())) {
            throw bad("商品规格与 goodsId 不匹配");
        }
        return new MerchantOrders.Purchase(
                alias.productNo(),
                alias.specId(),
                request.quantity(),
                request.safePrice(),
                request.outerNumber(),
                request.notifyUrl(),
                request.inputs());
    }

    // MyShop prices one buyer unit. Kayixin prices each delivered unit and multiplies on purchase.
    private BigDecimal unitPrice(BigDecimal buyerPrice, int multiple) {
        return multiple == 1
                ? buyerPrice
                : buyerPrice
                        .divide(BigDecimal.valueOf(multiple), 8, RoundingMode.CEILING)
                        .stripTrailingZeros();
    }

    private int maxQuantity(Integer upstream, int siteMax) {
        return upstream == null || upstream < 1 ? siteMax : Math.min(siteMax, upstream);
    }

    private long stock(Long count, boolean unlimited, SupplierProductMapping supply) {
        if (unlimited) return 999999;
        if (count == null || count < 1) return 0;
        // Kayixin clients divide raw upstream stock by the delivery multiple themselves.
        return supply == null ? count : supply.getStock();
    }

    private Map<String, Object> template(CustomerInputField f) {
        int type =
                switch (Objects.requireNonNullElse(f.type(), CustomerInputField.Type.TEXT)) {
                    case TEXT -> 0;
                    case IMAGE -> 1;
                    case NUMBER -> 13;
                    case SELECT -> 14;
                    case MULTILINE -> 15;
                    case CASCADE -> 16;
                };
        return Map.of(
                "title",
                f.label(),
                "type",
                type,
                "required",
                Boolean.FALSE.equals(f.required()) ? 0 : 1,
                "placeholder",
                Objects.toString(f.placeholder(), ""),
                "regex",
                Objects.toString(f.regex(), ""),
                "options",
                Objects.requireNonNullElse(f.options(), List.of()));
    }
}
