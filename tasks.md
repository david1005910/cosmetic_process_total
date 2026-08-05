# Tasks: V-STAR 라인 상위 소프트웨어 플랫폼

**Feature**: 001-vstar-mes-platform
**Input**: spec.md, plan.md, research.md, data-model.md, contracts/

**표기**
- `[P]` — 병렬 실행 가능 (다른 파일, 의존성 없음)
- `[G]` — 게이트 태스크. 통과 전 다음 Phase 진입 금지
- 각 태스크에 파일 경로 명시

---

## Phase 0 — 태그 인터페이스 확정 (1주) 🔴

계약 제5조 1단계 안에 완료. 이후 태그 추가는 제어반 재작업 비용.

- [ ] **T001** `TagCatalog.java` 초안을 표 형식으로 내보내는 CLI 작성
      → `edge-gateway/src/main/java/kr/bruin/vstar/edge/TagCatalog.java`
      (`toInterfaceSpec()` 구현 완료, 실행 진입점만 추가)
- [ ] **T002** 제어반 업체 검토회의 1차 — 태그 노출 가능 여부 확인
      → `docs/tag-interface-spec.md` 갱신
- [ ] **T003** UNIT_TRIGGERED 래치 방식 합의 (인덱스 완료 트리거 + 값 유지)
- [ ] **T004** NC-7 확정: ST02 압입 파형 아날로그 취득 가능 여부
- [ ] **T005** NC-11 확정: 블리스터 팩 ID 부여 주체 (PLC / MES)
- [ ] **T006** NC-12 확정: 개체 일련번호 shift register PLC 관리 가능 여부
- [ ] **T007** ST04.ExitTimestamp / ST05.EntryTimestamp 노출 확정 (★★ 최우선)
- [ ] **T008** OPC UA 보안 정책·세션 수 협의
- [ ] **T009 [G]** 태그 목록 확인 서명 취득
      → `contracts/opcua-tag-interface.md` §5 체크박스 전체 완료

---

## Phase 1 — 수집 파이프라인 (3주)

설비 2단계(부품 가공) 병행. 실설비 없이 시뮬레이터로 검증한다.

### 인프라

- [ ] **T010 [P]** Docker Compose 스캐폴드 → `docker-compose.yml`
- [ ] **T011 [P]** TimescaleDB + pgvector 스키마 → `db/schema.sql`
- [ ] **T012 [P]** Flyway 마이그레이션 초기화 → `db/migrations/V1__init.sql`
- [ ] **T013** 하이퍼테이블·연속집계·압축 정책 적용 및 검증
- [ ] **T014 [P]** Redpanda 토픽 생성 스크립트 → `scripts/create-topics.sh`

### 시뮬레이터 (실설비 대체)

- [ ] **T015** OPC UA 서버 시뮬레이터 — Milo 서버로 TagCatalog 전 태그 노출
      → `tools/plc-simulator/`
- [ ] **T016** 택트 6초 개체 생성 + 인덱스 트리거 토글
- [ ] **T017** 시나리오 주입: 캡 재밍, 미세정지, 분주 드리프트, 온도 상승
- [ ] **T018** 재기동 시 버퍼 체류 시나리오 (P3 검증용)

### Edge Gateway

- [ ] **T019** Spring Boot 스캐폴드 + Milo 클라이언트 설정
      → `edge-gateway/src/main/java/kr/bruin/vstar/edge/OpcUaConfig.java`
- [ ] **T020** `OpcUaCollector` — POLL 배치 수집 (같은 주기 태그 단일 read)
- [ ] **T021** `OpcUaCollector` — SUBSCRIBE 등록 (큐 사이즈 20, 다발 알람 대비)
- [ ] **T022** `OpcUaCollector` — UNIT_TRIGGERED 스냅샷 (★ 핵심)
- [ ] **T023** `OpcUaCollector` — WAVEFORM 링버퍼 읽기 (정상 10:1, NG 전수)
- [ ] **T024 [P]** `TagPublisher` — Kafka 발행 (토픽 4종)
      → `edge-gateway/.../TagPublisher.java`
- [ ] **T025 [P]** `LocalSpillBuffer` — 파일 기반 스필 + drain
      → `edge-gateway/.../LocalSpillBuffer.java`
- [ ] **T026** PLC 소스 타임스탬프 우선 적용 및 폴백 처리
- [ ] **T027** 재연결 로직 (30초 백오프, 구독 재등록)

### 적재

- [ ] **T028** Kafka → TimescaleDB 컨슈머 (tag_sample)
      → `mes-core/src/main/java/kr/bruin/vstar/mes/ingest/TagSampleConsumer.java`
- [ ] **T029** 배치 삽입 최적화 (COPY 또는 batch insert, 45 rec/s 여유 확보)

### 검증

- [ ] **T030 [P]** Testcontainers 기반 통합 테스트 환경
- [ ] **T031 [G]** **AC-3 검증** — Kafka 10분 강제 중단 후 재개, 레코드 손실 0건
- [ ] **T032** 부하 테스트 — 45 rec/s 24시간 연속, 메모리 누수 없음

---

## Phase 2 — MES Core (4주)

설비 3단계(조립) 병행.

### 도메인

- [ ] **T033 [P]** 엔티티 정의 → `mes-core/.../domain/Entities.java`
- [ ] **T034 [P]** 상태 전이 검증기 (역방향 금지, REJECTED 종료)
      → `mes-core/.../domain/UnitStateMachine.java`
- [ ] **T035 [P]** DB RULE 적용 (recipe/sat_evaluation UPDATE·DELETE 차단)

### 개체 조립

- [ ] **T036** `UnitAssembler` — unit.snapshot → CartridgeUnit 생성/전이
      → `mes-core/.../ingest/UnitAssembler.java`
- [ ] **T037** `GenealogyBinder` — 자재 스캔 이력 기반 4종 로트 바인딩
      → `mes-core/.../ingest/GenealogyBinder.java`
- [ ] **T038** 멱등성 — `(unit_id, station)` 유니크, 재전송 무해 처리
- [ ] **T039** PlasmaTreatment 저장 + `computeDose()` 호출
- [ ] **T040** ★ DispenseMeasurement 저장 **전** `PlasmaWettabilityService.annotate()` 호출
      → 순서가 뒤바뀌면 젖음성 필드가 비게 됨
- [ ] **T041** ST07 도달 시 BlisterPack 바인딩 + 완제품 로트 확정

### 서비스

- [ ] **T042** `PlasmaWettabilityService` — θ(t) 모델, annotate, purge 판정
      → `mes-core/.../service/PlasmaWettabilityService.java`
- [ ] **T043** `SatAndSpcService` — 채널별 SPC, ANOVA, 드리프트 검출
      → `mes-core/.../service/SatAndSpcService.java`
- [ ] **T044** `SatAndSpcService` — SAT 판정 (제외 사유 설정 외부화)
- [ ] **T045 [P]** `RecipeService` — 버전 발행, 승인 워크플로, 다운로드 게이트
- [ ] **T046 [P]** `TraceabilityService` — 개체·로트·블리스터 역추적
- [ ] **T047 [P]** `OeeService` — 가동률·성능·양품률, 미세정지 집계
- [ ] **T048** `RecipeDownloader` — 유일한 설비 쓰기 경로, APPROVED만 허용
      → `edge-gateway/.../RecipeDownloader.java`

### API

- [ ] **T049 [P]** `/trace/*` 컨트롤러 → `mes-core/.../api/TraceController.java`
- [ ] **T050 [P]** `/spc/*` 컨트롤러 (채널별 독립 반환)
- [ ] **T051 [P]** `/recipes/*` 컨트롤러
- [ ] **T052 [P]** `/oee`, `/downtime` 컨트롤러
- [ ] **T053 [P]** `/sat/evaluate` 컨트롤러
- [ ] **T054** 오류 규약 통일 (error/message/traceId)

### 배치

- [ ] **T055** Spring Batch — 일일 집계, 로트 소진 대사
- [ ] **T056** Quartz — 야간 리포트 생성

### 검증

- [ ] **T057 [G]** **AC-1** 계보 무결성 — 표본 100개체 전 필드 충족
- [ ] **T058 [G]** **AC-4** 경과시간 계측률 99% 이상
- [ ] **T059 [G]** **AC-7** 감사추적 — UPDATE/DELETE 시도가 DB에서 차단
- [ ] **T060** **AC-8** 채널 독립성 — SPC 응답에 5채널 개별 통계

---

## Phase 3 — 대시보드 + SAT (3주) 🔴 FAT 이전 필수

FAT 검수에서 이 화면으로 숫자를 제시한다.

- [ ] **T061** Next.js 14 스캐폴드 + API 프록시 라우트
- [ ] **T062** ★ `LineBoard.tsx` — 공정 스파인 + 경과시간 계기 + 진단 카드
      → `dashboard/app/LineBoard.tsx`
- [ ] **T063** SSE 연결·재연결 처리
- [ ] **T064 [P]** `trace/` — 로트 역추적 화면
- [ ] **T065 [P]** `spc/` — 채널별 관리도 (5개 독립 차트)
- [ ] **T066 [P]** `recipe/` — 승인 워크플로 화면
- [ ] **T067** `sat/` — 판정 실행 + 리포트 미리보기
- [ ] **T068** SAT 리포트 PDF 발행 (측정구간·제외사유·분모분자·정지이력 전체)
- [ ] **T069 [P]** Grafana 데이터소스 + 기본 대시보드 프로비저닝
- [ ] **T070** 3m 가독성 검증 (실제 벽걸이 모니터 시연)
- [ ] **T071 [G]** **AC-2** 역추적 P95 < 5초 (30일 데이터 기준)
- [ ] **T072 [G]** **AC-9** SAT 재현성 — 동일 구간·설정 재계산 시 완전 일치
- [ ] **T073 [G]** **AC-10** 설비 독립성 — 상위 스택 전체 정지 상태에서 생산 지속
- [ ] **T074 [G]** FAT 시연 리허설

---

## Phase 4 — 예측 모델 (4주)

SAT 이후 실데이터 축적 시작. 전 모델에 폴백 내장 (FR-7.6).

- [ ] **T075** FastAPI 스캐폴드 → `prediction-service/app/main.py`
- [ ] **T076** ★ `features.py` — 64dim 윈도우 벡터 (순서 고정 규약 문서화)
- [ ] **T077** 정규화 통계 산출·캐싱 (z-score + 클리핑)
- [ ] **T078 [P]** `P1 DispenseDriftPredictor` — EWMA 통계 폴백
- [ ] **T079 [P]** `P2 CapFeederJamPredictor` — 열화계수 폴백
- [ ] **T080 [P]** `P3 WettabilityPredictor` — 물리 모델 (잠정 파라미터)
- [ ] **T081 [P]** `P4 TactAnomalyPredictor` — 달성가능 생산량 + 병목 지목
- [ ] **T082** 30초 사이클 루프 + SSE 푸시
- [ ] **T083** 5분 사이클 `backfill_outcomes` — 자동 라벨링
- [ ] **T084 [G]** **AC-5** 모든 예측 응답에 drivers ≥ 1, recommendation 비어있지 않음
- [ ] **T085** 데이터 60일 축적 후 P1 LightGBM 학습 → 폴백 대체
- [ ] **T086** P2 Weibull AFT 학습 (lifelines) → 폴백 대체

---

## Phase 5 — 캘리브레이션 + 실계측 RAG (4주)

양산 데이터 2개월 축적 후.

### 젖음성 캘리브레이션

- [ ] **T087** 오프라인 접촉각 측정 계획 수립 (0/1/5/15/30/60분 × 3~5 dose 수준)
- [ ] **T088** θ₀(dose) 회귀 피팅 → a, b, c 확정
- [ ] **T089** τ 피팅 → `POST /calibrate/wettability`
- [ ] **T090** ★ 역방향 검증 — 추정 θ vs pump-vision gap 상관
      → `GET /validate/wettability`, correlation > 0.3 목표
- [ ] **T091** 임계 접촉각 확정 → `Recipe.maxPlasmaToDispenseMs` 재산출
- [ ] **T092 [G]** 젖음성 플래그 유효성 검정 (p < 0.05)

### RAG

- [ ] **T093 [P]** 계측 인덱스 — `measurement_window` HNSW 인덱스 구축
- [ ] **T094 [P]** 사건 인덱스 — 정지 이력 + 작업자 코멘트 임베딩
- [ ] **T095 [P]** 지식 인덱스 — 매뉴얼·SOP·계약사양·물성표 청킹 및 임베딩
- [ ] **T096** `MeasurementRetriever` — 동일 레시피 한정, t-30min 이전만
- [ ] **T097** `empirical_risk` — 유사도 가중 사후확률
- [ ] **T098** `IncidentRetriever` — 하이브리드 0.6/0.4
- [ ] **T099** `DiagnosisComposer` — 진단 카드 합성
- [ ] **T100** 신뢰도 규칙 (high/medium/low) 적용
- [ ] **T101** LLM 연동 (선택) + 시스템 프롬프트 규칙
- [ ] **T102 [G]** **AC-6** LLM 비활성 상태에서 수치·근거 정상 표시
- [ ] **T103 [G]** LLM 회귀 테스트 — 응답에 새 숫자 등장 시 실패 (원칙 IV)
- [ ] **T104** 작업자 코멘트 입력 UX 개선 (RAG 품질의 원천)

---

## 병렬 실행 예시

```
# Phase 1 인프라 — 서로 다른 파일, 동시 진행 가능
T010 docker-compose.yml
T011 db/schema.sql
T012 db/migrations/V1__init.sql
T014 scripts/create-topics.sh

# Phase 2 API 컨트롤러 — 각각 독립 파일
T049 api/TraceController.java
T050 api/SpcController.java
T051 api/RecipeController.java
T052 api/OeeController.java
T053 api/SatController.java

# Phase 4 예측 모델 — predictors.py 내 독립 클래스
T078 DispenseDriftPredictor
T079 CapFeederJamPredictor
T080 WettabilityPredictor
T081 TactAnomalyPredictor
```

---

## 의존 관계 요약

```
T009 [G] ──→ Phase 1 전체
T022 (UNIT_TRIGGERED) ──→ T036 (UnitAssembler) ──→ T037 (계보)
T042 (Wettability) ──→ T040 (annotate 호출 순서)
T076 (features) ──→ T078~T081 (전 예측 모델)
T083 (자동 라벨링) ──→ T096 (RAG 검색, 결과 확정 구간만)
T089 (τ 피팅) ──→ T090 (역검증) ──→ T091 (임계값) ──→ T092 [G]
Phase 3 [G] ──→ FAT
Phase 4 ──→ SAT 이후 (실데이터 필요)
```

---

## 진행 현황

| Phase | 태스크 | 완료 | 게이트 |
|---|---|---|---|
| 0 — 태그 확정 | T001~T009 | 0/9 | T009 ☐ |
| 1 — 수집 | T010~T032 | 0/23 | T031 ☐ |
| 2 — MES Core | T033~T060 | 0/28 | T057·T058·T059 ☐ |
| 3 — 대시보드/SAT | T061~T074 | 0/14 | T071·T072·T073·T074 ☐ |
| 4 — 예측 | T075~T086 | 0/12 | T084 ☐ |
| 5 — 캘리브레이션/RAG | T087~T104 | 0/18 | T092·T102·T103 ☐ |
| **합계** | **104** | **0** | |

**NEEDS CLARIFICATION 해소**: 0 / 12
