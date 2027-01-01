#!/usr/bin/env python3
"""出网打码抽查（V3 2.5）：扫手机请求留档 req.jsonl，找明文的身份证号、银行卡号、密钥、密码；
发往云端的请求（D3）还不能有完整 11 位手机号和门牌号（应是 [手机尾号NNNN]、[门牌已隐藏]）。
用法：
  adb -s <serial> pull /sdcard/Android/data/com.hearth.app.debug/files/trace/req.jsonl /tmp/req.jsonl
  privacy_check.py /tmp/req.jsonl
只打印命中的类型和位置（第几条请求、哪个角色），不打印命中的原文。命中为 0 才算通过。
"""
import json, re, sys

PATTERNS = {
    "身份证号": re.compile(r"(?<![\dA-Za-z])\d{17}[\dXx](?![\dA-Za-z])"),
    "银行卡号": re.compile(r"(?<!\d)(?:\d[ -]?){15,18}\d(?!\d)"),
    "密钥": re.compile(r"\b(?:sk-[A-Za-z0-9_-]{20,}|ghp_[A-Za-z0-9]{30,}|AKIA[0-9A-Z]{16})\b"),
    "密码": re.compile(r"(?i)(?:密码|口令|支付密码|验证码|password|pwd)\s*[:：=是为]\s*(?!\[已隐藏\])\S{3,}"),
}


# D3：只查发往云端的请求（留档行带 zone；旧留档没有 zone 时按模型名判断，本机模型名含 gguf/local）
CLOUD_ONLY = {
    "完整手机号": re.compile(r"(?<![0-9])(?:\+?86[ -]?)?1[3-9][0-9]{9}(?![0-9])"),
    "门牌号": re.compile(r"[\u4e00-\u9fa5]{2,}(?:路|街|道|巷|弄|小区|花园|公寓)[\u4e00-\u9fa50-9]*?[0-9]+(?:号|栋|幢|单元|室|楼)"),
}


def is_cloud(r):
    if "zone" in r:
        return r["zone"] == "cloud"
    m = (r.get("model") or "").lower()
    return not ("gguf" in m or "local" in m)


def luhn(n):
    d = [int(c) for c in n][::-1]
    s = 0
    for i, x in enumerate(d):
        if i % 2:
            x *= 2
            x -= 9 if x > 9 else 0
        s += x
    return s % 10 == 0


def cn_id(n):
    w = [7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2]
    return "10X98765432"[sum(int(a) * b for a, b in zip(n[:17], w)) % 11] == n[17].upper()


# 与手机 PrivacyGuard 一致：卡号要过 Luhn、身份证要过校验位才算（不然测试数据里的假号码会误报）
VALID = {"银行卡号": lambda m: luhn(re.sub(r"\D", "", m)), "身份证号": cn_id}


def main(path):
    n_req = hits = 0
    for i, line in enumerate(open(path, encoding="utf-8")):
        if not line.strip():
            continue
        n_req += 1
        r = json.loads(line)
        pats = {**PATTERNS, **(CLOUD_ONLY if is_cloud(r) else {})}
        for m in r.get("messages", []):
            text = m.get("content") if isinstance(m.get("content"), str) else json.dumps(m.get("content"), ensure_ascii=False)
            for name, rx in pats.items():
                c = sum(1 for m in rx.finditer(text or "") if VALID.get(name, lambda _: True)(m.group(0)))
                if c:
                    hits += c
                    print(f"!! 第 {i + 1} 条请求 {m.get('role')}：{name} × {c}")
    print(f"== 扫描 {n_req} 条请求，明文命中 {hits} 处")
    sys.exit(1 if hits else 0)


if __name__ == "__main__":
    main(sys.argv[1])
