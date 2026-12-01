package com.myshop.supplier;

import com.myshop.entity.SupplierAccount;
import com.myshop.repository.ProductRepository;
import com.myshop.repository.ProductSpecRepository;
import com.myshop.repository.SupplierAccountRepository;
import com.myshop.repository.SupplierProductMappingRepository;
import com.myshop.service.PaymentUrlService;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SupplierServiceTest {
    @Test
    void acceptsHttpAndHttpsBaseUrlsAndRejectsInvalidSchemes() {
        var accounts = mock(SupplierAccountRepository.class);
        when(accounts.saveAndFlush(any())).thenAnswer(inv -> {
            SupplierAccount a = inv.getArgument(0);
            if (a.getId() == null) a.setId(UUID.randomUUID());
            return a;
        });
        var provider = mock(SupplierProvider.class);
        when(provider.type()).thenReturn("KAYIXIN");
        var cipher = mock(SupplierSecretCipher.class);
        when(cipher.encrypt(any())).thenReturn("v1:encrypted");
        var urls = mock(PaymentUrlService.class);
        when(urls.supplierGoodsWebhookUrl(any())).thenReturn("https://shop.example/webhook");

        var service = new SupplierService(
                accounts,
                mock(SupplierProductMappingRepository.class),
                mock(ProductRepository.class),
                mock(ProductSpecRepository.class),
                cipher,
                List.of(provider),
                mock(SupplierCatalogTransaction.class),
                urls);

        var http = service.saveAccount(null, new SupplierService.AccountRequest(
                "http-site", "KAYIXIN", "http://supplier.example/", "app-1", "secret-1", true));
        assertEquals("http://supplier.example", http.baseUrl());

        var https = service.saveAccount(null, new SupplierService.AccountRequest(
                "https-site", "KAYIXIN", "https://supplier.example:8443/", "app-2", "secret-2", true));
        assertEquals("https://supplier.example:8443", https.baseUrl());

        for (String bad : List.of(
                "ftp://supplier.example",
                "http://user@supplier.example",
                "http://supplier.example?foo=1",
                "https://supplier.example#frag")) {
            assertThrows(SupplierException.class, () -> service.saveAccount(null,
                    new SupplierService.AccountRequest("bad", "KAYIXIN", bad, "app", "secret", true)));
        }
    }
}
