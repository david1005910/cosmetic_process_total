"""
V-STAR PLC 시뮬레이터.

실설비 없이 Phase 1~4를 전부 검증하기 위한 OPC UA 서버.
TagCatalog의 모든 태그를 노출하고, 택트 6초로 개체를 생성하며,
인덱스 완료 트리거를 토글한다.

중요한 것은 "정상 동작"이 아니라 **고장 시나리오 재현**이다.
정상 데이터만으로는 예측 모델도, RAG도 검증할 수 없다.

시나리오
  cap_jam         볼피더③ 재밍 — 공급률이 서서히 떨어진 뒤 정지 (P2 검증)
  dispense_drift  특정 채널 분주량 드리프트 + 용액 온도 상승 (P1 검증)
  downstream_stop 하류 정지 → ST04 처리 개체가 버퍼에 체류 (P3 검증) ★
  plasma_mismatch RF 반사파 상승 → 처리 미달

    python simulator.py --tact 6000
    curl -X POST localhost:4841/scenario -d '{"type":"cap_jam","atMinute":40}'
"""

from __future__ import annotations

import argparse
import asyncio
import json
import math
import random
import time
from dataclasses import dataclass, field
from http.server import BaseHTTPRequestHandler, HTTPServer
from threading import Thread

from asyncua import Server, ua

NS_URI = "urn:bruin:vstar:plc"

# ── 공정 상수 (계약서 기준) ──
TARGET_VOLUME = 2.500
TOLERANCE = 0.050
CONTRACT_TACT_MS = 6000

# ST04 → ST05 는 2 스테이션 = 택트 × 2
STATIONS_BETWEEN_PLASMA_AND_DISPENSE = 2


@dataclass
class State:
    """시뮬레이터 내부 상태. 시나리오가 이 값들을 흔든다."""
    running: bool = True
    units_produced: int = 0
    good_units: int = 0
    total_units: int = 0
    tact_ms: int = 5400

    # 피더
    f1_rate: float = 620.0
    f3_rate: float = 620.0
    f3_starved_ms: float = 0.0
    f1_starved_ms: float = 0.0
    f3_jam: bool = False

    # 플라즈마
    rf_forward: float = 320.0
    rf_reflected: float = 18.0
    plasma_exposure_ms: int = 1800

    # 분주
    channel_bias: dict[int, float] = field(
        default_factory=lambda: {1: 0.0, 2: 0.002, 3: -0.001, 4: 0.003, 5: -0.002})
    channel_drift: dict[int, float] = field(
        default_factory=lambda: {c: 0.0 for c in range(1, 6)})
    solution_temp: float = 24.5
    tank_level: float = 88.0

    # 라인
    line_state: int = 1              # 0=STOP 1=RUN 2=IDLE 3=ALARM 4=SETUP
    stop_reason: int = 0
    stop_until: float = 0.0

    # ★ 버퍼 체류 — P3 검증의 핵심
    # 정지가 걸리면 ST04를 통과한 개체가 여기 쌓이고, 재기동 시
    # 실제보다 오래 경과한 상태로 분주된다.
    plasma_buffer: list[float] = field(default_factory=list)

    scenarios: list[dict] = field(default_factory=list)
    started_at: float = field(default_factory=time.time)


STATE = State()


# ══════════════════════ 시나리오 ══════════════════════

def apply_scenarios(elapsed_min: float) -> None:
    for sc in STATE.scenarios:
        if sc.get("done"):
            continue
        at = sc.get("atMinute", 0)
        if elapsed_min < at:
            continue

        t = sc["type"]
        since = elapsed_min - at

        if t == "cap_jam":
            # 완전히 막히기 전에 공급률이 먼저 떨어진다.
            # 이 하강 추세가 P2의 선행 지표다. 알람은 결과일 뿐이다.
            STATE.f3_rate = max(180.0, 620.0 - since * 14.0)
            STATE.f3_starved_ms += max(0.0, (620 - STATE.f3_rate) * 1.5)
            if STATE.f3_rate <= 200 and not STATE.f3_jam:
                STATE.f3_jam = True
                stop_line(reason=101, seconds=random.uniform(240, 480))
                sc["done"] = True

        elif t == "dispense_drift":
            ch = sc.get("channel", 3)
            rate = sc.get("ratePerMin", 0.0015)
            STATE.channel_drift[ch] = since * rate
            # 온도가 같이 오른다. 점도가 온도에 지배되므로 이게 진짜 원인인
            # 경우가 많고, P1은 이 상관을 잡아내야 한다.
            STATE.solution_temp = 24.5 + since * 0.04

        elif t == "downstream_stop":
            if since < 0.1:
                stop_line(reason=201, seconds=sc.get("minutes", 3) * 60)
                sc["done"] = True

        elif t == "plasma_mismatch":
            STATE.rf_reflected = min(120.0, 18.0 + since * 3.0)


def stop_line(reason: int, seconds: float) -> None:
    STATE.line_state = 3
    STATE.stop_reason = reason
    STATE.stop_until = time.time() + seconds
    print(f"[SIM] 라인 정지 reason={reason} {seconds:.0f}초 "
          f"(버퍼 체류 개체 {len(STATE.plasma_buffer)}개)")


def maybe_resume() -> None:
    if STATE.line_state == 3 and time.time() >= STATE.stop_until:
        STATE.line_state = 1
        STATE.stop_reason = 0
        STATE.f3_jam = False
        STATE.f3_rate = 620.0
        held = len(STATE.plasma_buffer)
        if held:
            print(f"[SIM] 재기동 — 버퍼 체류 {held}개가 회복된 표면 상태로 분주됨")


# ══════════════════════ 개체 생성 ══════════════════════

def make_unit(seq: int) -> dict:
    """개체 1개의 전 스테이션 계측값을 만든다."""
    now = time.time()

    # ── ST02 압입 ──
    press_peak = random.gauss(148.0, 3.2)
    press_depth = random.gauss(4.02, 0.03)
    ng_code = 0
    if random.random() < 0.004:
        ng_code = random.choice([1, 2, 3])

    # ── ST04 플라즈마 ──
    rf_f = random.gauss(STATE.rf_forward, 4.0)
    rf_r = max(0.0, random.gauss(STATE.rf_reflected, 2.0))
    exposure = STATE.plasma_exposure_ms
    plasma_exit_ns = int(now * 1e9)

    # ── ST04 → ST05 경과 ──
    # 정상: 택트 × 2 ≈ 11초. 정지 중 처리된 개체는 버퍼에 남아 훨씬 길어진다.
    if STATE.plasma_buffer:
        buffered_exit = STATE.plasma_buffer.pop(0)
        elapsed_s = now - buffered_exit
        plasma_exit_ns = int(buffered_exit * 1e9)
    else:
        elapsed_s = STATE.tact_ms / 1000.0 * STATIONS_BETWEEN_PLASMA_AND_DISPENSE
    dispense_entry_ns = plasma_exit_ns + int(elapsed_s * 1e9)

    # ── ST05 분주 ──
    ch = (seq % 5) + 1
    # 온도가 오르면 점도가 떨어져 토출량이 늘어난다
    temp_effect = (STATE.solution_temp - 24.5) * 0.0018
    volume = (TARGET_VOLUME + STATE.channel_bias[ch]
              + STATE.channel_drift[ch] + temp_effect
              + random.gauss(0, 0.011))

    # ★ 젖음성 열화 효과.
    # 경과가 길수록 표면이 소수성으로 되돌아가 벽면 잔류가 늘고,
    # 비전이 읽는 액위가 펌프 토출량보다 낮아진다.
    # P3가 잡아내야 하는 신호가 바로 이 gap이다.
    wet_penalty = 0.0
    if elapsed_s > 60:
        wet_penalty = min(0.045, (elapsed_s - 60) / 60 * 0.011)
    vision = volume - wet_penalty - abs(random.gauss(0, 0.004))

    # ── ST06 캡핑 ──
    torque = random.gauss(0.42, 0.018)
    seating = torque > 0.36 and random.random() > 0.002

    return {
        "ST02.PressForce": round(press_peak, 2),
        "ST02.PressDepth": round(press_depth, 3),
        "ST02.NgCode": ng_code,
        "ST02.AssyOk": 0 if ng_code else 1,
        "ST03.CycleTimeMs": int(random.gauss(1450, 40)),
        "ST04.RfForwardPower": round(rf_f, 1),
        "ST04.RfReflectedPower": round(rf_r, 1),
        "ST04.ExposureTimeMs": exposure,
        "ST04.ExitTimestamp": plasma_exit_ns,
        f"ST05.Ch{ch}.Volume": round(volume, 4),
        f"ST05.Ch{ch}.VisionLevel": round(vision, 4),
        f"ST05.Ch{ch}.Stroke": round(12.0 + (volume - TARGET_VOLUME) * 4, 3),
        f"ST05.Ch{ch}.Offset": round(-STATE.channel_bias[ch], 4),
        "ST05.SolutionTemp": round(STATE.solution_temp, 2),
        "ST05.TankLevel": round(STATE.tank_level, 1),
        "ST05.NozzleDownMs": int(random.gauss(420, 25)),
        "ST05.EntryTimestamp": dispense_entry_ns,
        "ST06.CapTorque": round(torque, 4),
        "ST06.SeatingConfirm": 1 if seating else 0,
        "ST06.CapPresent": 1,
        "ST07.PocketIndex": (seq % 10) + 1,
        "_ok": ng_code == 0 and seating,
    }


# ══════════════════════ OPC UA 서버 ══════════════════════

async def run_server(endpoint: str, tact_ms: int) -> None:
    STATE.tact_ms = tact_ms

    server = Server()
    await server.init()
    server.set_endpoint(endpoint)
    server.set_server_name("V-STAR PLC Simulator")
    server.set_security_policy([ua.SecurityPolicyType.NoSecurity])

    idx = await server.register_namespace(NS_URI)
    objs = server.nodes.objects
    folder = await objs.add_folder(idx, "VSTAR")

    nodes: dict[str, object] = {}

    async def var(name: str, initial):
        n = await folder.add_variable(ua.NodeId(name, idx), name, initial)
        await n.set_writable()
        nodes[name] = n
        return n

    # 개체 계측 태그
    for k in ["ST02.PressForce", "ST02.PressDepth", "ST02.NgCode", "ST02.AssyOk",
              "ST03.CycleTimeMs", "ST04.RfForwardPower", "ST04.RfReflectedPower",
              "ST04.ExposureTimeMs", "ST05.SolutionTemp", "ST05.TankLevel",
              "ST05.NozzleDownMs", "ST06.CapTorque", "ST06.SeatingConfirm",
              "ST06.CapPresent", "ST07.PocketIndex"]:
        await var(k, 0.0)

    # 타임스탬프는 ns 단위 정수
    await var("ST04.ExitTimestamp", ua.Variant(0, ua.VariantType.Int64))
    await var("ST05.EntryTimestamp", ua.Variant(0, ua.VariantType.Int64))

    # 5채널
    for c in range(1, 6):
        for f in ["Volume", "VisionLevel", "Stroke", "Offset"]:
            await var(f"ST05.Ch{c}.{f}", 0.0)

    # 폴링 태그
    for k in ["ST01.FeedRate", "ST01.BowlAmplitude", "ST01.StarvedTimeMs",
              "ST03.VacuumPressure", "ST04.GasFlow", "ST04.ChamberPressure",
              "ST04.ElectrodeHours", "ST06.Feeder3FeedRate", "ST06.Feeder3StarvedMs",
              "ST07.BlisterCount", "ST07.LaneStatus", "ST02.NgEjectCount",
              "LINE.TactMs", "LINE.GoodCount", "LINE.TotalCount"]:
        await var(k, 0.0)

    # 구독 태그
    for k in ["ST01.TrackFull", "ST01.LowLevelAlarm", "ST03.DropDetect",
              "ST06.Feeder3Jam", "LINE.DoorInterlock"]:
        await var(k, False)
    await var("LINE.State", ua.Variant(1, ua.VariantType.Int32))
    await var("LINE.StopReasonCode", ua.Variant(0, ua.VariantType.Int32))
    await var("LINE.IndexDoneTrigger", False)
    await var("LINE.RecipeId", "VSTAR-A-v1")

    # 파형 (128pt)
    await var("ST02.CurveBuffer", [0.0] * 128)

    # 레시피 쓰기 노드 — 상위가 쓰는 유일한 경로
    for k in ["RECIPE.PlasmaRfW", "RECIPE.PlasmaExposureMs", "RECIPE.PlasmaGasSccm",
              "RECIPE.TargetVolumeMl", "RECIPE.ToleranceMl", "RECIPE.NozzleSpeed",
              "RECIPE.CappingTorqueNm", "RECIPE.TactTargetMs",
              "RECIPE.MaxPlasmaToDispenseMs"]:
        await var(k, 0.0)
    await var("RECIPE.ActiveId", "VSTAR-A-v1")
    await var("RECIPE.Download.Ack", True)

    ng_eject = 0
    blister = 0
    trigger = False

    async with server:
        print(f"[SIM] OPC UA 시작 {endpoint} — 택트 {tact_ms}ms")
        print(f"[SIM] 노드 {len(nodes)}개 노출")

        seq = 0
        while True:
            elapsed_min = (time.time() - STATE.started_at) / 60.0
            apply_scenarios(elapsed_min)
            maybe_resume()

            # 라인 공통 태그
            await nodes["LINE.State"].write_value(
                ua.Variant(STATE.line_state, ua.VariantType.Int32))
            await nodes["LINE.StopReasonCode"].write_value(
                ua.Variant(STATE.stop_reason, ua.VariantType.Int32))
            await nodes["ST06.Feeder3Jam"].write_value(STATE.f3_jam)
            await nodes["ST06.Feeder3FeedRate"].write_value(STATE.f3_rate)
            await nodes["ST06.Feeder3StarvedMs"].write_value(STATE.f3_starved_ms)
            await nodes["ST01.FeedRate"].write_value(STATE.f1_rate)
            await nodes["ST01.StarvedTimeMs"].write_value(STATE.f1_starved_ms)
            await nodes["ST01.BowlAmplitude"].write_value(72.0)
            await nodes["ST03.VacuumPressure"].write_value(
                round(random.gauss(-62.0, 1.4), 2))
            await nodes["ST04.GasFlow"].write_value(round(random.gauss(500, 6), 1))
            await nodes["ST04.ChamberPressure"].write_value(round(random.gauss(80, 2), 1))
            await nodes["ST04.ElectrodeHours"].write_value(round(elapsed_min / 60, 2))

            if STATE.line_state != 1:
                # 정지 중에도 ST04는 처리를 끝낸 개체를 들고 있다.
                # 이것이 재기동 시 젖음성 문제의 원인이다.
                if len(STATE.plasma_buffer) < 60:
                    STATE.plasma_buffer.append(time.time())
                await asyncio.sleep(1.0)
                continue

            # ── 개체 1개 생산 ──
            seq += 1
            u = make_unit(seq)

            for k, v in u.items():
                if k.startswith("_") or k not in nodes:
                    continue
                if k.endswith("Timestamp"):
                    await nodes[k].write_value(ua.Variant(int(v), ua.VariantType.Int64))
                else:
                    await nodes[k].write_value(float(v))

            # 압입 파형 — 접촉 → 압입 → 착좌의 3단 형상
            curve = [
                max(0.0, u["ST02.PressForce"] * math.sin(math.pi * i / 127) ** 1.6
                    + random.gauss(0, 1.5))
                for i in range(128)
            ]
            await nodes["ST02.CurveBuffer"].write_value(curve)

            if u["ST02.NgCode"]:
                ng_eject += 1
                await nodes["ST02.NgEjectCount"].write_value(float(ng_eject))

            STATE.total_units += 1
            if u["_ok"]:
                STATE.good_units += 1
                STATE.units_produced += 1
                if seq % 10 == 0:
                    blister += 1
                    await nodes["ST07.BlisterCount"].write_value(float(blister))

            await nodes["LINE.TotalCount"].write_value(float(STATE.total_units))
            await nodes["LINE.GoodCount"].write_value(float(STATE.good_units))
            await nodes["LINE.TactMs"].write_value(
                float(STATE.tact_ms + random.gauss(0, 90)))
            STATE.tank_level = max(5.0, STATE.tank_level - 0.0009)

            # ★ 인덱스 완료 트리거 — 이 토글에 맞춰 Edge Gateway가 스냅샷을 뜬다
            trigger = not trigger
            await nodes["LINE.IndexDoneTrigger"].write_value(trigger)

            # 미세정지 (60초 이내 복귀). OEE에서 가장 안 잡히는 손실이다.
            if random.random() < 0.0015:
                stop_line(reason=301, seconds=random.uniform(15, 55))

            await asyncio.sleep(STATE.tact_ms / 1000.0)


# ══════════════════════ 제어 HTTP ══════════════════════

class Control(BaseHTTPRequestHandler):
    def _json(self, code: int, body: dict) -> None:
        raw = json.dumps(body).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self):
        if self.path.startswith("/status"):
            self._json(200, {
                "running": STATE.line_state == 1,
                "lineState": STATE.line_state,
                "unitsProduced": STATE.units_produced,
                "totalUnits": STATE.total_units,
                "goodUnits": STATE.good_units,
                "tactMs": STATE.tact_ms,
                "f3Rate": round(STATE.f3_rate, 1),
                "solutionTemp": round(STATE.solution_temp, 2),
                "plasmaBuffered": len(STATE.plasma_buffer),
                "elapsedMin": round((time.time() - STATE.started_at) / 60, 1),
                "scenarios": STATE.scenarios,
            })
        else:
            self._json(404, {"error": "not found"})

    def do_POST(self):
        if not self.path.startswith("/scenario"):
            self._json(404, {"error": "not found"})
            return
        n = int(self.headers.get("Content-Length", 0))
        try:
            sc = json.loads(self.rfile.read(n) or b"{}")
        except Exception as e:
            self._json(400, {"error": str(e)})
            return

        if sc.get("type") == "reset":
            STATE.scenarios.clear()
            STATE.f3_rate = 620.0
            STATE.f3_jam = False
            STATE.rf_reflected = 18.0
            STATE.solution_temp = 24.5
            for c in STATE.channel_drift:
                STATE.channel_drift[c] = 0.0
            self._json(200, {"reset": True})
            return

        sc.setdefault("atMinute", (time.time() - STATE.started_at) / 60)
        STATE.scenarios.append(sc)
        print(f"[SIM] 시나리오 등록: {sc}")
        self._json(200, {"registered": sc})

    def log_message(self, *args):
        pass


def serve_control(port: int) -> None:
    HTTPServer(("0.0.0.0", port), Control).serve_forever()


# ══════════════════════ 진입점 ══════════════════════

def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--endpoint", default="opc.tcp://0.0.0.0:4840/vstar/")
    # 기본을 5400으로 두는 이유: 계약 택트 6000ms로는 600 ea/hr가
    # 구조적으로 불가능하다 (NC-5). 설계 택트로 시뮬레이션한다.
    ap.add_argument("--tact", type=int, default=5400)
    ap.add_argument("--control-port", type=int, default=4841)
    args = ap.parse_args()

    Thread(target=serve_control, args=(args.control_port,), daemon=True).start()
    print(f"[SIM] 제어 API http://0.0.0.0:{args.control_port}/status")

    asyncio.run(run_server(args.endpoint, args.tact))


if __name__ == "__main__":
    main()
