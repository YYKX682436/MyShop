package com.myshop.backup;

import com.myshop.context.RequestContext;
import com.myshop.context.SiteRequestContext;
import com.myshop.entity.Subsite;
import com.myshop.exception.BusinessException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AdminBackupControllerTest {
    final BackupSettings settings = mock(BackupSettings.class);
    final BackupArchive archive = mock(BackupArchive.class);
    final AdminBackupController controller = new AdminBackupController(settings, archive, new BackupOperations());

    @AfterEach void clear() { RequestContext.clear(); SiteRequestContext.clear(); }

    @Test void anotherSiteCannotStartANativeDownloadWithTheSuperAdminCookie() {
        RequestContext.set(new RequestContext.UserInfo(UUID.randomUUID(), "root", "SUPER_ADMIN"));
        for (String site : new String[]{"same-site", "cross-site"}) {
            assertThrows(BusinessException.class, () -> controller.export(true, site, new MockHttpServletResponse()));
        }
        verifyNoInteractions(settings, archive);
    }

    @Test void allEndpointsRequireMainSuperAdmin() {
        for (String role : new String[]{"USER", "ADMIN", "SUPER_ADMIN"}) {
            RequestContext.set(new RequestContext.UserInfo(UUID.randomUUID(), "test", role));
            if ("SUPER_ADMIN".equals(role)) SiteRequestContext.set(mock(Subsite.class));
            assertThrows(BusinessException.class, controller::status);
            assertThrows(BusinessException.class, () -> controller.toggle(new AdminBackupController.Toggle(true)));
            assertThrows(BusinessException.class, () -> controller.password(new AdminBackupController.Password("test-secret")));
            assertThrows(BusinessException.class, () -> controller.checkExport("same-origin", new MockHttpServletResponse()));
            assertThrows(BusinessException.class, () -> controller.export(true, "same-origin", new MockHttpServletResponse()));
        }
        verifyNoInteractions(settings, archive);
    }
}
