# 2주차 미션 기록 — 관측 가능한 시스템 만들기

> **목표:** 내 서비스의 한계와 그 원인을 숫자로 말한다.

---

## 📌 실습 환경

| 항목 | 내용 |
| --- | --- |
| 배포 대상 앱 | Spring Boot 3.5 / Java 21 / MySQL / JWT (1주차와 같음) |
| 인프라 | ALB + ASG(`t4g.micro` × 2) + RDS MySQL(`db.t4g.micro`) — 1주차 after 구성을 다시 만듦 |
| 관측 | Grafana Cloud + Grafana Alloy(Fleet Management) |

---

## 0. 1주차 인프라 다시 만들기

1주차가 끝날 때 비용을 막으려고 리소스를 모두 지웠기 때문에, 1주차 after 구성을 다시 만들었다. 2주차에는 필요 없는 before EC2는 만들지 않았다. 그래서 앱 보안 그룹에도 인터넷에서 3000 포트로 들어오는 규칙을 처음부터 만들지 않았다.

| 단계 | 작업 | 결과 |
| --- | --- | --- |
| ECR | 저장소 `umc-app` 생성, arm64 이미지 푸시 | `umc-app:d451698` |
| 보안 그룹 | `umc-app-sg`(규칙 없음), `umc-db-sg`(app SG에서 오는 3306만 허용) | ✅ |
| RDS | `umc-db` (MySQL 8.4, `db.t4g.micro`, 비공개) | ✅ |
| IAM | 역할·인스턴스 프로파일 `umc-app-instance` (ECR 읽기, SSM 접속, `/umc/app/*` 읽기 + KMS 복호화) | ✅ |
| 보안 그룹 | `umc-alb-sg`(인터넷 → 80/443), `umc-app-sg`에 ALB SG → 3000 허용 | ✅ |
| SSM | 1주차 파라미터 6개 (`image`, `db-*`, `jwt-secret`) | `6` |
| 시작 템플릿 · ALB · ASG | `umc-app-lt` v1, `umc-alb` + `umc-app-tg`(헬스 체크 `/health`, draining 30초), `umc-asg`(2대) | ✅ |
| 스키마 | 인스턴스에 Session Manager로 접속해 `schema.sql` + `seed.sql` 적용 | `favorite` `member` `rating` |

RDS는 비공개라서 내 PC에서는 접속할 수 없다. 그래서 앱 보안 그룹을 가진 EC2 안에서 `mysql:8.4` 클라이언트 컨테이너로 스키마를 넣었다. 앱은 `ddl-auto: validate`라서 스키마가 생기기 전에는 컨테이너가 재시작을 반복하지만, ASG 헬스 체크가 EC2 타입이라 인스턴스가 교체되지는 않는다.

![스키마 적용](../captures/week02/07-ec2-schema-applied.png)

> ⚠️ 오류 → [트러블슈팅 No.1](#-트러블-슈팅) AWS CLI 출력이 `-- More --`에서 멈춤 / [No.2](#-트러블-슈팅) RDS 비밀번호가 빈 값으로 들어감

---

## 1. Grafana Cloud 준비 (워크북 2장)

1. grafana.com에서 무료 계정과 스택(`steadychinchilla2024`)을 만들었다. 리전은 자동으로 `prod-ap-northeast-0`이 됐다.
2. **Prometheus 접속 정보** (Cloud Portal → 스택 → Prometheus → Details)

    | 이름 | 값 | 용도 |
    | --- | --- | --- |
    | `GC_PROM_URL` | `https://prometheus-prod-49-prod-ap-northeast-0.grafana.net/api/prom/push` | Alloy가 지표를 보내는 곳 (`/push`) |
    | `GC_PROM_USER` | `3808087` | remote_write 사용자 |
    | `GC_PROM_QUERY_URL` | `https://prometheus-prod-49-prod-ap-northeast-0.grafana.net/api/prom` | 지표 조회용 |

3. **Fleet Management 접속 정보** (Grafana → Connections → Fleet Management → API 탭)
    - Base URL `https://fleet-management-prod-019.grafana.net` → `GC_FLEET_URL` (`remotecfg`에 쓰는 주소)
    - Instance ID `1941939` → `GC_FLEET_USER`
    - 이 탭의 `Create token`은 쓰지 않았다. 그 토큰은 `fleet-management:read/write` 권한뿐이라 지표를 보낼 수 없다.

    ![Fleet Base URL](../captures/week02/02-grafana-fleet-base-url.png)
    ![Fleet Instance ID](../captures/week02/03-grafana-fleet-instance-id.png)

4. **Access Policy 2개** — 최소 권한으로 나눴다.

    | 정책 | 권한 | 쓰는 곳 |
    | --- | --- | --- |
    | `umc-workbook-write` | `set:alloy-data-write` 하나 (지표·로그 쓰기 + 원격 설정 읽기 묶음) | EC2의 Alloy. 토큰 만료 30일 |
    | `umc-workbook-read` | `metrics:read`, `logs:read` | 3주차 터미널 질의 (토큰은 3주차에 발급) |

    `set:alloy-data-write`는 `metrics:write`와 `logs:write`를 이미 포함하는 묶음이라, 둘을 같이 체크하면 `duplicate scopes` 에러가 난다.

    ![토큰 생성](../captures/week02/04-grafana-create-token.png)
    ![Access Policy 2개](../captures/week02/01-grafana-access-policies.png)

> ⚠️ 오류 → [트러블슈팅 No.3](#-트러블-슈팅) Access Policy가 스택과 다른 리전에 만들어짐

## 2. Alloy 붙이기 (워크북 3장)

### 3.2 SSM에 Grafana 접속 정보 넣기

| 파라미터 | 타입 | 값 |
| --- | --- | --- |
| `/umc/app/gc-fleet-url` | String | Fleet Base URL |
| `/umc/app/gc-fleet-user` | String | `1941939` |
| `/umc/app/gc-prom-url` | String | remote_write URL |
| `/umc/app/gc-prom-user` | String | `3808087` |
| `/umc/app/gc-prom-query-url` | String | 조회 URL |
| `/umc/app/gc-token` | **SecureString** | write 토큰 |
| `/umc/app/mysql-dsn` | **SecureString** | `exporter:<비밀번호>@(<RDS 엔드포인트>:3306)/` |

- 토큰은 `read -s`로 입력받아 화면과 셸 기록에 남지 않게 넣었다.
- exporter 비밀번호는 `openssl rand -hex 16`(영숫자 32자)으로 만들었다. `@ / :`는 DSN 구분자라서 쓰면 파싱이 깨진다. 비밀번호는 SSM에만 저장했고, EC2에서 SSM의 DSN을 읽어 MySQL 사용자를 만들었다. 그래서 비밀번호가 한 번도 화면에 나오지 않았다.
- 워크북 확인 단계에는 "16개"라고 되어 있지만, 실제로 넣은 개수는 1주차 6개 + 2주차 7개 = **13개**다. 워크북 명령 블록에는 `gc-token`을 넣는 줄이 빠져 있어서 표를 보고 직접 추가했다.

![SSM 추가](../captures/week02/05-ssm-put-params.png)
![SSM 13개](../captures/week02/06-ssm-13-params.png)

**MySQL exporter 전용 사용자** — 앱 계정과 분리하고 조회 권한만 줬다.

```sql
CREATE USER 'exporter'@'%' IDENTIFIED BY '...';
GRANT SELECT, PROCESS, REPLICATION CLIENT ON *.* TO 'exporter'@'%';
```

![exporter 사용자](../captures/week02/08-mysql-exporter-user.png)

### 3.3 인스턴스에 Alloy 설치 (시작 템플릿 v2)

1주차 user-data의 `# 3.` 자리에 워크북 Alloy 블록을 붙였다. 인스턴스에 두는 설정은 `remotecfg`(어디서 설정을 받아올지) 10줄뿐이고, 실제 수집 내용은 Fleet Management의 파이프라인에서 받아 온다.

워크북 원문에서 **두 줄을 추가**했다. 파이프라인 `03-app-metrics`는 환경변수를 주지 않으면 Node.js 기본값(`/metrics`)을 긁는다. Spring Boot는 `/actuator/prometheus`에 지표를 노출하므로, zero-downtime-lab 레포 README의 안내대로 경로를 넘겼다. 포트는 1주차에 앱을 3000으로 맞춰 두어서 기본값 그대로 쓴다.

```bash
export APP_METRICS_PATH=/actuator/prometheus   # SSM 블록 아래
...
  -e APP_METRICS_PATH \                         # docker run 인자
```

4.3 앱 변경과 이미지 교체를 함께 반영하려고, 새 이미지 태그로 SSM `image`를 갱신한 뒤 시작 템플릿 v2 → **인스턴스 새로 고침**(ASG가 `$Latest`를 쓰므로 한 대씩 v2로 교체) 순서로 진행했다.

```bash
aws ec2 create-launch-template-version --launch-template-name umc-app-lt   --source-version 1 --launch-template-data "{\"UserData\":\"$B64\"}"
aws autoscaling start-instance-refresh --auto-scaling-group-name umc-asg   --preferences '{"InstanceWarmup":180}'
```

<!-- TODO: 인스턴스 교체 결과, docker ps alloy, 3.4 파이프라인 3개, Inventory, up -->

## 3. 앱 지표 노출 (워크북 4.3)

1. **의존성과 노출 설정** — 워크북 원문 그대로 `spring-boot-starter-actuator` + `micrometer-registry-prometheus`를 추가하고, `management.endpoints.web.exposure.include: health,prometheus`로 열었다.
2. **YAML 들여쓰기 수정** — 워크북의 `distribution:`이 `management:` 바로 아래에 있었는데, Spring Boot의 키는 `management.metrics.distribution.*`다. 그대로 두면 히스토그램 설정이 조용히 무시되므로 `metrics:` 아래로 한 칸 들여썼다(값은 그대로).
3. **인증 예외** — 앱은 모든 경로에 JWT 인터셉터를 걸어 두었다. 그래서 Alloy가 토큰 없이 긁으면 401이 난다. `/actuator/**`를 인터셉터 예외에 추가했다(1주차 `/health`와 같은 이유).
4. **지표 이름 맞추기** — 워크북의 대시보드(`dashboard.json`)와 알림 PromQL은 `http_requests_total`, `http_request_duration_seconds_bucket`(Node.js `prom-client` 이름)을 쓴다. Spring의 기본 지표 이름은 `http_server_requests_seconds_*`라서 그대로면 앱 패널과 알림이 비어 있다. 워크북 쿼리를 바꾸지 않고 **앱이 같은 이름을 내도록** 서블릿 필터를 추가했다.

    ```java
    // HttpMetricsFilter — 요청 하나마다 카운터 +1, 처리 시간 기록
    Counter.builder("http.requests")              // → http_requests_total
        .tags("method", method, "route", route, "status", status)
    Timer.builder("http.request.duration")        // → http_request_duration_seconds_bucket/_count/_sum
        .tags("method", method, "route", route, "status", status)
        .serviceLevelObjectives(50ms, 100ms, 200ms, 300ms, 500ms, 800ms, 1.5s, 3s, 10s)  // 워크북 Node 예시와 같은 버킷
    ```

    - `route` 라벨에는 실제 URL(`/members/1`) 대신 **라우트 패턴**(`/members/{memberId}`)을 넣었다. 회원 ID마다 시계열이 새로 생기는 **카디널리티 폭발**을 막기 위해서다.
    - 처리되지 않은 예외가 올라온 요청은 `500`으로 센다. 워크북 Node 예시의 "예외 요청이 200으로 기록되는 문제"와 같은 문제를 막기 위해서다.
    - `/actuator/**` 요청은 세지 않는다. 15초마다 들어오는 스크랩이 처리량을 부풀리지 않게 하려고.

5. **검증** — MockMvc 테스트로 `/actuator/prometheus`가 토큰 없이 200을 주는지, `http_requests_total{method="GET",route="/members/{memberId}/ratings",status="200"}`과 버킷이 나오는지 확인했다.

## 4. 대시보드 (워크북 4.4)

`zero-downtime-lab/workbook-assets/dashboard.json`을 **Dashboards → New → Import**로 가져오고, 데이터소스로 Grafana Cloud Prometheus를 골랐다. 앱 지표 이름을 워크북에 맞춰 두었기 때문에 초당 요청 수, 응답 지연(p50/p95/p99), 에러율 패널이 수정 없이 바로 그려졌다. 이벤트 루프와 힙 패널은 Node.js 전용 지표(`nodejs_*`)라서 `No data`다.

![대시보드 — 사용자·앱](../captures/week02/15-dashboard-app.png)
![대시보드 — 인프라](../captures/week02/16-dashboard-infra.png)

## 5. 한계 측정 (워크북 6장)

### 측정 조건

| 항목 | 값 |
| --- | --- |
| 대상 | `POST /movie-records` (트랜잭션 안에서 쿼리 5번 — 회원 조회, 평점 INSERT, 즐겨찾기 INSERT 등) |
| 경로 | 내 PC(zero-downtime-lab) → ALB → `t4g.micro` × 2 → `db.t4g.micro` |
| 부하 | 200 → 400 → 600 → 800 rps, 단계마다 40초, 단계 사이 60초 휴식 |
| 성공 기준 | 200/201, timeout 5,000ms, slow 1,000ms |
| 준비 | 단계마다 **새 회원 + 토큰**(평점 `(회원, 영화)` 유니크 → `{{counter}}`가 1부터 다시 시작하면 409), 부하 전에 **한 건을 손으로 보내 201 확인** |

워크북 6.1 절차(회원 생성 → 201 확인 → 시나리오의 rps만 바꿔 실행)를 단계마다 반복하는 스크립트를 만들어 돌렸다. 손으로 보내는 한 건은 부하가 쓰는 `movieId`(1부터)와 겹치지 않게 큰 번호를 썼다.

```
================ 800 rps ================
signup [201]
manual POST /movie-records [201]
run f4db07d3-…  start 15:29:40
end 15:30:23
throughput 760.6/s  p50 39ms  p95 1143ms  fail 0 {'network': 0, 'timeout': 0, 'server': 0, 'client': 0}
```

### 결과 (클라이언트 = zero-downtime-lab)

| 목표 RPS | 처리량 | p50 | p95 | p99 | 실패 | slow(>1s) | dropped |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 200 | 199.1/s | 35ms | 180ms | 388ms | 0 | 0 | 36 |
| 400 | 399.5/s | 33ms | 55ms | 248ms | 0 | 0 | 21 |
| 600 | 594.3/s | 47ms | 164ms | 361ms | 0 | 0 | 225 |
| **800** | **760.6/s** | 39ms | **1,143ms** | **2,012ms** | 0 | **1,889** | **1,575** |

<!-- 캡처: 처리량 vs p95 벌어지는 그래프 -->

### 꺾이는 지점과 원인

- **600 rps까지는 처리량이 목표를 그대로 따라간다.** p95도 200ms 이하다.
- **800 rps에서 처리량이 목표보다 약 40/s 모자라고, p95가 164ms → 1,143ms(7배), p99가 2초로 뛴다.** 측정 도구가 제때 보내지 못한 요청(`dropped`)도 1,575건 생겼다. zero-downtime-lab README의 포화 신호("p99가 치솟고 `dropped`가 올라간다")와 같다. 실패가 0이고 4xx/5xx가 없으므로 시나리오 오류가 아니라 **포화**다.
- **병목은 CPU도 DB도 아니었다.** 같은 구간의 지표를 Prometheus에서 조회했다.

| 목표 RPS | EC2 CPU(최대) | `threads_connected` | `threads_running` | Hikari 활성/인스턴스 | **Hikari 대기** | 커넥션 획득 시간(평균) |
| --- | --- | --- | --- | --- | --- | --- |
| 400 | 41% | 23 | 3 | 2 / 10 | 0 | 1.7ms |
| 600 | 34% | 23 | 8 | 6 / 10 | 0 | 21ms |
| **800** | 47% | 23 | 6 | **10 / 10** | **50** | **112ms** |

  EC2 CPU는 절반 이하였고, DB에서 실제로 실행 중인 스레드(`threads_running`)도 6~8개뿐이었다. 반면 **앱의 DB 커넥션 풀(HikariCP 기본 10개/인스턴스)이 800 rps에서 10개 모두 사용 중이 되었고, 커넥션을 기다리는 요청이 최대 50개까지 쌓였다.** `threads_connected`가 처음부터 23으로 고정인 것도 같은 이유다(풀 10 × 2대 + exporter·관리 연결). 즉 요청은 DB가 바빠서가 아니라 **커넥션 차례를 기다리느라** 느려졌다. 워크북 5.1의 트레이스 예시 `커넥션 풀 대기 [2,060ms] ← 여기다`와 같은 현상을 메트릭으로 확인했다.

> 측정 시각은 스크립트가 남긴 `times.txt`로 맞췄고, 값은 각 단계 구간(램프업 15초 제외)의 최댓값이다. 지표는 1분 `rate`라 순간값보다 완만하다. Hikari 지표는 Spring Actuator가 기본으로 내보내는 `hikaricp_connections_*`다.

## 6. 알림 (워크북 7장)

### 7.1 임계값 정하기
6장에서 600 rps까지는 p95가 200ms 이하였고, 800 rps부터 1초를 넘었다. 그래서 워크북대로 **"p95 1초 초과가 1분 지속"**을 서비스가 한계에 닿았다는 신호로 잡았다.

### 7.2 Contact point
Grafana Cloud 기본 contact point `empty`에는 연결된 통로가 없다(**No integrations configured**). 이메일 contact point `umc-email`을 새로 만들고 **Test**로 메일 수신을 확인했다.

![empty](../captures/week02/18-contact-point-empty.png)
![테스트 메일](../captures/week02/19-contact-point-test-mail.png)
![umc-email](../captures/week02/20-contact-point-umc-email.png)

### 7.2 알림 규칙

| 항목 | 값 |
| --- | --- |
| 이름 / 폴더 / 그룹 | `umc-p95-latency` / `umc` / `umc-1m` (평가 주기 1분) |
| 쿼리 | `histogram_quantile(0.95, sum by (le) (rate(http_request_duration_seconds_bucket[5m]))) or vector(0)` |
| 조건 | `IS ABOVE 1` (초), Pending period `1m`, Keep firing for `0s` |
| 알림 대상 | `umc-email` |

워크북 7.2의 쿼리는 5xx 에러율이라 `IS ABOVE 1`로는 절대 울리지 않아서, 설명과 미션 의도에 맞게 p95 쿼리를 썼다(→ [트러블슈팅 No.5](#-트러블-슈팅)). `or vector(0)`은 워크북 그대로 두었다. 트래픽이 없을 때 빈 결과(`No Data`)가 생기지 않게 하고, "앱이 죽었다"는 `up` 쪽에서 따로 잡기 위해서다.

![미리보기 Normal](../captures/week02/21-alert-rule-preview-normal.png)
![규칙 저장](../captures/week02/22-alert-rule-saved.png)

### 알림 발동 확인
6장의 800 rps는 40초뿐이라, 5분 평균 p95가 1초를 넘은 상태로 1분 이상 유지되기에는 짧았다. 그래서 **1000 rps를 5분** 걸었다.

```
================ 1000 rps ================
signup [201]
manual POST /movie-records [201]
run f44cbb3d-…  start 15:44:54
end 15:49:57
throughput 869.7/s  p50 71ms  p95 1451ms  fail 0 {'network': 0, 'timeout': 0, 'server': 0, 'client': 0}
```

알림 쿼리 값이 15:47~15:49에 약 2분 동안 1초를 넘었고(최고 1.13), Pending 1분이 지나 **Firing**이 되어 메일이 왔다.

![알림 쿼리 임계값 초과](../captures/week02/23-alert-query-crossed-threshold.png)

**클라이언트 p95와 서버 p95의 차이** — 같은 구간에서 측정 도구(클라이언트)의 p95는 1.45초, 알림 쿼리(서버 히스토그램)는 최대 1.13초였다. 서버 지표는 요청이 앱 필터에 들어온 순간부터 재지만, 클라이언트 지연에는 **네트워크와 ALB, 그리고 Tomcat 스레드를 기다린 큐 대기 시간**까지 들어간다. 포화 상태에서는 이 앞단 대기가 커지므로, 서버 쪽 지표만 보면 사용자가 겪는 지연을 낮게 보게 된다. 그래서 SLO를 정할 때 "어디서 잰 지연인가"를 함께 정해야 한다(아래 SLO 정의서).

---

## 🔥 필수 미션 1 — SLO 정의서

**대상 서비스:** UMC Movie API (`ALB → Spring Boot × 2 → RDS MySQL`)
**대상 사용자 여정:** 영화 기록 저장 `POST /movie-records` (평점 + 즐겨찾기를 한 트랜잭션으로 저장 — 이번 측정에서 가장 먼저 꺾인 쓰기 경로)

| 구분 | SLI (무엇을 재나) | 측정 위치 / PromQL | SLO (목표) | 측정 기간 |
| --- | --- | --- | --- | --- |
| **가용성** | 5xx가 아닌 응답의 비율 | 앱 필터 `http_requests_total` · `1 - sum(rate(http_requests_total{status=~"5.."}[5m])) / sum(rate(http_requests_total[5m]))` | **99.9%** | 30일 롤링 |
| **지연** | 요청 중 300ms 안에 끝난 비율 | 앱 히스토그램 · `sum(rate(http_request_duration_seconds_bucket{le="0.3"}[5m])) / sum(rate(http_request_duration_seconds_count[5m]))` | **95% 이상** (= p95 < 300ms) | 30일 롤링 |
| **용량** (참고) | 위 두 SLO를 지키며 처리할 수 있는 초당 요청 | 부하 측정 (zero-downtime-lab) | **600 rps** 이하로 운영 | 구성 변경 시마다 재측정 |

**목표값을 이렇게 정한 근거 (6장 측정)**
- 600 rps까지 p95가 55~180ms → **300ms**는 평소 대비 여유가 있으면서도, 800 rps처럼 포화가 시작되면(p95 1.1초) 확실히 깨지는 선이다.
- 측정 중 5xx는 한 건도 없었다. 포화 때 실패는 클라이언트 timeout으로 나타나므로, 가용성 SLI만으로는 포화를 못 잡는다. 그래서 **지연 SLO를 함께** 둔다.
- 히스토그램 버킷에 `0.3`(300ms)이 있어서 "300ms 안에 끝난 비율"을 보간 없이 **정확히** 셀 수 있다. SLO 경계가 버킷 경계와 일치하도록 버킷을 고른 것이다.

**에러 버짓**
- 가용성 99.9% → 30일 동안 요청의 **0.1%**까지 실패 허용 (600 rps가 30일 내내 들어온다면 약 15.5억 건 중 약 155만 건).
- 지연 95% → 요청의 **5%**까지 300ms 초과 허용.
- 버짓을 절반 넘게 쓰면 기능 배포보다 성능·안정화 작업(예: 커넥션 풀 크기 조정, 3주차)을 먼저 한다.

**알림 연결**
- 지금 알림(`p95 > 1s, 1분`)은 "이미 한계를 넘었다"는 **비상 알림**이다. SLO(p95 < 300ms)보다 훨씬 높게 잡아 오탐을 줄였다.
- 다음 단계로는 SLO 기준의 **burn rate 알림**(에러 버짓이 평소보다 빠르게 줄어들 때)을 두는 것이 맞다.

**한계 / 주의**
- 지연 SLI는 **앱 필터 기준**이라 ALB·큐 대기 시간이 빠진다. 1000 rps에서 클라이언트 p95 1.45초 vs 서버 p95 1.13초로 차이가 났다. 사용자 체감에 더 가깝게 하려면 ALB 지표(`TargetResponseTime`)나 외부 합성 모니터링을 함께 본다.

## 🔥 필수 미션 2 — 한계 측정 리포트

> 처리량이 꺾이는 지점은 **600** RPS이다. (600까지는 목표를 그대로 처리하고, 800에서 처리량이 760/s로 못 따라가며 p95가 1.1초로 치솟는다.)

| 목표 RPS | 처리량 | p95 | 실패(유형) | CPU | `threads_connected` | `threads_running` |
| --- | --- | --- | --- | --- | --- | --- |
| 200 | 199.1/s | 180ms | 0 | 55% ※ | 23 | 4 |
| 400 | 399.5/s | 55ms | 0 | 41% | 23 | 3 |
| 600 | 594.3/s | 164ms | 0 | 34% | 23 | 8 |
| 800 | **760.6/s** | **1,143ms** | 0 (slow 1,889 · dropped 1,575) | 47% | 23 | 6 |

※ 200 rps는 첫 단계라 JVM 워밍업(JIT 컴파일, 커넥션 풀 채우기)이 섞여 CPU와 p95가 400보다 높게 나왔다.

**원인:** EC2 CPU(최대 47%)와 DB 실행 스레드(최대 8)는 여유가 있었다. 800 rps에서 **HikariCP 커넥션 풀(인스턴스당 10개)이 가득 차고 대기 요청이 50개까지 쌓여**, 커넥션 획득 시간이 1.7ms → 112ms로 늘었다. 한계는 앱의 커넥션 풀 크기다.

**개선 방향 (실험은 하지 않음):** 풀 크기를 늘리거나(`spring.datasource.hikari.maximum-pool-size`) 인스턴스 수를 늘리면 한계가 올라갈 것이다. 다만 풀을 키우면 DB 쪽 동시 연결과 `threads_running`이 늘어나므로, 그다음 병목인 DB CPU를 함께 봐야 한다. 3주차에서 이어 본다.

## 🔥 필수 미션 3 — p95 Alert 수신 스크린샷

1000 rps 부하 중 알림 쿼리(5분 p95)가 **1.128초**로 임계값 1초를 넘어 1분 이상 유지되자 `umc-p95-latency`가 Firing되어 메일이 왔다.

| 시각 | 상태 전이 | 쿼리 값 A (p95, 초) |
| --- | --- | --- |
| 15:47:00 | Normal → **Pending** | 1.069 |
| 15:48:00 | Pending → **Alerting** (메일 발송) | 1.128 |
| 15:49:00 | Alerting → **Normal** | 0.992 |

Pending period 1분을 채운 뒤 Firing되었고, 값이 1초 아래로 내려오자 바로 Normal로 돌아왔다(Keep firing for 0s).

![알림 상태 전이 History](../captures/week02/25-alert-history.png)

![p95 알림 메일](../captures/week02/24-alert-firing-mail.png)

---

## ⚡ 트러블 슈팅

- ⚡이슈 No.1 — AWS CLI 출력이 `-- More --`에서 멈추고 다음 명령이 실행되지 않음
    
    **`이슈`**
    
    👉 여러 명령을 이어서 실행했는데, `aws ec2 authorize-security-group-ingress`의 JSON 출력 끝에 `-- More --`가 뜨고 멈췄다. 뒤의 명령은 실행되지 않았다.
    
    **`문제`**
    
    👉 AWS CLI v2는 출력이 터미널 한 화면보다 길면 **페이저**(`less`/`more`)로 보여 준다. 페이저가 키 입력을 기다리는 동안 뒤의 명령도 함께 대기했다. 규칙 추가는 이미 성공한 상태였다(`"Return": true`).
    
    **`해결`**
    
    👉 `q`를 눌러 페이저를 닫았다. 다시 생기지 않게 공통 변수 스크립트에서 페이저를 껐다.
    
    ```bash
    export AWS_PAGER=""
    ```
    
    💡 명령을 여러 개 이어서 실행하거나 스크립트로 돌릴 때는 페이저를 끄는 것이 안전하다.
    
    **`참고레퍼런스`**
    
    - [AWS CLI — Using the pager](https://docs.aws.amazon.com/cli/latest/userguide/cli-usage-pagination.html#cli-usage-pagination-clientside)
- ⚡이슈 No.2 — RDS 생성 시 비밀번호가 빈 값으로 들어감
    
    **`이슈`**
    
    👉 `read -s -p "RDS admin 비밀번호: " DB_PW`로 비밀번호를 받은 뒤 `aws rds create-db-instance`를 실행했다. 그런데 `MasterUserPassword ... shorter than 8 characters` 에러가 났다. 글자 수를 확인해 보니(`echo ${#DB_PW}`) `0`이었다.
    
    **`문제`**
    
    👉 `read`가 들어 있는 여러 줄을 **한꺼번에 붙여넣어서**, `read`가 키보드 입력 대신 **붙여넣은 내용의 다음 줄(빈 줄)**을 읽어 버렸다. 그래서 입력할 틈도 없이 빈 문자열이 저장됐다.
    
    **`해결`**
    
    👉 `read` 줄만 따로 실행해 비밀번호를 직접 입력하고, 글자 수를 확인한 다음 RDS 생성 명령을 실행했다.
    
    ```bash
    read -s -p "RDS admin 비밀번호: " DB_PW; echo   # 이 줄만 실행하고 비밀번호 입력
    echo ${#DB_PW}                                  # 8 이상인지 확인 (값은 출력하지 않음)
    ```
    
    💡 `read`는 표준 입력에서 한 줄을 읽는다. 붙여넣은 텍스트도 표준 입력이다. 입력을 기다리는 명령은 단독으로 실행한다.
    
    **`참고레퍼런스`**
    
    - [Bash Reference Manual — read](https://www.gnu.org/software/bash/manual/bash.html#index-read)
- ⚡이슈 No.3 — Access Policy가 스택과 다른 리전(`prod-us-west-0`)에 만들어짐
    
    **`이슈`**
    
    👉 `umc-workbook-write` 정책을 만들었더니 배지가 `prod-us-west-0`이었다. 내 스택의 Prometheus 주소는 `prometheus-prod-49-prod-ap-northeast-0.grafana.net`이라 리전이 달랐다.
    
    **`문제`**
    
    👉 Realm을 `steadychinchilla2024 (all stacks)`(조직 전체)로 골라서, 정책이 조직의 기본 리전에 저장됐다. Access Policy와 토큰은 리전별로 저장되므로, 스택과 다른 리전의 토큰은 인증에 실패할 수 있다. 그러면 Alloy가 `invalid token`으로 재시작을 반복하게 된다.
    
    **`해결`**
    
    👉 토큰을 만들기 전에 정책을 지우고, Realm을 **스택**(`steadychinchilla2024`)으로 골라 다시 만들었다 → 배지 `prod-ap-northeast-0` 확인 후 토큰을 발급했다.
    
    💡 토큰을 발급하기 전에 정책의 리전 배지가 스택 엔드포인트의 리전과 같은지 먼저 본다. 최소 권한 원칙에 따라 Realm도 조직 전체보다 스택 하나로 좁히는 것이 맞다.
    
    **`참고레퍼런스`**
    
    - [Grafana Cloud — Access policies](https://grafana.com/docs/grafana-cloud/security-and-account-management/authentication-and-permissions/access-policies/)
- ⚡이슈 No.4 — Explore `up`에 MySQL 시계열이 없음 (6개 / 기대 8개)
    
    **`이슈`**
    
    👉 파이프라인 3개가 모두 Active이고 Inventory도 2대 정상이었는데, `up` 질의 결과가 `integrations/alloy`, `integrations/unix`, `app` × 2대 = 6개뿐이었다. `instance="rds"`, `job="integrations/mysql"`이 없었다. 에러 로그도 없었다.
    
    **`문제`**
    
    👉 SSM Run Command로 두 인스턴스의 Alloy 로그를 확인했다.
    
    ```
    component_path=/remotecfg/umc_mysql_metrics.default component_id=prometheus.remote_write.gc_app
    ```
    
    `umc_mysql_metrics` 파이프라인 안에 `gc_app`, 즉 **03번 앱 파이프라인 내용**이 들어가 있었다. 파일 3개를 클립보드로 번갈아 옮기다가 mysql 파이프라인에 03번 내용을 붙여넣은 것이다. 문법상으로는 올바른 설정이라 `Test configuration pipeline`과 로드(`successfully loaded`)를 모두 통과했다. 그래서 앱을 두 번 긁고 MySQL은 아무도 긁지 않았다.
    
    ![잘못 들어간 파이프라인](../captures/week02/ts04-mysql-pipeline-wrong-content.png)
    
    **`해결`**
    
    👉 `umc_mysql_metrics`를 Edit해서 `02-mysql-metrics.alloy` 내용으로 바꿨다. `poll_frequency`가 5분이라 바로 반영되도록 두 인스턴스의 Alloy를 재시작했다(`aws ssm send-command … docker restart alloy`). 그 뒤 `up`이 8개가 됐고, 대시보드의 DB 커넥션 패널에 값이 들어왔다.
    
    💡 "Test 통과"는 **문법**이 맞다는 뜻이지 **의도한 설정**이라는 뜻이 아니다. 원격 설정은 컴포넌트 경로(`/remotecfg/<파이프라인>/<컴포넌트>`)가 로그에 남으므로, 결과가 이상하면 파이프라인 이름과 컴포넌트 이름이 맞게 짝지어졌는지 로그로 확인한다.
    
    **`참고레퍼런스`**
    
    - [Grafana Alloy — remotecfg block](https://grafana.com/docs/alloy/latest/reference/config-blocks/remotecfg/)
- ⚡이슈 No.5 — 워크북 알림 쿼리로는 p95 지연 알림이 절대 울리지 않음
    
    **`이슈`**
    
    👉 워크북 7.1과 미션은 "**1초 지연**이 1분 가량 발생하면 메일 알림", "**p95 Alert** 수신 스크린샷"을 요구한다. 그런데 7.2에 나온 쿼리와 조건은 다음과 같았다.
    
    ```
    sum(rate(http_requests_total{status=~"5.."}[5m])) / sum(rate(http_requests_total[5m])) or vector(0)
    조건: IS ABOVE 1, for: 1m
    ```
    
    **`문제`**
    
    👉 이 쿼리는 지연이 아니라 **5xx 에러율**이다. 에러율은 "5xx 요청 수 ÷ 전체 요청 수"라서 **최댓값이 1(100%)**이다. `IS ABOVE 1`(1 초과)은 모든 요청이 5xx여도 참이 될 수 없어서 **알림이 절대 울리지 않는다.** 또 포화 상태의 실패는 대부분 `timeout`(클라이언트가 기다리다 포기)이라 서버 쪽 5xx로 집계되지도 않는다. 결국 이 규칙은 "만들어 놓고 아무것도 못 받는" 알림이 된다(워크북이 `or vector(0)`으로 막으려던 바로 그 상황).
    
    **`해결`**
    
    👉 설명과 미션의 의도(p95 1초)에 맞춰, 워크북 4.4 표의 p95 쿼리를 알림 쿼리로 썼다. 조건(`IS ABOVE 1`, `for: 1m`)과 `or vector(0)`은 워크북 그대로 두었다. 히스토그램은 초 단위라 `1`이 곧 1초다.
    
    ```
    histogram_quantile(0.95, sum by (le) (rate(http_request_duration_seconds_bucket[5m]))) or vector(0)
    조건: IS ABOVE 1, for(pending): 1m, 평가 주기 1m → Contact point: 이메일
    ```
    
    💡 알림을 만들 때는 **임계값이 그 지표의 값 범위 안에 있는지** 먼저 본다. 비율(0~1)과 초 단위 지연은 같은 `1`이어도 의미가 완전히 다르다. 그리고 실제로 울려 보기 전까지는 알림이 동작한다고 믿지 않는다. 그래서 부하를 다시 걸어 메일 수신까지 확인했다.
    
    **`참고레퍼런스`**
    
    - [Grafana Alerting — Configure alert rules](https://grafana.com/docs/grafana/latest/alerting/alerting-rules/create-grafana-managed-rule/)
    - [Prometheus — histogram_quantile](https://prometheus.io/docs/prometheus/latest/querying/functions/#histogram_quantile)

---

## 🎯 핵심 키워드 정리

> 아래는 초안이다. 내 말로 다시 다듬는다.

- **Grafana Alloy**
    
    Grafana가 만든 텔레메트리 수집기. 각 EC2에 하나씩 떠서 그 인스턴스의 지표, 로그, 트레이스를 모아 Grafana Cloud로 보낸다. 예전 Grafana Agent의 후속이고 OpenTelemetry Collector와 호환된다. 하는 일은 "어디서 가져와서(`prometheus.scrape`, `prometheus.exporter.*`) → 어떻게 가공하고(`discovery.relabel`) → 어디로 보낼지(`prometheus.remote_write`)"를 컴포넌트로 이어 붙인 **파이프라인**으로 정의한다. 이번 실습에서는 인스턴스에 `remotecfg`(어디서 설정을 받아올지) 10줄만 두고, 실제 수집 파이프라인은 **Fleet Management**에서 받아 왔다. 그래서 수집 내용을 바꿀 때 인스턴스를 다시 만들 필요가 없다.
    
- **Prometheus**
    
    시계열 지표를 저장하고 PromQL로 질의하는 모니터링 시스템. 지표는 `이름{라벨=값,...} 값 @시각` 형태다. 원래는 서버가 대상을 주기적으로 긁어 오는(pull/scrape) 방식이고, 이번 구성에서는 Alloy가 긁은 값을 Grafana Cloud에 `remote_write`로 밀어 넣었다(push). 지표 타입은 계속 증가하는 **카운터**(`rate()`로 초당 증가율을 본다), 오르내리는 **게이지**, 값의 분포를 버킷별 개수로 저장하는 **히스토그램**이 있다.
    
- **`histogram_quantile`**
    
    히스토그램 버킷(`_bucket{le="..."}`)으로 백분위수(p50/p95/p99)를 **추정**하는 PromQL 함수. 순서는 `rate()`(초당 증가율) → `sum by (le)`(여러 인스턴스의 같은 버킷 합치기) → `histogram_quantile(0.95, ...)`다. 백분위수는 평균을 낼 수 없지만(A의 p95와 B의 p95의 평균 ≠ 전체 p95), 버킷 개수는 더할 수 있어서 합친 다음에 계산하면 전체 p95가 나온다. 버킷 경계 사이는 선형 보간하므로, 원하는 정확도가 필요한 구간(SLO 경계 근처)에 버킷을 촘촘하게 둬야 한다. 평균은 소수의 매우 느린 요청을 가리기 때문에(99건 100ms + 1건 8s → 평균 179ms, p99 8s) 지연은 백분위수로 본다.
    
- **카디널리티 (Cardinality)**
    
    지표 하나가 만드는 **시계열의 개수** = 라벨 값 조합의 수. `http_requests_total{method, route, status, instance}`라면 메서드 × 경로 × 상태코드 × 인스턴스만큼 시계열이 생긴다. 히스토그램은 여기에 버킷 수가 더 곱해진다. 회원 ID, 요청 ID, 원본 URL(`/members/1`, `/members/2`...)처럼 값이 끝없이 늘어나는 것을 라벨로 쓰면 시계열이 폭발해 저장 비용과 질의 속도가 무너진다. 그래서 경로 라벨에는 실제 URL 대신 **라우트 패턴**(`/members/{memberId}`)을 쓰고, 개별 요청 정보는 로그나 트레이스로 본다.
    
- **SLI / SLO**
    
    **SLI**(Service Level Indicator)는 사용자가 느끼는 품질을 재는 **지표**다(예: 5xx가 아닌 요청 비율, 응답 시간 p95). **SLO**(Service Level Objective)는 그 SLI에 거는 **목표**다(예: "30일 동안 요청의 99.9%가 성공", "p95 < 300ms"). SLO를 넘지 않는 만큼의 실패는 **에러 버짓**으로 허용되고, 버짓이 바닥나면 기능 배포보다 안정화를 먼저 한다. SLA는 SLO를 어겼을 때의 보상까지 포함한 고객과의 계약이다. 알림은 원인(CPU 높음)이 아니라 **SLI가 SLO를 위협할 때** 울리게 거는 것이 좋다.
    

---

## 📢 학습 후기

> 아래는 초안이다. 내 말로 다시 다듬는다.

1주차가 "배포 중에 끊기지 않게" 만드는 주였다면, 이번 주는 **"지금 서비스가 어떤 상태인지 숫자로 보는"** 주였다. 처음에는 Grafana Cloud, Alloy, Fleet Management, Access Policy처럼 처음 보는 화면과 용어가 많았다. 어디서 무엇을 복사해야 하는지 찾는 것부터 쉽지 않았다. 터미널을 PowerShell과 Git Bash 중 어디서 여는지, 명령을 내 PC와 EC2 중 어디서 실행하는지 같은 기본적인 부분에서도 여러 번 막혔다.

가장 기억에 남는 것은 **한계 측정 결과를 해석한 과정**이다. 800 rps에서 p95가 1초를 넘었을 때는 당연히 CPU나 DB가 바빠서라고 생각했다. 그런데 지표를 같이 놓고 보니 EC2 CPU는 절반도 안 썼고, DB에서 실제로 실행 중인 쿼리도 몇 개뿐이었다. 원인은 앱의 **커넥션 풀(인스턴스당 10개)**이 가득 차서 요청들이 커넥션 차례를 기다리는 것이었다. "느리다"는 현상 하나에도 원인 후보가 여러 개이고, 추측이 아니라 **지표로 하나씩 지워 가야** 한다는 걸 체감했다. 이번 주 목표인 "내 서비스의 한계와 그 원인을 숫자로 말한다"를 실제로 해 본 것 같다.

또 하나 배운 점은 **"설정했다"와 "동작한다"는 다르다**는 것이다. mysql 파이프라인은 테스트를 통과하고 로드도 성공했는데 내용이 앱 파이프라인이었다. 워크북의 알림 쿼리는 값 범위상 절대 울릴 수 없는 조건이었다. 둘 다 에러 없이 조용히 실패하는 종류였다. 그래서 `up` 개수를 세어 보고, 부하를 다시 걸어 메일이 실제로 오는 것까지 확인했다. 같은 시점에도 클라이언트가 잰 p95(1.45초)와 서버 지표의 p95(1.13초)가 달랐다. 그래서 "어디서 잰 숫자인가"도 함께 봐야 한다는 걸 알게 됐다.

아직 완벽하게 이해하지 못한 부분도 있다. `histogram_quantile`이 버킷 사이를 어떻게 보간하는지, SLO를 기준으로 한 burn rate 알림을 어떻게 설계하는지는 더 공부가 필요하다. 3주차에서는 이번에 찾은 커넥션 풀 병목을 실제로 개선해 보고, 숫자가 어떻게 바뀌는지 확인해 보려고 한다.
