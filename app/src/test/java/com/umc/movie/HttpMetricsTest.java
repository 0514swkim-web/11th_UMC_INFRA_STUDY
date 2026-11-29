package com.umc.movie;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// [인프라 2주차 4.3] /actuator/prometheus 가 토큰 없이 열리고, 워크북 PromQL 이 쓰는 이름으로 지표가 나오는지 확인
// (테스트용 application.yml 이 본 설정을 덮어쓰므로 노출 설정을 여기서 다시 준다)
@SpringBootTest(properties = "management.endpoints.web.exposure.include=health,prometheus")
@AutoConfigureMockMvc
@AutoConfigureObservability
class HttpMetricsTest {

    @Autowired
    MockMvc mockMvc;

    @Test
    void 워크북_이름으로_HTTP_지표가_나온다() throws Exception {
        mockMvc.perform(get("/members/{memberId}/ratings", 1)).andExpect(status().isOk());

        mockMvc.perform(get("/actuator/prometheus"))
                .andExpect(status().isOk())
                // 카운터와 히스토그램 버킷 — 라우트는 실제 URL 이 아니라 패턴
                .andExpect(content().string(containsString(
                        "http_requests_total{method=\"GET\",route=\"/members/{memberId}/ratings\",status=\"200\"")))
                .andExpect(content().string(containsString("http_request_duration_seconds_bucket{")))
                .andExpect(content().string(containsString("le=\"0.3\"")))
                // 지표 수집 요청 자체는 세지 않는다
                .andExpect(content().string(not(containsString("route=\"/actuator"))));
    }
}
