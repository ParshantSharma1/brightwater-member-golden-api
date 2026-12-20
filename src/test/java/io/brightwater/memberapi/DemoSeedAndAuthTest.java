package io.brightwater.memberapi;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

@SpringBootTest(properties = {"demo.seed=true", "app.api-key=private-test-key",
        "spring.datasource.url=jdbc:h2:mem:demo-tests;MODE=PostgreSQL;DB_CLOSE_DELAY=-1"})
class DemoSeedAndAuthTest {
    @Autowired DemoSeedRunner seed;
    @Autowired JdbcTemplate jdbc;

    @Test
    void bundledExportsReplayWithoutDuplicatingRecords() {
        seed.run(new DefaultApplicationArguments());
        seed.run(new DefaultApplicationArguments());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM member_records WHERE tenant_id='brightwater'", Integer.class)).isEqualTo(113);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM claim_records WHERE tenant_id='brightwater'", Integer.class)).isEqualTo(8);
        assertThat(jdbc.queryForObject("SELECT members_added FROM ingestion_runs ORDER BY started_at DESC LIMIT 1", Integer.class)).isZero();
    }

    @Test
    void fixedKeyAllowsOnlyReadOnlyBrightwaterDemoRoutes() throws Exception {
        var interceptor = new SecurityConfig.ApiKeyInterceptor("private-test-key", true);
        assertThat(allowed(interceptor, "GET", "/v1/members", "X-API_key", "brightwater-demo-key")).isTrue();
        assertThat(allowed(interceptor, "GET", "/v1/tenants/brightwater/care-managers/Chandra%20P./priority", "X-API_key", "brightwater-demo-key")).isTrue();
        assertThat(allowed(interceptor, "GET", "/v1/tenants/brightwater/care-managers/%2Fother/priority", "X-API_key", "brightwater-demo-key")).isFalse();
        assertThat(allowed(interceptor, "GET", "/v1/tenants/other/members", "X-API_key", "brightwater-demo-key")).isFalse();
        assertThat(allowed(interceptor, "POST", "/v1/admin/tenants/brightwater/ingest", "X-API_key", "brightwater-demo-key")).isFalse();
        assertThat(allowed(new SecurityConfig.ApiKeyInterceptor("private-test-key", false), "GET", "/v1/members", "X-API_key", "brightwater-demo-key")).isFalse();
    }

    private boolean allowed(SecurityConfig.ApiKeyInterceptor interceptor, String method, String path, String header, String key) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        request.addHeader(header, key);
        return interceptor.preHandle(request, new MockHttpServletResponse(), new Object());
    }
}
