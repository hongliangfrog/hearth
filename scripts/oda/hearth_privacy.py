"""X4 隐私规则的 Python 参考实现（唯一源头在 contracts/privacy/rules.json）。

只用标准库。契约仓库用它校验 cases.json 自洽；ai_faminy_llm 通过 sync.py 拿到同一份副本
（core/services/hearth_rules.py），用于 I1 采集时的二次扫描。

    rules = Rules.load(path)
    rules.classify(text)    -> (level, hits)     # level: public|private|secret；hits 按规则顺序去重
    rules.scrub(text)       -> str               # 只打码 secret 级（所有出口都要做）
    rules.for_cloud(text)   -> (str, CloudMask)  # scrub 之后再按 egress.cloud=mask 打码（D3），CloudMask 可反打码
"""
from __future__ import annotations

import json
import re
from dataclasses import dataclass, field
from pathlib import Path

LEVEL_ORDER = {"public": 0, "private": 1, "secret": 2}


def is_valid_cn_id(s: str) -> bool:
    if not re.fullmatch(r"[0-9]{17}[0-9Xx]", s):
        return False
    weights = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2]
    total = sum(int(s[i]) * weights[i] for i in range(17))
    return "10X98765432"[total % 11] == s[17].upper()



def is_valid_luhn(raw: str) -> bool:
    s = re.sub(r"[^0-9]", "", raw)
    if not 13 <= len(s) <= 19:
        return False
    total, double = 0, False
    for ch in reversed(s):
        d = int(ch)
        if double:
            d *= 2
            if d > 9:
                d -= 9
        total += d
        double = not double
    return total % 10 == 0


VALIDATORS = {"cn_id_checksum": is_valid_cn_id, "luhn": is_valid_luhn}


def _keep_edges(value: str, head: int, tail: int) -> str:
    value = re.sub(r"[ -]", "", value)
    if len(value) <= head + tail:
        return "*" * len(value)
    return value[:head] + "*" * (len(value) - head - tail) + (value[-tail:] if tail else "")


def _apply_mask(spec: str, m: str) -> str:
    if spec.startswith("keep_edges:"):
        _, h, t = spec.split(":")
        return _keep_edges(m, int(h), int(t))
    if spec == "value_hidden":
        return re.sub(r"([:：=是为]\s*)\S+$", r"\1[已隐藏]", m, count=1)
    if spec.startswith("replace:"):
        return spec[len("replace:"):]
    raise ValueError(f"unknown mask {spec}")


def compile_pattern(pattern: str, flags: str = "g") -> re.Pattern:
    # re.ASCII：让 \d \s \w 与 ECMAScript 一致（只认 ASCII）；显式的 \uXXXX 区间不受影响
    f = re.ASCII
    if "i" in flags:
        f |= re.IGNORECASE
    return re.compile(pattern, f)


@dataclass
class Rule:
    id: str
    level: str
    pattern: re.Pattern
    validate: object = None
    mask: str | None = None
    cloud: str = "pass"
    cloud_mask: str | None = None
    cloud_pattern: re.Pattern | None = None

    def matches(self, text: str):
        for m in self.pattern.finditer(text):
            if self.validate is None or self.validate(m.group(0)):
                yield m


@dataclass
class CloudMask:
    """一次请求内的打码记号表：记号 → 原文片段。反打码只替换记号本身。"""
    tokens: dict = field(default_factory=dict)
    counts: dict = field(default_factory=dict)

    def token(self, kind: str, label: str, original: str) -> str:
        for tok, orig in self.tokens.items():
            if orig == original and tok.startswith(f"[{label}"):
                return tok
        key = (kind, label)
        n = self.counts.get(key, 0) + 1
        self.counts[key] = n
        tok = f"[{label}]" if n == 1 else f"[{label}#{n}]"
        self.tokens[tok] = original
        return tok

    def unmask(self, text: str) -> str:
        for tok in sorted(self.tokens, key=len, reverse=True):
            text = text.replace(tok, self.tokens[tok])
        return text


class Rules:
    def __init__(self, doc: dict):
        self.doc = doc
        self.rules: list[Rule] = []
        for r in doc["rules"]:
            self.rules.append(Rule(
                id=r["id"], level=r["level"],
                pattern=compile_pattern(r["pattern"], r.get("flags", "g")),
                validate=VALIDATORS.get(r.get("validate")) if r.get("validate") else None,
                mask=r.get("mask"),
                cloud=r.get("egress", {}).get("cloud", "pass"),
                cloud_mask=r.get("cloud_mask"),
                cloud_pattern=compile_pattern(r["cloud_pattern"]) if r.get("cloud_pattern") else None,
            ))

    @classmethod
    def load(cls, path: str | Path) -> "Rules":
        return cls(json.loads(Path(path).read_text(encoding="utf-8")))

    def classify(self, text: str) -> tuple[str, list[str]]:
        level, hits = "public", []
        for r in self.rules:
            if next(r.matches(text), None) is not None:
                hits.append(r.id)
                if LEVEL_ORDER[r.level] > LEVEL_ORDER[level]:
                    level = r.level
        return level, hits

    def scrub(self, text: str) -> str:
        for r in self.rules:
            if r.level != "secret" or not r.mask:
                continue
            text = r.pattern.sub(
                lambda m, r=r: _apply_mask(r.mask, m.group(0)) if (r.validate is None or r.validate(m.group(0))) else m.group(0),
                text)
        return text

    def for_cloud(self, text: str, cm: CloudMask | None = None) -> tuple[str, CloudMask]:
        cm = cm or CloudMask()
        text = self.scrub(text)
        for r in self.rules:
            if r.level == "secret" or r.cloud != "mask":  # secret 级已由 scrub 处理
                continue
            if r.cloud_mask == "mobile_tail4":
                text = r.pattern.sub(lambda m: cm.token("mobile", "手机尾号" + m.group(0)[-4:], m.group(0)), text)
            elif r.cloud_mask == "address_street":
                pat = r.cloud_pattern or r.pattern
                text = pat.sub(lambda m: m.group(1) + cm.token("address", "门牌已隐藏", m.group(2)), text)
            else:
                raise ValueError(f"rule {r.id}: unknown cloud_mask {r.cloud_mask}")
        return text, cm
