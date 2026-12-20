package io.brightwater.memberapi;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.util.UriUtils;

@Configuration
public class SecurityConfig implements WebMvcConfigurer {
    private final String apiKey;
    private final boolean demoSeed;
    private static final String DEMO_KEY = "brightwater-demo-key";

    public SecurityConfig(@Value("${app.api-key:}") String apiKey,
                          @Value("${demo.seed:false}") boolean demoSeed,
                          @Value("${app.default-tenant:brightwater}") String defaultTenant) {
        this.apiKey = apiKey;
        this.demoSeed = demoSeed && "brightwater".equals(defaultTenant);
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new ApiKeyInterceptor(apiKey, demoSeed))
                .addPathPatterns("/v1/**");
    }

    static final class ApiKeyInterceptor implements HandlerInterceptor {
        private final String expected;
        private final boolean demoSeed;

        ApiKeyInterceptor(String expected, boolean demoSeed) {
            this.expected = expected == null ? "" : expected;
            this.demoSeed = demoSeed;
        }

        @Override
        public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
            String supplied = request.getHeader("X-API-Key");
            if (supplied == null) supplied = request.getHeader("X-API_key");
            String path = request.getRequestURI();
            if (demoSeed && "POST".equals(request.getMethod()) && path.startsWith("/v1/admin/")) {
                response.sendError(403, "Imports are disabled in demo mode");
                return false;
            }
            if (demoSeed && matches(DEMO_KEY, supplied)) {
                boolean allowed = "GET".equals(request.getMethod()) && (
                        path.equals("/v1/members") || path.matches("/v1/members/[A-Za-z0-9_-]+")
                        || path.equals("/v1/claims/recent") || path.equals("/v1/metadata")
                        || path.equals("/v1/admin/tenants/brightwater/status")
                        || path.equals("/v1/tenants/brightwater/members")
                        || path.matches("/v1/tenants/brightwater/members/[A-Za-z0-9_-]+")
                        || demoPriorityPath(path)
                        || path.equals("/v1/tenants/brightwater/claims/recent"));
                if (!allowed) response.sendError(403, "Demo key is read-only");
                return allowed;
            }
            if (expected.isBlank()) {
                response.sendError(503, "API authentication is not configured");
                return false;
            }
            if (!matches(expected, supplied)) {
                response.sendError(401, "Unauthorized");
                return false;
            }
            return true;
        }

        private static boolean matches(String expected, String supplied) {
            return supplied != null && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    supplied.getBytes(StandardCharsets.UTF_8));
        }

        private static boolean demoPriorityPath(String path) {
            String prefix = "/v1/tenants/brightwater/care-managers/";
            String suffix = "/priority";
            if (!path.startsWith(prefix) || !path.endsWith(suffix) || path.length() <= prefix.length() + suffix.length()) return false;
            try {
                String manager = UriUtils.decode(path.substring(prefix.length(), path.length() - suffix.length()), StandardCharsets.UTF_8);
                return manager.matches("[\\p{L}\\p{M}\\p{N} ._'’-]+") && !manager.equals(".") && !manager.equals("..");
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
    }
}
