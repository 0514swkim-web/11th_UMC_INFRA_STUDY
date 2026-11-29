# 2주차 — 관측 가능한 시스템 만들기 (실습 스크립트)

| 파일 | 내용 |
| --- | --- |
| `limit-test.sh` | 워크북 6.1 한계 측정 절차 자동화. 단계마다 **새 회원 + 토큰 → 한 건 손으로 보내 201 확인 → 같은 시나리오에서 rps만 바꿔 측정 → 결과 저장**. `DUR`(측정 초), `LAB`(측정 도구 주소), `TAG`(결과 파일 접미사)로 조절 |

```bash
bash limit-test.sh 200 400 600 800          # 6장: 단계별 40초
DUR=300 bash limit-test.sh 1000             # 7장: 알림 발동용 5분 부하
```

- 측정 도구는 [zero-downtime-lab](https://github.com/UMC-11th-Workbook-Infra/zero-downtime-lab) (`localhost:9376`)
- 앱 쪽 변경(지표 노출)은 `app/src/main/java/com/umc/movie/config/HttpMetricsFilter.java`
- 워크북 원문 스크립트(user-data, Alloy 파이프라인)는 저작권 때문에 레포에 넣지 않았다. 워크북과 다르게 한 부분은 [미션 기록](../docs/missions/week02.md)에 있다.
