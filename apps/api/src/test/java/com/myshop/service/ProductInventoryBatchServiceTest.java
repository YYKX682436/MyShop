package com.myshop.service;

import com.myshop.constant.StockMode;
import com.myshop.entity.Product;
import com.myshop.entity.ProductSpec;
import com.myshop.model.pricing.PriceTarget;
import com.myshop.repository.CardKeyRepository;
import com.myshop.repository.ManualStockRepository;
import com.myshop.supplier.SupplierStockRules.Availability;
import com.myshop.supplier.SupplierStockService;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProductInventoryBatchServiceTest {
    @Test
    void supplierProductWithUnknownSpecStockKeepsAnUnknownQuantity() {
        Product product = new Product();
        product.setId(UUID.randomUUID());
        product.setSpecEnabled(true);
        product.setStockMode(StockMode.SUPPLIER);
        ProductSpec spec = new ProductSpec();
        spec.setId(UUID.randomUUID());
        var supplierStock = mock(SupplierStockService.class);
        when(supplierStock.availability(List.of(product.getId()))).thenReturn(
                Map.of(new PriceTarget(product.getId(), spec.getId()), new Availability(null, "STALE", 0, 0, null)));
        var inventory = new ProductInventoryBatchService(mock(CardKeyRepository.class), mock(ManualStockRepository.class));
        inventory.setSupplierStockService(supplierStock);

        var stock = inventory.load(List.of(product), Map.of(product.getId(), List.of(spec)));
        var root = stock.get(new PriceTarget(product.getId(), null));
        assertNull(root.available());
        assertEquals("STALE", root.status());
    }
}
