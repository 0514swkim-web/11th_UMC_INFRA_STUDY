#!/usr/bin/env bash
# 2주차 6장 한계 측정 — 워크북 6.1 절차를 그대로 단계마다 반복한다.
#   1) 단계 전용 회원 생성 + 로그인 (평점 (회원, 영화) 유니크 → 같은 회원 재사용 시 409)
#   2) 부하 전에 한 건을 손으로 보내 201 확인
#   3) 워크북 시나리오에서 rps 만 바꿔 40초 측정 → 결과 저장
# 사용:  bash w2-limit.sh 200 400 600 800      (zero-downtime-lab 이 localhost:9376 에 떠 있어야 함)
set -euo pipefail
source /c/Dev/umc-infra-study/notes/run/vars.sh >/dev/null
OUT=/c/Dev/umc-infra-study/notes/run/w2; mkdir -p "$OUT"; cd "$OUT"
LAB=${LAB:-http://localhost:9376}; TAG=${TAG:-}
json() { python -I -c "import json,sys; d=json.load(sys.stdin.buffer); print($1)"; }

for RPS in "$@"; do
  echo "================ ${RPS} rps ================"
  R=$(head -c 200 /dev/urandom | tr -dc a-z0-9 | head -c 5)
  EMAIL="lt${RPS}-${R}@test.local"; NICK="lt${RPS}${R}"; PW='Test1234!'

  # 1) 단계 전용 회원
  curl -s -o /dev/null -w "signup [%{http_code}]\n" -X POST "http://$ALB/members" \
    -H 'Content-Type: application/json' \
    -d "{\"email\":\"$EMAIL\",\"password\":\"$PW\",\"nickname\":\"$NICK\"}"
  TOK=$(curl -s -X POST "http://$ALB/auth/login" -H 'Content-Type: application/json' \
    -d "{\"email\":\"$EMAIL\",\"password\":\"$PW\"}" | json "d['result']['accessToken']")

  # 2) 손으로 한 건 → 201 확인 (부하는 movieId 1부터 쓰므로 겹치지 않게 큰 번호 사용)
  CODE=$(curl -s -o /dev/null -w '%{http_code}' -X POST "http://$ALB/movie-records" \
    -H 'Content-Type: application/json' -H "Authorization: Bearer $TOK" \
    -d '{"movieId": 999999999, "score": 5, "comment": "t", "addToFavorites": true}')
  echo "manual POST /movie-records [$CODE]"
  [ "$CODE" = 201 ] || { echo "201 이 아니라 중단"; exit 1; }

  # 3) 워크북 시나리오 (rps 만 변경)
  cat > "scenario-${RPS}${TAG}.json" <<JSON
{
  "name": "한계 측정 ${RPS}rps",
  "target": {
    "url": "http://${ALB}/movie-records",
    "method": "POST",
    "headers": { "Content-Type": "application/json", "Authorization": "Bearer ${TOK}" },
    "body": "{\"movieId\": {{counter}}, \"score\": 5, \"comment\": \"lab\", \"addToFavorites\": true}",
    "timeoutMs": 5000
  },
  "success": { "statusCodes": [200, 201] },
  "load": { "rps": ${RPS}, "durationSec": ${DUR:-40} },
  "analysis": { "slowThresholdMs": 1000, "baselineSec": 8, "minConsecutiveFailures": 3 }
}
JSON
  START=$(date '+%H:%M:%S')
  RUN=$(curl -s -X POST "$LAB/api/runs" -H 'Content-Type: application/json' \
    --data-binary "@scenario-${RPS}${TAG}.json" | json "d['runId']")
  echo "run $RUN  start $START"
  until [ "$(curl -s "$LAB/api/runs/$RUN" | json "d['status']")" != running ]; do sleep 5; done
  curl -s "$LAB/api/runs/$RUN/export.json" > "result-${RPS}${TAG}.json"
  echo "end $(date '+%H:%M:%S')"
  json "f\"throughput {d['summary']['totals']['success']/${DUR:-40}:.1f}/s  p50 {d['summary']['percentiles']['p50']}ms  p95 {d['summary']['percentiles']['p95']}ms  fail {d['summary']['totals']['failure']} {d['summary']['totals']['byType']}\"" < "result-${RPS}${TAG}.json"
  echo "${RPS} ${START} $(date '+%H:%M:%S')" >> times${TAG}.txt

  # 다음 단계 전 60초 쉬기 (Grafana 그래프에서 단계가 구분되도록, DB·커넥션 회복)
  [ "$RPS" = "${@: -1}" ] || { echo "60초 대기..."; sleep 60; }
done
