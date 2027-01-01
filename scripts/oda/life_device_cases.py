#!/usr/bin/env python3
"""生活打磨的真机场景（2026-10-29）：把调完规则才写的留出集（记账 36 条、诈骗 16 条）转成 EvalRunner 的 extract 场景，
再加几句生活对话（重复提醒、生日、证件到期、日程撞车），写到 evals/oda/life_device.jsonl。

真机上跑：python3 scripts/oda/life_device_cases.py && python3 scripts/oda/run_eval.py --files life_device.jsonl --show
单测已在 JVM 上跑过同样的样例；这里验的是手机上整条链路（Ingestor → 加密库 → 诈骗卡）。评测结束会清掉本轮写入。
"""
import json, os

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
CORPUS = os.path.join(ROOT, "apps/android/core/data/src/test/resources/corpus")
OUT = os.path.join(ROOT, "evals/oda/life_device.jsonl")


def load(name):
    with open(os.path.join(CORPUS, name), encoding="utf-8") as f:
        return [json.loads(l) for l in f if l.strip()]


rows = []
for name in ("money_sms_holdout.jsonl", "money_sms_holdout2.jsonl"):
    for d in load(name):
        e = d["expect"]
        if e == "txn":
            exp = {"txn": True, "dir": d["dir"], "cents": d["cents"]}
        elif e == "none":
            exp = {"none": True}
        else:
            exp = {"matter": e}
        rows.append({"id": "money-" + d["id"], "type": "extract", "sender": d["sender"], "input": d["text"], "expect": exp})
for d in load("fraud_sms_holdout.jsonl"):
    rows.append({"id": "fraud-" + d["id"], "type": "extract", "sender": d["sender"], "input": d["text"],
                 "expect": {"fraud": True} if d["fraud"] else {"not_fraud": True}})

# 生活对话：走手机上当前的大脑完整一轮；评测结束会撤销 / 删除本轮写入
CHAT = [
    # 这两句走「到点提醒」快路径（不经模型、不报工具调用），只看回复里有没有说重复
    ("chat-life-daily-med", "每天早上8点提醒我测试吃降压药", {"text": "每天"}),
    ("chat-life-weekly", "每周日晚上8点提醒我测试给爸妈打视频", {"text": "每周日"}),
    ("chat-life-birthday", "测试：我妈生日是12月12号，每年提醒我", {"tools": ["reminder_create", "fact_upsert"]}),
    ("chat-life-passport", "我的测试护照2027年5月20日到期，帮我记到档案里", {"tools": ["fact_upsert"], "no_tools": ["reminder_create"]}),
    ("chat-life-promise", "我答应了老板下周五前把测试方案发给他，帮我盯着", {"tools": ["matter_upsert", "reminder_create"]}),
    ("chat-life-txn-add", "帮我记一笔：测试午饭32元", {"tools": ["txn_add"], "text": "32"}),
]
for i, q, exp in CHAT:
    rows.append({"id": i, "type": "chat", "input": q, "expect": exp})

with open(OUT, "w", encoding="utf-8") as f:
    for r in rows:
        f.write(json.dumps(r, ensure_ascii=False) + "\n")
print(f"写了 {len(rows)} 条 → {os.path.relpath(OUT, ROOT)}")
