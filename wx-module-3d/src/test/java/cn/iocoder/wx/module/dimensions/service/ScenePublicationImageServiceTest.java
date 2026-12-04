package cn.iocoder.wx.module.dimensions.service;

import cn.iocoder.wx.framework.common.exception.ServiceException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.URI;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScenePublicationImageServiceTest {
    private final ScenePublicationImageService service = new ScenePublicationImageService();
    private final ObjectMapper json = new ObjectMapper();
    private JdbcTemplate jdbc;

    @BeforeEach void setup() throws Exception {
        var source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE wx_infra_file(id BIGINT,config_id BIGINT,tenant_id BIGINT,visibility_scope VARCHAR(32),path VARCHAR(512),type VARCHAR(128),size INT,deleted INT)");
        jdbc.execute("CREATE TABLE wx_infra_file_config(id BIGINT,storage INT,config VARCHAR(4096),deleted INT)");
        jdbc.update("INSERT INTO wx_infra_file VALUES (44,1,2,'TENANT','images/accepted.jpg','image/jpeg',100,0)");
        jdbc.update("INSERT INTO wx_infra_file_config VALUES (1,20,?,0)", json.writeValueAsString(Map.of(
                "endpoint", "http://stored.example:9000", "bucket", "scene-bucket",
                "accessKey", "fixture", "accessSecret", "isolated-fixture-secret")));
        ReflectionTestUtils.setField(service, "jdbc", jdbc);
        ReflectionTestUtils.setField(service, "json", json);
        ReflectionTestUtils.setField(service, "region", "us-east-1");
        ReflectionTestUtils.setField(service, "proxyStorageEndpoint", "http://stored.example:9000/");
        ReflectionTestUtils.setField(service, "proxyBucket", "scene-bucket");
        ReflectionTestUtils.setField(service, "proxyPublicEndpoint", "https://download.example:9444");
    }

    @Test void signsUploadedImageAgainstTheConfiguredEncryptedProxy() {
        var images = service.sign(grant(2), Map.of("old-image-one", "44", "old-image-two", "44"));
        // 同一物理文件的两个迁移逻辑键共用一次签名，签名直接绑定代理外部主机。
        assertEquals(2, images.size());
        var url = URI.create((String) images.get(0).get("url"));
        assertEquals("https", url.getScheme());
        assertEquals("download.example", url.getHost());
        assertEquals(9444, url.getPort());
        assertEquals("/scene-bucket/images/accepted.jpg", url.getPath());
        assertTrue(url.getRawQuery().contains("X-Amz-Signature="));
        assertEquals(images.get(0).get("url"), images.get(1).get("url"));
    }

    @Test void refusesUnpairedStorageUnauthorizedFilesAndNonImagePrefixes() {
        // 每次签发仍校验源文件归属。代理不能用于另一个租户、对象目录或存储配置。
        assertEquals(409, assertThrows(ServiceException.class,
                () -> service.sign(grant(3), Map.of("image", "44"))).getCode());
        jdbc.update("UPDATE wx_infra_file SET path='resources/other.jpg' WHERE id=44");
        assertEquals(409, assertThrows(ServiceException.class,
                () -> service.sign(grant(2), Map.of("image", "44"))).getCode());
        jdbc.update("UPDATE wx_infra_file SET path='images/accepted.jpg' WHERE id=44");
        ReflectionTestUtils.setField(service, "proxyStorageEndpoint", "http://different.example:9000");
        assertEquals(409, assertThrows(ServiceException.class,
                () -> service.sign(grant(2), Map.of("image", "44"))).getCode());
    }

    private static ScenePublicationTicketService.ResourceGrant grant(long tenant) {
        return new ScenePublicationTicketService.ResourceGrant("PUB-1", tenant, Instant.now().plusSeconds(60));
    }
}
