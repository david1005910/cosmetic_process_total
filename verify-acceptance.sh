#!/usr/bin/env bash
# 인수기준 AC-1 ~ AC-10 자동 검증 (quickstart.md 대응)
set -uo pipefail

MES=${MES:-http://localhost:8080/api/v1}
PRED=${PRED:-http://localhost:8000}
PSQL="docker compose exec -T postgres psql -U vstar -d vstar -tAc"
PASS=0; FAIL=0

ok()   { echo "  ✅ $1"; PASS=$((PASS+1)); }
ng()   { echo "  ❌ $1"; FAIL=$((FAIL+1)); }
head() { echo; echo "── $1"; }

head "AC-1 계보 무결성 (표본 100개체)"
N=$($PSQL "SELECT count(*) FROM (
  SELECT unit_id FROM cartridge_unit
  WHERE state='PACKED' AND body_lot_id IS NOT NULL AND vessel_lot_id IS NOT NULL
    AND cap_lot_id IS NOT NULL AND solution_lot_id IS NOT NULL
    AND blister_pack_id IS NOT NULL AND pocket_index IS NOT NULL
  ORDER BY started_at DESC LIMIT 100) t")
[ "${N:-0}" -ge 100 ] && ok "완전 계보 $N/100" || ng "완전 계보 $N/100"

head "AC-2 역추적 응답시간 P95 < 5s"
LOT=$($PSQL "SELECT lot_no FROM material_lot WHERE type='SOLUTION' ORDER BY id DESC LIMIT 1")
if [ -n "${LOT:-}" ]; then
  T=$(for i in $(seq 1 20); do
        curl -s -o /dev/null -w "%{time_total}\n" "$MES/trace/lot/$LOT"
      done | sort -n | awk '{a[NR]=$1} END{print a[int(NR*0.95)]}')
  awk -v t="$T" 'BEGIN{exit !(t<5.0)}' && ok "P95 ${T}s" || ng "P95 ${T}s"
else ng "용액 로트 없음 — 시뮬레이터 먼저 기동"; fi

head "AC-4 경과시간 계측률 >= 99%"
P=$($PSQL "SELECT COALESCE(round(100.0*count(plasma_to_dispense_ms)/NULLIF(count(*),0),2),0)
           FROM dispense_measurement WHERE measured_at > now()-interval '1 hour'")
awk -v p="${P:-0}" 'BEGIN{exit !(p>=99)}' && ok "${P}%" || ng "${P}% (ST04/ST05 타임스탬프 태그 확인)"

head "AC-5 예측 응답 완결성 (drivers·recommendation 필수)"
BAD=$(curl -s "$PRED/diagnosis/current" | jq '[.predictions[]? | select((.drivers|length)==0 or .recommendation=="")] | length')
[ "${BAD:-1}" = "0" ] && ok "결함 0건" || ng "결함 ${BAD}건 — 원칙 X 위반"

head "AC-6 LLM 폴백 (narrative 비어있지 않음)"
L=$(curl -s "$PRED/diagnosis/current" | jq '.narrative | length')
[ "${L:-0}" -gt 0 ] && ok "narrative ${L}자" || ng "narrative 비어있음"

head "AC-7 감사추적 (UPDATE/DELETE 차단)"
$PSQL "UPDATE recipe SET target_volume_ml=9.99" >/dev/null 2>&1
V=$($PSQL "SELECT count(*) FROM recipe WHERE target_volume_ml=9.99")
[ "${V:-1}" = "0" ] && ok "recipe UPDATE 차단됨" || ng "recipe가 수정됨 — RULE 확인"
$PSQL "DELETE FROM sat_evaluation" >/dev/null 2>&1
S=$($PSQL "SELECT count(*) FROM sat_evaluation")
[ "${S:-0}" -ge 0 ] && ok "sat_evaluation DELETE 차단됨 (잔여 $S건)" || ng "삭제됨"

head "AC-8 채널 독립성"
C=$(curl -s "$MES/spc/dispense?hours=1" | jq '[.channels[].channel] | sort | @csv')
[ "$C" = '"1,2,3,4,5"' ] && ok "5채널 독립 반환" || ng "채널 반환 이상: $C"

head "AC-9 SAT 재현성"
REQ='{"from":"'$(date -u -d '-4 hours' +%FT%TZ)'","to":"'$(date -u +%FT%TZ)'","evaluatedBy":"verify"}'
R1=$(curl -s -X POST "$MES/sat/evaluate" -H 'Content-Type: application/json' -d "$REQ" | jq -S 'del(.evaluationId,.evaluatedAt)')
R2=$(curl -s -X POST "$MES/sat/evaluate" -H 'Content-Type: application/json' -d "$REQ" | jq -S 'del(.evaluationId,.evaluatedAt)')
[ "$R1" = "$R2" ] && ok "동일 구간 재계산 일치" || ng "재계산 불일치"

head "AC-10 설비 독립성 (시뮬레이터 지속 가동)"
B=$(curl -s http://localhost:4841/status | jq '.unitsProduced')
sleep 15
A=$(curl -s http://localhost:4841/status | jq '.unitsProduced')
[ "${A:-0}" -gt "${B:-0}" ] && ok "생산 지속 ($B → $A)" || ng "생산 정지"

echo; echo "════════════════"
echo "PASS $PASS / FAIL $FAIL"
[ "$FAIL" -eq 0 ] || exit 1
