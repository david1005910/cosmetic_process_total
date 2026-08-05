# V-STAR MES Platform

V-STAR 카트리지 조립 자동화 라인(㈜라피부 ↔ Bruin)의 상위 소프트웨어.
개체 단위 계보 추적, 채널별 SPC, SAT 판정, 실계측 RAG 기반 예측 진단.

**spec-kit** 방법론으로 관리한다: constitution → specify → plan → tasks → implement

```bash
cp .env.example .env
make up && make topics && make seed-knowledge
open http://localhost:3000
```

실설비 없이 시뮬레이터로 전 계층이 돈다. `make verify`로 인수기준 10건을 자동 검증한다.

---

## 리포지토리 구조

```
vstar/
├── .specify/memory/constitution.md   ← 10원칙. 다른 모든 문서보다 우선한다
├── specs/001-vstar-mes-platform/
│   ├── spec.md          FR 9영역 · AC 10건 · 미해결 12건
│   ├── plan.md          스택 · Phase 0~5 · 리스크 · Constitution Check
│   ├── research.md      ADR 12건 (기각 대안 포함)
│   ├── data-model.md    엔티티 · 상태전이 · 불변식 · 보존정책
│   ├── contracts/       MES API · 예측 API · ★OPC UA 태그 인터페이스
│   ├── quickstart.md    기동 + AC 검증 절차
│   └── tasks.md         T001~T104 · Phase 게이트 12개
│
├── edge-gateway/        L1  Java 17 · Spring Boot · Eclipse Milo
├── mes-core/            L2  Java 17 · Spring Boot · JPA · Flyway
├── prediction-service/  L3  Python 3.11 · FastAPI · LightGBM · lifelines
├── dashboard/           L4  Next.js 14 · TypeScript
├── db/                  PostgreSQL 16 + TimescaleDB + pgvector
├── tools/plc-simulator/ 실설비 대체 OPC UA 서버
└── scripts/             토픽 생성 · 인수기준 자동 검증
```

---

## 아키텍처

```
L4  Next.js 14        라인보드(상시표출) · 채널SPC · 로트추적 · SAT판정
      ↕ REST + SSE   (브라우저는 상위 서비스를 직접 호출하지 않는다)
L3  FastAPI           P1~P4 예측 + 실계측 RAG 3중 인덱스
      ↕ SQL
L2  Spring Boot       개체 조립 · 계보 봉인 · 레시피 · OEE · SAT 판정
      ↕ Kafka        PostgreSQL + TimescaleDB + pgvector
L1  Spring Boot       OPC UA 수집 · 개체 스냅샷 · 스필 버퍼
      ↕ OPC UA
L0  PLC + 서보        실시간 제어 ← Java 절대 금지 (원칙 I)
```

---

## 세 가지 설계 핵심

### 1. 개체 단위 계보 — 인덱스 트리거 동기 수집

택트 6초 라인에서 ST02 압입력과 ST05 분주량을 각각 폴링하면, 같은 시각에 읽어도
**서로 다른 개체의 값**이다. 스테이션 간 물리적 거리만큼 시차가 있기 때문이다.

PLC가 인덱스 완료 시점에 각 스테이션 값을 래치하고, Edge Gateway가 그것을 통으로
읽는다(`OpcUaCollector.onIndexDone`). 이 방식이 아니면 개체 귀속이 추정이 되고,
감사 대응이 불가능해진다.

결과: 회수 신고 시 "어느 블리스터의 몇 번 포켓"까지 5초 안에 나온다.

### 2. 플라즈마 젖음성 물리 모델

ST04에서 얻은 표면 친수성은 시간에 따라 되돌아간다. 정상 가동 시 ST04→ST05는
약 11초지만, 하류 미세정지로 버퍼에 3분 대기한 개체는 분주 시점의 표면 상태가
전혀 다르다. 젖음성이 나쁘면 액이 벽면에 남아 실충전량이 부족해지고, 메니스커스가
틀어져 액위 비전 판정도 흔들린다.

```
θ(t) = θ∞ − (θ∞ − θ₀)·exp(−t/τ)      θ₀ = a − b·ln(1 + dose/c)
```

개체별 `plasma_to_dispense_ms`를 계측해 θ를 추정하고, 임계 초과 개체를 재기동 시
배출한다(`PlasmaWettabilityService`).

**검증은 역방향으로 한다.** 접촉각을 라인에서 못 재므로, 추정 θ가 높은 개체군의
실제 pump-vision gap이 유의하게 큰지를 확인하고(`GET /validate/wettability`),
그 회귀선에서 임계값을 뽑는다. 이 검증이 없으면 P3는 검증 불가능한 가정으로 남는다.

계측하지 않으면 "재기동 직후 불량이 몰린다"가 영원히 원인 미상으로 남는다.

### 3. 실계측 RAG — 문서가 아니라 과거 계측 구간을 검색

```
현재 30초 윈도우 → 64차원 벡터 → pgvector 유사 구간 K개 검색
  → 그 구간들의 t+30분 실제 결과 → 경험적 사후확률
  → 사건 인덱스에서 조치 이력 → 지식 인덱스에서 SOP
  → 근거를 명시한 진단 카드
```

라벨은 `backfill_outcomes` 배치가 자동 생성한다. 수동 라벨링은 현장에서 첫 달만
하고 반드시 중단된다(ADR-010).

**LLM은 숫자를 만들지 않는다**(원칙 IV). 확률·수치는 전부 모델과 SQL에서 나오고,
LLM은 근거를 엮어 문장으로 만드는 역할만 한다. `assert_no_invented_numbers`가
회귀 테스트로 이것을 강제한다. LLM이 없거나 죽어도 템플릿 폴백으로 동일 정보가 나간다.

---

## 지금 당장 해야 할 것

### 🔴 1. 태그 인터페이스 확정 (Phase 0, T001~T009)

계약 제5조 1단계(상세설계 승인, 3주) **안에** 끝나야 한다. 이후에는 제어반 재작업
비용이 붙는다.

```bash
make tag-spec    # docs/tag-interface-spec.md 생성 → 제어반 업체 전달
```

없으면 핵심 기능이 통째로 불가능한 태그:

| 태그 | 없을 때 |
|---|---|
| `ST04.ExitTimestamp` + `ST05.EntryTimestamp` | 젖음성 모델(P3) 전체 불가 |
| `LINE.IndexDoneTrigger` | 개체 단위 계보 성립 불가 |
| `ST06.Feeder3FeedRate` | 재밍 예측(P2)이 사후 통보로 전락 |
| `ST02.CurveBuffer` | 압입 형상 변화 조기검출 불가 |

### 🔴 2. 계약 부속서 합의 (NC-2 ~ NC-5)

계약 제6조가 잔금을 미확정 수치에 걸어두고 있다. 네 가지를 서면으로 정해야 한다.

| 항목 | 필요 합의 |
|---|---|
| 98.7%가 무엇인지 | 가동률 / 양품률 / OEE 중 택1 |
| 측정 구간 | 권장 연속 4시간 |
| 워밍업 제외 | 권장 첫 30분 |
| 분모 제외 사유 | 발주사 귀책(유틸리티·자재) + 계획정지 |

판정식은 코드에 박지 않고 설정으로 뺐다(`SatProperties`). 판정 스냅샷에 사용된
설정값을 통째로 기록하므로, SAT 현장에서 "그 숫자가 어떻게 나왔냐"에 답할 수 있다.

**택트 문제도 같이 정리해야 한다.** 6.0초 × 600개 = 정확히 3,600초로 여유가 0%다.
가동률 92%를 가정하면 필요 택트는 5.52초. 설계 택트 5.4~5.5초를 승인도 단계에서
합의하지 않으면 SAT에서 600 ea/hr를 구조적으로 못 채운다. 시뮬레이터 기본값과
레시피 기본값을 5,400ms로 둔 이유다.

### ⚠️ 3. 범위 분리

계약 제7조에 따라 **이 플랫폼 전체가 기본 장비 계약 범위 밖**이다. 별도 SOW로
발행하되, OPC UA 태그 노출만은 기본 계약에 포함시킨다.

---

## 개발

```bash
make up              # 전체 기동
make sim             # 시뮬레이터만
make verify          # 인수기준 AC-1~AC-10 자동 검증
make db-shell        # psql
make tag-spec        # 태그 명세 생성
make logs
```

**고장 시나리오 주입** — 정상 데이터만으로는 예측도 RAG도 검증할 수 없다.

```bash
# 캡 재밍 (P2): 공급률이 서서히 떨어진 뒤 정지
curl -X POST localhost:4841/scenario -d '{"type":"cap_jam","atMinute":40}'

# 분주 드리프트 (P1): 3채널 + 용액 온도 상승 동반
curl -X POST localhost:4841/scenario \
  -d '{"type":"dispense_drift","channel":3,"ratePerMin":0.0015}'

# ★ 버퍼 체류 (P3): 하류 3분 정지 → 재기동 시 젖음성 열화
curl -X POST localhost:4841/scenario \
  -d '{"type":"downstream_stop","minutes":3}'

# RF 정합 불량 (처리 미달)
curl -X POST localhost:4841/scenario -d '{"type":"plasma_mismatch"}'
```

**실설비 전환**: `docker compose stop plc-simulator` 후 `.env`의 `OPCUA_ENDPOINT`만
바꾼다. 코드 변경은 없다.

---

## 기여 규칙

1. 코드를 쓰기 전에 `tasks.md`에서 태스크 번호를 확인한다
2. Constitution Check 10항목을 통과하는지 확인한다
3. 원칙을 어겨야 한다면 `plan.md`의 Complexity Tracking에 사유를 기록한다
4. 게이트 태스크 `[G]`를 통과하지 않고 다음 Phase로 넘어가지 않는다
5. `features.py`의 `FEATURE_NAMES` 순서를 바꾸면 반드시 재인덱싱한다
   (`python -m app.training.reindex`)

특히 자주 깨지는 지점: `UnitAssembler.handleSt05`에서 `wettability.annotate()`는
반드시 `dispense.save()` **이전**에 호출해야 한다. 순서가 바뀌면 젖음성 필드가
전부 NULL이 되고 P3와 AC-4가 통째로 무너진다.

---

## 현황

| Phase | 태스크 | 구현 | 게이트 |
|---|---|---|---|
| 0 — 태그 확정 | T001~T009 | T001 완료 (`make tag-spec`) | T009 ☐ 서명 대기 |
| 1 — 수집 파이프라인 | T010~T032 | 코드 완료, 검증 대기 | T031 ☐ |
| 2 — MES Core | T033~T060 | 코드 완료, 검증 대기 | T057·T058·T059 ☐ |
| 3 — 대시보드/SAT | T061~T074 | 코드 완료, FAT 시연 대기 | T071~T074 ☐ |
| 4 — 예측 모델 | T075~T086 | 폴백 완료, 학습은 데이터 축적 후 | T084 ☐ |
| 5 — 캘리브레이션/RAG | T087~T104 | RAG 완료, 캘리브레이션 대기 | T092·T102·T103 ☐ |

**NEEDS CLARIFICATION**: 0 / 12 해소 — 승인도 협의 및 계약 부속서 대기
