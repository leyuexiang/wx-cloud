package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.CHECKSUM_MISMATCH;
import static cn.iocoder.wx.module.dimensions.exception.ArtResourceErrorCode.NOT_VISIBLE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ArtResourcePackageServiceTest {
    private static final String DIGEST = "a".repeat(64);
    private final ObjectMapper json = new ObjectMapper();
    private final ArtResourcePackageService service = new ArtResourcePackageService();
    private final ArtResourceAccess access = mock(ArtResourceAccess.class);
    private final ArtResourceObjectStore store = mock(ArtResourceObjectStore.class);
    private JdbcTemplate db;

    @BeforeEach void setup() {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "");
        db = new JdbcTemplate(source);
        // 用真实唯一键验证并发冲突路径，存储边界独立模拟已上传和已冻结对象。
        db.execute("""
                CREATE TABLE wx_3d_resource_package (
                  id VARCHAR(36) PRIMARY KEY, resource_scope VARCHAR(20), tenant_id VARCHAR(20),
                  unity_project_key VARCHAR(64), platform VARCHAR(20), app_compatibility VARCHAR(128),
                  package_sha256 VARCHAR(64), package_size BIGINT, storage_prefix VARCHAR(512),
                  object_path VARCHAR(128), upload_state VARCHAR(16), operator_id BIGINT, ready_time TIMESTAMP(3),
                  UNIQUE (resource_scope, tenant_id, unity_project_key, platform, app_compatibility, package_sha256)
                )
                """);
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10, 2));
        when(access.unityModelScope(any())).thenReturn("TENANT_SHARED");
        var upload = mock(ArtResourceUploadSigner.class);
        when(upload.sign(anyString(), eq("package.ab"))).thenReturn("https://example.invalid/upload");
        ReflectionTestUtils.setField(service, "jdbc", db);
        ReflectionTestUtils.setField(service, "access", access);
        ReflectionTestUtils.setField(service, "resources", mock(ArtResourceService.class));
        ReflectionTestUtils.setField(service, "signer", upload);
        ReflectionTestUtils.setField(service, "store", store);
    }

    @Test void concurrentFirstRegistrationReturnsOnePackage() throws Exception {
        var start = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var request = ensureRequest();
            var first = workers.submit(() -> { start.await(); return service.ensureUnity(request); });
            var second = workers.submit(() -> { start.await(); return service.ensureUnity(request); });
            start.countDown();
            assertEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM wx_3d_resource_package", Integer.class));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test void completionRecoversFromAnExistingFrozenObjectAndReusesIt() {
        String id = (String) service.ensureUnity(ensureRequest()).get("packageId");
        String finalObject = "resources/shared-packages/TENANT_SHARED/2/" + id + "/package.ab";
        when(store.exists(finalObject)).thenReturn(true);
        service.completeUnity(id, operation());
        var reused = service.ensureUnity(ensureRequest());
        assertEquals(id, reused.get("packageId"));
        assertEquals("READY", reused.get("status"));
        assertEquals(false, reused.get("uploadRequired"));
        assertFalse(reused.containsKey("uploadUrl"));
        verify(store).verifyObject(finalObject, new ArtResourceManifestVerifier.FileSpec("package.ab", 16, DIGEST));
        verify(store, never()).freeze(anyString(), anyString(), anyList());
    }

    @Test void completionFreezesOnlyTheDeclaredPackageAndChecksTenant() {
        String id = (String) service.ensureUnity(ensureRequest()).get("packageId");
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(11, 3));
        assertEquals(NOT_VISIBLE.getCode(), assertThrows(ServiceException.class, () -> service.completeUnity(id, operation())).getCode());
        verifyNoInteractions(store);
        when(access.actor()).thenReturn(new ArtResourceAccess.Actor(10, 2));
        service.completeUnity(id, operation());
        verify(store).freeze("resources/staging/shared-packages/TENANT_SHARED/2/" + id + "/",
                "resources/shared-packages/TENANT_SHARED/2/" + id + "/",
                List.of(new ArtResourceManifestVerifier.FileSpec("package.ab", 16, DIGEST)));
        assertEquals(CHECKSUM_MISMATCH.getCode(), assertThrows(ServiceException.class,
                () -> service.ensureUnity(ensureRequest().put("packageSize", 17))).getCode());
    }

    private ObjectNode operation() {
        return json.createObjectNode().put("operationType", "CREATE");
    }

    private ObjectNode ensureRequest() {
        return operation().put("unityProjectKey", "test-project").put("platform", "WebGL")
                .put("appCompatibility", "test").put("packageSha256", DIGEST).put("packageSize", 16);
    }
}
