package com.umc.movie.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

import java.io.IOException;
import java.time.Duration;

/**
 * [인프라 2주차 4.3] 워크북 대시보드·알림 PromQL 이 쓰는 이름으로 HTTP 지표를 낸다.
 *
 *   http_requests_total{method, route, status}                  카운터
 *   http_request_duration_seconds_bucket{method, route, status, le}  히스토그램
 *
 * Spring 기본 지표(http_server_requests_seconds_*)는 이름이 달라서
 * 워크북 dashboard.json 과 알림 쿼리를 그대로 쓰려면 이 이름이 필요하다.
 * 버킷은 워크북 Node.js 예시와 같다.
 */
@Component
@RequiredArgsConstructor
public class HttpMetricsFilter extends OncePerRequestFilter {

    private static final Duration[] BUCKETS = {
            Duration.ofMillis(50), Duration.ofMillis(100), Duration.ofMillis(200),
            Duration.ofMillis(300), Duration.ofMillis(500), Duration.ofMillis(800),
            Duration.ofMillis(1500), Duration.ofSeconds(3), Duration.ofSeconds(10)
    };

    private final MeterRegistry registry;

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // 지표를 긁어 가는 요청 자체는 세지 않는다 (15초마다 들어와 처리량을 부풀린다)
        return request.getRequestURI().startsWith("/actuator");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        long start = System.nanoTime();
        boolean failed = false;
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException e) {
            failed = true;   // 처리되지 않은 예외가 올라온 요청은 응답 코드와 상관없이 500 으로 센다
            throw e;
        } finally {
            String status = failed ? "500" : String.valueOf(response.getStatus());
            // 카디널리티: 실제 URL(/members/1) 대신 라우트 패턴(/members/{memberId})을 라벨로 쓴다
            Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            String route = pattern != null ? pattern.toString() : "UNMATCHED";
            String method = request.getMethod();

            Counter.builder("http.requests")
                    .tags("method", method, "route", route, "status", status)
                    .register(registry)
                    .increment();
            Timer.builder("http.request.duration")
                    .tags("method", method, "route", route, "status", status)
                    .serviceLevelObjectives(BUCKETS)
                    .register(registry)
                    .record(System.nanoTime() - start, java.util.concurrent.TimeUnit.NANOSECONDS);
        }
    }
}
