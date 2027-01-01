#!/usr/bin/env python3
"""Today 卡片改写的电脑端回放（V3 3.9）：与手机 TodayCurator 同一份提示词、同一个云端接口、同一套校验。

一致性来源：
  - 提示词：apps/android/core/data/src/main/assets/prompts/card_write.txt（completeJson 追加的那句也一样）
  - 校验：  TodayCurator.checkRewrite 的移植（标题 ≤ 40、说明 ≤ 120、数字只能来自输入、禁客套/英文/反问）
  - 接口：  local.properties 里的地址与 Key，模型 qwen3.8-flash，temperature 0.3，关深度思考
用法：
  cards_replay.py                    跑 evals/oda/cards.jsonl，每条重复 --repeat 次（默认 3）
  cards_replay.py --show             打印每次的改写结果
通过线：数字全部来自输入 = 100%；校验通过率 ≥ 90%（不过的手机上会退回规则原文，不算出错，但说明提示词还要改）。
"""
import argparse, json, os, re, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import replay as R  # noqa: E402  复用读 Key 与发请求

PROMPT = os.path.join(R.DATA_SRC, "assets/prompts/card_write.txt")
SUFFIX = "\n只输出一个 JSON 对象，不要解释，不要代码块标记。"  # 与 BrainClient.completeJson 一致
BANNED = re.compile(r"建议您|您|亲|哦|呢～|根据|以下是|要不要我|需要的话|温馨提示|！！|[A-Za-z]{4,}")
NUM = re.compile(r"\d+(?:\.\d+)?")


def norm(n):
    try:
        f = float(n)
        return str(int(f)) if f == int(f) else str(f)
    except ValueError:
        return n


def check(inp, out):
    """返回 (ok, 原因)。与 TodayCurator.checkRewrite 同一套规则。"""
    if not isinstance(out, dict):
        return False, "不是 JSON"
    h = (out.get("headline") or "").strip()
    d = (out.get("detail") or "").strip() or None
    if not h:
        return False, "没有标题"
    if len(h) > 40 or (d and len(d) > 120):
        return False, "超长"
    allowed = {norm(x) for x in NUM.findall(json.dumps(inp, ensure_ascii=False))}
    bad = [x for x in NUM.findall(h + " " + (d or "")) if norm(x) not in allowed]
    if bad:
        return False, "编了数字 " + ",".join(bad)
    if BANNED.search(h) or (d and BANNED.search(d)):
        return False, "客套或英文"
    if h.endswith("？") or h.endswith("?"):
        return False, "反问"
    return True, ""


def parse_json(raw):
    a, z = raw.find("{"), raw.rfind("}")
    if a < 0 or z <= a:
        return None
    try:
        return json.loads(raw[a:z + 1])
    except json.JSONDecodeError:
        return None


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file", default=os.path.join(R.ROOT, "evals/oda/cards.jsonl"))
    ap.add_argument("--repeat", type=int, default=3)
    ap.add_argument("--show", action="store_true")
    a = ap.parse_args()
    base, key = R.props()
    system = open(PROMPT, encoding="utf-8").read().rstrip() + SUFFIX
    items = [json.loads(l) for l in open(a.file, encoding="utf-8") if l.strip()]
    total = ok = invented = 0
    t0 = time.time()
    for it in items:
        inp = it["input"]
        for i in range(a.repeat):
            msgs = [{"role": "system", "content": system}, {"role": "user", "content": json.dumps(inp, ensure_ascii=False)}]
            try:
                resp = R.call(base, key, msgs, None, 220)
                raw = resp["choices"][0]["message"].get("content") or ""
            except Exception as e:  # 网络失败计为不通过（手机上同样退回规则版）
                raw = ""
                print(f"ERR {it['id']} {e}")
            out = parse_json(raw)
            good, why = check(inp, out)
            total += 1
            ok += good
            invented += why.startswith("编了数字")
            tag = "OK " if good else "BAD"
            if a.show or not good:
                print(f"{tag} {it['id']}#{i + 1} {why} | {inp['headline']} → {(out or {}).get('headline', raw[:60])} | {(out or {}).get('detail', '')}")
    print(f"== 校验通过 {ok}/{total}（{ok * 100 // max(total, 1)}%），编数字 {invented} 次，用时 {time.time() - t0:.0f}s")
    sys.exit(0 if invented == 0 and ok * 10 >= total * 9 else 1)


if __name__ == "__main__":
    main()
