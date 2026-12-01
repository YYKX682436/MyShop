package com.myshop.controller;

import jakarta.servlet.DispatcherType;
import com.myshop.common.PageResult;
import com.myshop.model.response.AdministratorResponse;
import com.myshop.service.AdministratorService;
import com.myshop.service.AvatarMediaOptimizationService;
import com.myshop.service.OperationLogService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration;
import org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class SecurityAuthorizationIntegrationTest {

    @Autowired
    private WebApplicationContext webApplicationContext;

    @Autowired
    private FilterChainProxy springSecurityFilterChain;

    private MockMvc mockMvc;

    @MockitoBean
    private AdministratorService administratorService;

    @MockitoBean
    private OperationLogService operationLogService;

    @MockitoBean
    private AvatarMediaOptimizationService avatarMediaOptimizationService;

    @MockitoBean
    private com.myshop.service.impl.UserSecretPriceService secretPriceService;

    @MockitoBean
    private com.myshop.service.AnnouncementService announcements;

    @Test
    void notificationEditorCamelCaseFieldsReachTheSaveTransaction() throws Exception {
        var key = java.util.UUID.randomUUID(); var target = java.util.UUID.randomUUID();
        when(announcements.save(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(), any())).thenReturn(key);
        mockMvc.perform(post("/api/admin/announcements").contextPath("/api")
                        .with(user("admin").roles("ADMIN")).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestKey\":\"" + key + "\",\"title\":\"title\",\"body\":\"body\","
                                + "\"audienceType\":\"USERS\",\"audienceLevelIds\":[],\"audienceUserIds\":[\"" + target + "\"],"
                                + "\"showInMessages\":false,\"showAsPopup\":true,\"popupFrequency\":\"DAILY\",\"publish\":true}"))
                .andExpect(status().isOk());
        org.mockito.Mockito.verify(announcements).save(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull(),
                org.mockito.ArgumentMatchers.argThat(edit -> key.equals(edit.requestKey()) && "USERS".equals(edit.audienceType())
                        && edit.audienceUserIds().equals(java.util.List.of(target)) && edit.audienceLevelIds().isEmpty()
                        && Boolean.FALSE.equals(edit.showInMessages()) && Boolean.TRUE.equals(edit.showAsPopup())
                        && "DAILY".equals(edit.popupFrequency()) && edit.publish()));
    }

    @Test
    void guestPopupAndRefreshRequestsReachTheAudienceCheckedService() throws Exception {
        String token = "isolated-guest-token";
        var id = java.util.UUID.randomUUID();
        when(announcements.popups(null, token, null)).thenReturn(java.util.List.of());
        mockMvc.perform(get("/api/announcements/popups").contextPath("/api").header("X-Session-Token", token))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/announcements/" + id + "/popup-close").contextPath("/api")
                        .header("X-Session-Token", token).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":1,\"frequency\":\"ONCE\",\"period\":\"ONCE\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/announcements/refresh").contextPath("/api")
                        .header("X-Session-Token", token).contentType(MediaType.APPLICATION_JSON).content("{\"ids\":[]}"))
                .andExpect(status().isOk());
        org.mockito.Mockito.verify(announcements).closePopup(null, id, 1, "ONCE", "ONCE", token);
        // Identity headers detect a stale viewer; they never grant authentication.
        mockMvc.perform(get("/api/announcements/popups").contextPath("/api")
                        .servletPath("/announcements/popups").header("X-Message-Viewer", "user:" + id))
                .andExpect(status().isConflict());
        mockMvc.perform(get("/api/admin/announcements").contextPath("/api"))
                .andExpect(status().isUnauthorized());
    }

    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(webApplicationContext)
                .addFilters(springSecurityFilterChain)
                .build();
        when(administratorService.listAdministrators(null, null, 1, 20))
                .thenReturn(PageResult.of(java.util.List.<AdministratorResponse>of(), 1, 20, 0));
        when(operationLogService.listLogs(any(), anyString(), anyString(), anyString(), anyString(), anyInt(), anyInt()))
                .thenReturn(PageResult.of(java.util.List.of(), 1, 20, 0));
    }

    @Test
    void backupImportRequiresSuperAdminInTheSecurityChain() throws Exception {
        String path = "/api/admin/backup/import";
        mockMvc.perform(post(path).contextPath("/api")).andExpect(status().isUnauthorized());
        for (String role : java.util.List.of("USER", "ADMIN"))
            mockMvc.perform(post(path).contextPath("/api").with(user("member").roles(role)))
                    .andExpect(status().isForbidden());
    }

    @Test
    void secretPriceManagementRejectsGuestsAndOrdinaryUsers() throws Exception {
        String path = "/api/admin/users/00000000-0000-0000-0000-000000000001/secret-prices";
        mockMvc.perform(get(path).contextPath("/api")).andExpect(status().isUnauthorized());
        mockMvc.perform(get(path).contextPath("/api").with(user("buyer").roles("USER"))).andExpect(status().isForbidden());
        mockMvc.perform(get(path).contextPath("/api").with(user("admin").roles("ADMIN"))).andExpect(status().isOk());
    }

    @Test
    void mediaListingRequiresAnAdministrator() throws Exception {
        mockMvc.perform(get("/api/admin/media").contextPath("/api")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/admin/media").contextPath("/api").with(user("buyer").roles("USER"))).andExpect(status().isForbidden());
        mockMvc.perform(get("/api/admin/media").contextPath("/api").with(user("admin").roles("ADMIN"))).andExpect(status().isOk());
        mockMvc.perform(get("/api/admin/media").contextPath("/api").with(user("super").roles("SUPER_ADMIN"))).andExpect(status().isOk());
    }

    @Test
    void avatarOptimizationRequiresAdministrator() throws Exception {
        String path = "/api/admin/media/00000000-0000-0000-0000-000000000001/optimize-avatar";
        mockMvc.perform(post(path).contextPath("/api")).andExpect(status().isUnauthorized());
        mockMvc.perform(post(path).contextPath("/api").with(user("buyer").roles("USER"))).andExpect(status().isForbidden());
        mockMvc.perform(post(path).contextPath("/api").with(user("admin").roles("ADMIN"))).andExpect(status().isOk());
        mockMvc.perform(post(path).contextPath("/api").with(user("super").roles("SUPER_ADMIN"))).andExpect(status().isOk());
    }

    @Test
    void applicationHasNoBootDefaultUserServiceAndRetainsItsJwtSecurityFilterChain() {
        assertTrue(webApplicationContext.getBeansOfType(InMemoryUserDetailsManager.class).isEmpty());
        assertTrue(webApplicationContext.getBeansOfType(UserDetailsService.class).isEmpty());
        assertFalse(webApplicationContext.getBeansOfType(SecurityFilterChain.class).isEmpty());
    }

    @Test
    void ablationShowsBootWouldCreateAnInMemoryUserIfTheExplicitExcludeWereAbsent() {
        new WebApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(
                        SecurityAutoConfiguration.class,
                        UserDetailsServiceAutoConfiguration.class))
                .withBean(SecurityFilterChain.class,
                        () -> org.mockito.Mockito.mock(SecurityFilterChain.class))
                .withPropertyValues(
                        "spring.security.user.name=ablation-only-user",
                        "spring.security.user.password=ablation-only-password")
                .run(context -> {
                    assertTrue(context.getBeansOfType(InMemoryUserDetailsManager.class).size() == 1);
                    assertTrue(context.getBeansOfType(UserDetailsService.class).size() == 1);
                });
    }

    @Test
    void unauthenticatedAdminRouteRemainsUnauthorizedAndLoginRemainsPublic() throws Exception {
        mockMvc.perform(get("/api/admin/operation-logs").contextPath("/api"))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(post("/api/auth/login")
                        .contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void errorDispatchIsAccessibleWithoutMakingTheErrorRoutePublic() throws Exception {
        mockMvc.perform(get("/api/error").contextPath("/api"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/error").contextPath("/api")
                        .with(request -> {
                            request.setDispatcherType(DispatcherType.ERROR);
                            request.setAttribute("jakarta.servlet.error.status_code", 416);
                            return request;
                        }))
                .andExpect(status().isRequestedRangeNotSatisfiable());
    }

    @Test
    void bothAdminRolesCanUseTheirAllowedBackendBoundaries() throws Exception {
        mockMvc.perform(get("/api/admin/operation-logs")
                        .contextPath("/api")
                        .with(user("ordinary-admin").roles("ADMIN")))
                .andExpect(status().isOk());

        mockMvc.perform(get("/api/admin/administrators")
                        .contextPath("/api")
                        .with(user("muchen-admin").roles("SUPER_ADMIN")))
                .andExpect(status().isOk());
    }

    @Test
    void userCannotUseBackendAndOrdinaryAdminCannotManageAdministrators() throws Exception {
        mockMvc.perform(get("/api/admin/operation-logs")
                        .contextPath("/api")
                        .with(user("buyer").roles("USER")))
                .andExpect(status().isForbidden());

        mockMvc.perform(get("/api/admin/administrators")
                        .contextPath("/api")
                        .with(user("ordinary-admin").roles("ADMIN")))
                .andExpect(status().isForbidden());
    }

    @Test
    void retiredChannelEndpointsAreAbsentAndTheirInternalBypassIsRemoved() throws Exception {
        assertTrue(requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(mapping -> mapping.getPatternValues().stream())
                .noneMatch(path -> path.contains("xianyu") || path.contains("sales-channel")));

        mockMvc.perform(post("/api/internal/xianyu/reply/resolve")
                        .contextPath("/api")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void avatarUploadRequiresLoginAndAdminImageUploadRemainsAdminOnly() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "avatar.png", "image/png", new byte[]{1, 2, 3});

        mockMvc.perform(multipart("/api/user/avatar")
                        .contextPath("/api")
                        .file(file))
                .andExpect(status().isUnauthorized());

        mockMvc.perform(multipart("/api/upload/image")
                        .contextPath("/api")
                        .file(file)
                .with(user("buyer").roles("USER")))
                .andExpect(status().isForbidden());
    }

    @Test
    void privateAfterSaleAttachmentReadRequiresAuthenticationBeforeDatabaseLookup() throws Exception {
        mockMvc.perform(get("/api/after-sale-attachments/11111111-1111-1111-1111-111111111111")
                        .contextPath("/api"))
                .andExpect(status().isUnauthorized());
    }
}
