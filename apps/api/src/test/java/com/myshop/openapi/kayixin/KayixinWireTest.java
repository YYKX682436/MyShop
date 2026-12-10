package com.myshop.openapi.kayixin;

import static org.junit.jupiter.api.Assertions.*;

import com.myshop.exception.BusinessException;
import com.myshop.openapi.CallbackDestination;
import com.myshop.supplier.kayixin.KayixinProvider;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;

class KayixinWireTest {
    @Test
    void verifiesDocumentVectorExactUtf8AndEmptyBody() {
        String key = "652fbdd2f637606a2afbb2fe0ca72419", time = "1760767397";
        byte[] raw =
                "{\"orderNumber\":\"20251016165825069\",\"outerNumber\":\"\"}"
                        .getBytes(StandardCharsets.UTF_8);
        String signature = "6a414e658265ff3ca665cee3b161c4e9";
        assertTrue(KayixinWire.verify("10000", key, "3.0", time, signature, raw));
        assertFalse(KayixinWire.verify("10000", key, "3.0", time, signature, new byte[0]));
        assertFalse(KayixinWire.verify("10000", key, "2.0", time, signature, raw));
        for (byte[] body :
                List.of(new byte[0], "{ \"keyWord\": \"会员\" }".getBytes(StandardCharsets.UTF_8))) {
            assertTrue(
                    KayixinWire.verify(
                            "10000",
                            key,
                            "3.0",
                            time,
                            KayixinProvider.signature("10000", key, "3.0", time, body),
                            body));
        }
    }

    @Test
    void callbackDestinationsRequirePublicAddressesAndStandardPorts() {
        var destinations = new CallbackDestination();
        for (String url :
                List.of(
                        "http://localhost/path",
                        "https://127.0.0.1",
                        "http://10.1.1.1",
                        "http://172.31.14.8",
                        "http://192.168.1.1",
                        "http://169.254.169.254",
                        "http://100.64.0.1",
                        "http://[::1]",
                        "https://[fc00::1]",
                        "http://[::ffff:127.0.0.1]",
                        "https://[2002:7f00:1::1]",
                        "ftp://8.8.8.8",
                        "http://8.8.8.8:6379",
                        "https://user@8.8.8.8",
                        "https://8.8.8.8/#test")) {
            assertThrows(BusinessException.class, () -> destinations.validate(url), url);
        }
        assertDoesNotThrow(() -> destinations.validate("https://8.8.8.8/example"));
    }
}
