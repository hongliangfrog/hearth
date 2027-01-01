#!/usr/bin/env python3
"""端侧基准：对 adb forward 过来的 llama-server 跑短对话 / 工具 / 看图三负载（ONDEVICE_TODO P0-5）。
用法：bench.py <base_url> <api_key> <image_path> [image_side]"""
import base64, io, json, sys, time, urllib.request
from PIL import Image
base, key, img = sys.argv[1], sys.argv[2], sys.argv[3]
side = int(sys.argv[4]) if len(sys.argv) > 4 else 512
def call(body):
    r = urllib.request.Request(base + "/v1/chat/completions", json.dumps(body).encode(),
                               {"content-type": "application/json", "Authorization": "Bearer " + key})
    t = time.time(); d = json.load(urllib.request.urlopen(r, timeout=600)); tm = d["timings"]
    return round(time.time() - t, 1), tm["prompt_n"], round(tm["prompt_ms"]), round(tm["predicted_per_second"], 1), d["choices"][0]["message"]
s = call({"messages": [{"role": "user", "content": "用两句话介绍一下你能帮家庭做什么"}], "max_tokens": 80})
print("short  total %ss prompt %s tok/%sms gen %s tok/s" % s[:4])
tools = [{"type": "function", "function": {"name": "reminder_create", "description": "创建提醒", "parameters": {"type": "object", "properties": {"title": {"type": "string"}, "due_at": {"type": "string", "description": "YYYY-MM-DD HH:mm"}}, "required": ["title", "due_at"]}}}]
t = call({"messages": [{"role": "system", "content": "你是管家。今天是2026-10-17（周六），明天是2026-10-18。"}, {"role": "user", "content": "明早9点提醒我交物业费"}], "tools": tools})
print("tools  total %ss prompt %s tok/%sms gen %s tok/s" % t[:4], json.dumps(t[4].get("tool_calls"), ensure_ascii=False)[:160])
im = Image.open(img).convert("RGB"); im.thumbnail((side, side)); buf = io.BytesIO(); im.save(buf, "JPEG", quality=85)
b = base64.b64encode(buf.getvalue()).decode()
v = call({"messages": [{"role": "user", "content": [{"type": "text", "text": "这张图是什么？列出主要文字的前三行。"}, {"type": "image_url", "image_url": {"url": "data:image/jpeg;base64," + b}}]}], "max_tokens": 120})
print("vision(%dpx) total %ss prompt %s tok/%sms gen %s tok/s" % ((side,) + v[:4]), v[4]["content"][:160].replace("\n", " "))
