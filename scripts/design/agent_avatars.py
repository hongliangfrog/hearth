#!/usr/bin/env python3
"""智能体头像（卡通简笔画）和性格卡的生成脚本。

头像是 DiceBear 的 Notionists 风格（Zoish 设计，CC0 1.0，黑白手绘线条），每位的长相写在 portraits.json：
  发型、眼睛、眉毛、嘴、眼镜、胡子、衣服、手势，都按它的性格挑（老管家白发八字胡打领带，秘书高发髻方框眼镜看日程……）。
流程：
  1. （可选）--dicebear <目录>：用 DiceBear 按 portraits.json 重新生成 portraits/<名字>.svg。
     目录里要有 node_modules/@dicebear/core 和 @dicebear/notionists（npm i @dicebear/core@9 @dicebear/notionists@9）。
     不给就直接用仓库里存好的 SVG。
  2. 把每张 SVG 裁成头肩像（portraits.json 的 crop），压平成手机上的 VectorDrawable：
     apps/android/core/designsystem/src/main/res/drawable/agent_portrait_<名字>.xml（core/designsystem 的 Portraits.res 认这些名字）。
  3. 出设计稿：docs/design/agent_avatars.png（各个尺寸、浅色主题、群头像、聊天列表）
     和 docs/design/agent_personas.png（性格卡：头像、性格标签、性格、说话方式、示例）。
头像底色 = AGENT.md 的 color 和白色按 tile_mix 混出来的浅色，和 TeamUi.AvatarArt.tile 一致。
"""
import argparse
import json
import math
import os
import re
import subprocess
import sys

import cairo

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import svgmini as S  # noqa: E402

ROOT = os.path.normpath(os.path.join(HERE, "..", ".."))
AGENTS = os.path.join(ROOT, "apps/android/core/data/src/main/assets/agents")
DRAWABLES = os.path.join(ROOT, "apps/android/core/designsystem/src/main/res/drawable")
PORTRAITS = os.path.join(HERE, "portraits")
SPEC = os.path.join(HERE, "portraits.json")

CORNER = 0.28  # 和 TeamUi.AvatarArt.CORNER 一致
BG_DARK = ("#182136", "#27222f")
CARD_DARK = "#353c4d"
BG_LIGHT = "#eef2f8"
FONT = "Noto Sans CJK SC"
INK = (0.93, 0.94, 0.97)
SOFT = (0.62, 0.66, 0.75)

GEN_MJS = """// agent_avatars.py 写进来的：按 JSON 里的参数出 Notionists 头像 SVG
import { createAvatar } from '@dicebear/core';
import * as notionists from '@dicebear/notionists';
import fs from 'node:fs';
const jobs = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
for (const j of jobs) fs.writeFileSync(j.out, createAvatar(notionists, { seed: j.name, ...j.options }).toString());
console.log('ok', jobs.length);
"""


# ---------------------------------------------------------------- 读定义
def spec():
    return json.load(open(SPEC, encoding="utf-8"))


def agents():
    out = []
    for d in sorted(os.listdir(AGENTS)):
        p = os.path.join(AGENTS, d, "AGENT.md")
        if not os.path.exists(p):
            continue
        head = open(p, encoding="utf-8").read().split("---")[1]
        h = {k: v.strip().strip('"') for k, v in re.findall(r"^([a-z_0-9]+):\s*(.*)$", head, re.M)}
        out.append(h)
    return sorted(out, key=lambda h: int(h.get("order", 99)))


def hex_rgb(h):
    h = h.strip().strip('"').lstrip("#")
    return tuple(int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))


def mix(a, b, t):
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))


# ---------------------------------------------------------------- 1. 生成 SVG
def generate_svgs(dicebear_dir, sp):
    os.makedirs(PORTRAITS, exist_ok=True)
    jobs = []
    for name, p in sp["portraits"].items():
        opts = dict(sp["defaults"])
        opts.update(p["options"])
        jobs.append({"name": name, "out": os.path.join(PORTRAITS, name + ".svg"), "options": opts})
    gen = os.path.join(dicebear_dir, "agent_portraits_gen.mjs")
    open(gen, "w", encoding="utf-8").write(GEN_MJS)
    jf = os.path.join(dicebear_dir, "agent_portraits_jobs.json")
    json.dump(jobs, open(jf, "w", encoding="utf-8"), ensure_ascii=False)
    subprocess.run(["node", gen, jf], check=True, cwd=dicebear_dir, timeout=60)
    # 去掉 DiceBear 写进去的元数据块，留一行出处
    for j in jobs:
        t = open(j["out"], encoding="utf-8").read()
        t = re.sub(r"<metadata.*?</metadata>", "", t, flags=re.S)
        t = t.replace("<svg ", "<!-- Notionists by Zoish (CC0 1.0), generated with DiceBear; see scripts/design/portraits.json -->\n<svg ", 1)
        open(j["out"], "w", encoding="utf-8").write(t)
    print("生成了", len(jobs), "张 SVG")


def load(name, crop):
    vw, vh, shapes = S.parse(open(os.path.join(PORTRAITS, name + ".svg"), encoding="utf-8").read())
    cx, cy, cw = crop
    return S.crop(shapes, cx, cy, cw, cw)


# ---------------------------------------------------------------- 2. VectorDrawable
def write_drawables(sp):
    os.makedirs(DRAWABLES, exist_ok=True)
    cw = sp["crop"][2]
    for name, p in sp["portraits"].items():
        shapes = load(name, sp["crop"])
        xml = S.vector_drawable(shapes, cw, cw, dp=96, comment=f"{p['note']}。Notionists by Zoish（CC0 1.0），scripts/design/agent_avatars.py 生成，别手改")
        out = os.path.join(DRAWABLES, f"agent_portrait_{name}.xml")
        open(out, "w", encoding="utf-8").write(xml)
        print("写好了", os.path.relpath(out, ROOT), f"{len(shapes)} 个形状", f"{len(xml) // 1024} KB")


# ---------------------------------------------------------------- 3. 设计稿
def rounded(ctx, x, y, w, h, r):
    ctx.new_sub_path()
    ctx.arc(x + w - r, y + r, r, -math.pi / 2, 0)
    ctx.arc(x + w - r, y + h - r, r, 0, math.pi / 2)
    ctx.arc(x + r, y + h - r, r, math.pi / 2, math.pi)
    ctx.arc(x + r, y + r, r, math.pi, 1.5 * math.pi)
    ctx.close_path()


def tile_of(h, sp):
    return mix(hex_rgb(h["color"]), (1, 1, 1), sp["tile_mix"])


def portrait(ctx, x, y, s, tile, shapes, cw, corner=CORNER):
    rounded(ctx, x, y, s, s, s * corner)
    ctx.set_source_rgb(*tile)
    ctx.fill_preserve()
    ctx.save()
    ctx.clip()
    S.draw(ctx, shapes, x, y, s, cw, cw)
    ctx.restore()


def label(ctx, x, y, text, size, rgb, weight=cairo.FONT_WEIGHT_NORMAL):
    ctx.select_font_face(FONT, cairo.FONT_SLANT_NORMAL, weight)
    ctx.set_font_size(size)
    ctx.set_source_rgb(*rgb)
    ctx.move_to(x, y)
    ctx.show_text(text)


def background(ctx, w, h):
    g = cairo.LinearGradient(0, 0, 0, h)
    g.add_color_stop_rgb(0, *hex_rgb(BG_DARK[0]))
    g.add_color_stop_rgb(1, *hex_rgb(BG_DARK[1]))
    ctx.set_source(g)
    ctx.rectangle(0, 0, w, h)
    ctx.fill()


def overview(out, sp):
    rows = [h for h in agents() if h.get("portrait")]
    cw = sp["crop"][2]
    faces = {h["id"]: load(h["portrait"], sp["crop"]) for h in rows}
    W, rowh, pad = 1500, 150, 48
    H = pad * 2 + 90 + rowh * len(rows) + 200
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, W, H)
    ctx = cairo.Context(surf)
    background(ctx, W, H)
    label(ctx, pad, pad + 34, "管家 2.0 · 智能体头像（卡通简笔画）", 34, INK, cairo.FONT_WEIGHT_BOLD)
    label(ctx, pad, pad + 74, "64 / 44 / 34 / 22 / 18 dp（按 2 倍画）；右边是浅色主题。Notionists by Zoish（CC0 1.0）", 20, SOFT)
    y0 = pad + 110
    for i, h in enumerate(rows):
        y = y0 + i * rowh
        t = tile_of(h, sp)
        x = pad
        for s in (128, 88, 68, 44, 36):
            portrait(ctx, x, y + (128 - s) / 2, s, t, faces[h["id"]], cw)
            x += s + 26
        label(ctx, x + 10, y + 52, h["name"], 30, INK, cairo.FONT_WEIGHT_BOLD)
        label(ctx, x + 10, y + 92, h.get("persona", ""), 21, SOFT)
        lx = W - pad - 2 * 88 - 30
        ctx.set_source_rgb(*hex_rgb(BG_LIGHT))
        rounded(ctx, lx - 22, y - 6, 2 * 88 + 30 + 44, 140, 18)
        ctx.fill()
        portrait(ctx, lx, y + 20, 88, t, faces[h["id"]], cw)
        portrait(ctx, lx + 88 + 30, y + 46, 44, t, faces[h["id"]], cw)
    # 群头像（2×2）和聊天列表里的几行
    y = y0 + len(rows) * rowh + 20
    label(ctx, pad, y + 26, "群头像 · 聊天列表", 22, SOFT)
    y += 50
    gs = 88
    ctx.set_source_rgb(0x2A / 255, 0x33 / 255, 0x46 / 255)
    rounded(ctx, pad, y, gs, gs, gs * CORNER)
    ctx.fill()
    cell = (gs - 12) / 2
    for j, h in enumerate(rows[:4]):
        portrait(ctx, pad + 4 + (j % 2) * (cell + 4), y + 4 + (j // 2) * (cell + 4), cell, tile_of(h, sp), faces[h["id"]], cw, corner=0.22)
    cx = pad + gs + 40
    for j, h in enumerate(rows[:3]):
        rx = cx + j * 400
        ctx.set_source_rgb(*hex_rgb(CARD_DARK))
        rounded(ctx, rx, y - 10, 384, 108, 26)
        ctx.fill()
        portrait(ctx, rx + 18, y + 10, 68, tile_of(h, sp), faces[h["id"]], cw)
        label(ctx, rx + 104, y + 40, h["name"], 26, INK, cairo.FONT_WEIGHT_BOLD)
        label(ctx, rx + 104, y + 76, h.get("duty", "")[:12] + "…", 19, SOFT)
    surf.write_to_png(out)
    print("写好了", os.path.relpath(out, ROOT), W, H)


_NO_LINE_START = set("，。、；：？！）》」』”’,.;:?!)")


def wrap(ctx, text, width):
    """按字断行（中文没有空格）：量着宽度往下排。标点不放行首、英文单词和数字不拆开。"""
    tokens = re.findall(r"[A-Za-z0-9.%+\-]+|.", text)
    lines, cur = [], ""
    for tk in tokens:
        if ctx.text_extents(cur + tk).x_advance > width and cur.strip() and tk not in _NO_LINE_START:
            lines.append(cur)
            cur = tk.lstrip()
        else:
            cur += tk
    if cur:
        lines.append(cur)
    return lines


def personas(out, sp):
    """每位一张性格卡（和资料卡同样的内容）：头像、名字、性格标签、性格、说话方式、示例。"""
    rows = [h for h in agents() if h.get("on_duty", "true").lower() != "false"]
    cw = sp["crop"][2]
    W, pad, colw, gap = 1500, 48, 690, 24
    probe = cairo.Context(cairo.ImageSurface(cairo.FORMAT_ARGB32, 10, 10))
    probe.select_font_face(FONT)

    def card_height(h):
        probe.set_font_size(20)
        n = len(wrap(probe, "说话方式：" + h.get("voice", ""), colw - 60))
        probe.set_font_size(21)
        m = len(wrap(probe, h.get("sample", ""), colw - 84))
        return 186 + n * 30 + 64 + m * 31 + 34

    col_y = [pad + 100, pad + 100]
    placed = []
    for h in rows:
        ch = card_height(h)
        c = 0 if col_y[0] <= col_y[1] else 1
        placed.append((h, c, col_y[c], ch))
        col_y[c] += ch + gap
    H = max(col_y) + pad
    surf = cairo.ImageSurface(cairo.FORMAT_ARGB32, W, H)
    ctx = cairo.Context(surf)
    background(ctx, W, H)
    label(ctx, pad, pad + 34, "管家 2.0 · 每位的性格", 34, INK, cairo.FONT_WEIGHT_BOLD)
    label(ctx, pad, pad + 72, "资料卡上的样子：性格标签、性格、说话方式（进系统提示），示例只给人看", 20, SOFT)
    for h, c, y, ch in placed:
        x = pad + c * (colw + gap)
        ctx.set_source_rgb(*hex_rgb(CARD_DARK))
        rounded(ctx, x, y, colw, ch, 28)
        ctx.fill()
        if h.get("portrait"):
            portrait(ctx, x + 28, y + 28, 104, tile_of(h, sp), load(h["portrait"], sp["crop"]), cw)
        label(ctx, x + 154, y + 66, h["name"], 30, INK, cairo.FONT_WEIGHT_BOLD)
        base = hex_rgb(h["color"])
        ink = mix(base, (1, 1, 1), 0.45)
        tx = x + 154
        ctx.select_font_face(FONT, cairo.FONT_SLANT_NORMAL, cairo.FONT_WEIGHT_BOLD)
        ctx.set_font_size(19)
        for t in [s.strip() for s in h.get("traits", "").strip("[]").split(",") if s.strip()]:
            w = ctx.text_extents(t).x_advance + 26
            ctx.set_source_rgba(*base, 0.20)
            rounded(ctx, tx, y + 88, w, 34, 17)
            ctx.fill()
            label(ctx, tx + 13, y + 112, t, 19, ink, cairo.FONT_WEIGHT_BOLD)
            tx += w + 10
        yy = y + 170
        label(ctx, x + 30, yy, h.get("persona", ""), 23, INK)
        yy += 40
        ctx.select_font_face(FONT)
        ctx.set_font_size(20)
        for ln in wrap(ctx, "说话方式：" + h.get("voice", ""), colw - 60):
            label(ctx, x + 30, yy, ln, 20, (0.66, 0.70, 0.79))
            yy += 30
        ctx.set_font_size(21)
        lines = wrap(ctx, h.get("sample", ""), colw - 84)
        bh = 44 + len(lines) * 31
        ctx.set_source_rgba(*base, 0.14)
        rounded(ctx, x + 22, yy, colw - 44, bh, 16)
        ctx.fill()
        label(ctx, x + 40, yy + 28, "说话像这样（示例）", 16, SOFT)
        ly = yy + 60
        for ln in lines:
            label(ctx, x + 40, ly, ln, 21, INK)
            ly += 31
    surf.write_to_png(out)
    print("写好了", os.path.relpath(out, ROOT), W, H)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dicebear", help="含 node_modules/@dicebear/{core,notionists} 的目录；给了就重新生成 SVG")
    ap.add_argument("--out", default=os.path.join(ROOT, "docs/design"))
    a = ap.parse_args()
    sp = spec()
    if a.dicebear:
        generate_svgs(a.dicebear, sp)
    missing = [n for n in sp["portraits"] if not os.path.exists(os.path.join(PORTRAITS, n + ".svg"))]
    if missing:
        raise SystemExit(f"缺 SVG：{missing}（用 --dicebear 生成）")
    write_drawables(sp)
    overview(os.path.join(a.out, "agent_avatars.png"), sp)
    personas(os.path.join(a.out, "agent_personas.png"), sp)


if __name__ == "__main__":
    main()
