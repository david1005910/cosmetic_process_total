"""
LLM 클라이언트 — 선택적 컴포넌트 (원칙 II·IV).

두 가지를 반드시 지킨다.
  1. 없어도 시스템이 동작한다. 진단 카드의 수치와 근거는 LLM과 무관하다.
  2. LLM은 숫자를 만들지 않는다. 제공된 데이터의 수치만 인용한다.

공장 폐쇄망이면 Anthropic API 대신 로컬 Ollama로 폴백한다.
둘 다 없으면 None을 반환하고 템플릿 폴백이 동작한다.
"""

from __future__ import annotations

import json
import os
import re
import urllib.request


class AnthropicClient:
    def __init__(self, api_key: str, model: str):
        import anthropic
        self._client = anthropic.Anthropic(api_key=api_key)
        self._model = model

    def complete(self, system: str, user: str, max_tokens: int = 700) -> str:
        r = self._client.messages.create(
            model=self._model, max_tokens=max_tokens,
            system=system, messages=[{"role": "user", "content": user}])
        return "".join(b.text for b in r.content if b.type == "text")


class OllamaClient:
    """폐쇄망 폴백. GPU 서버가 있으면 이쪽이 운영상 훨씬 단순하다."""

    def __init__(self, base_url: str, model: str):
        self._url = base_url.rstrip("/") + "/api/generate"
        self._model = model

    def complete(self, system: str, user: str, max_tokens: int = 700) -> str:
        payload = json.dumps({
            "model": self._model,
            "prompt": f"{system}\n\n---\n\n{user}",
            "stream": False,
            "options": {"num_predict": max_tokens, "temperature": 0.2},
        }).encode()
        req = urllib.request.Request(
            self._url, data=payload, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=60) as resp:
            return json.loads(resp.read())["response"]


def load_llm():
    key = os.environ.get("ANTHROPIC_API_KEY", "").strip()
    if key:
        try:
            return AnthropicClient(key, os.environ.get("VSTAR_LLM_MODEL", "claude-sonnet-4-6"))
        except Exception as e:
            print(f"[llm] Anthropic 초기화 실패: {e}")

    ollama = os.environ.get("OLLAMA_URL", "").strip()
    if ollama:
        try:
            return OllamaClient(ollama, os.environ.get("OLLAMA_MODEL", "qwen2.5:14b"))
        except Exception as e:
            print(f"[llm] Ollama 초기화 실패: {e}")

    print("[llm] 비활성 — 템플릿 폴백으로 동작 (기능 손실 없음)")
    return None


# ─────────────────── 회귀 가드 (원칙 IV) ───────────────────

_NUM = re.compile(r"-?\d[\d,]*\.?\d*")


def assert_no_invented_numbers(narrative: str, allowed_payload: dict) -> list[str]:
    """
    LLM 서술에 등장한 숫자가 전부 입력 데이터에 있던 것인지 검증한다.

    T103 회귀 테스트가 이것을 호출한다. LLM이 그럴듯한 숫자를 지어내는 것은
    GMP 환경에서 가장 위험한 실패 모드다 — 문장이 매끄러워서 아무도 의심하지
    않는다.

    반환: 출처 불명 숫자 목록. 비어 있어야 통과.
    """
    haystack = json.dumps(allowed_payload, ensure_ascii=False)
    allowed = {n.replace(",", "") for n in _NUM.findall(haystack)}

    # 반올림 표현을 허용한다. 42.31 → "42.3" 은 지어낸 것이 아니다.
    def is_derived(tok: str) -> bool:
        try:
            v = float(tok)
        except ValueError:
            return True
        for a in allowed:
            try:
                av = float(a)
            except ValueError:
                continue
            if abs(av - v) < max(0.05, abs(av) * 0.01):
                return True
            if abs(av * 100 - v) < 0.5 or abs(av / 100 - v) < 0.005:
                return True   # 비율 ↔ 퍼센트 변환
        return False

    return [t for t in {n.replace(",", "") for n in _NUM.findall(narrative)}
            if not is_derived(t)]
