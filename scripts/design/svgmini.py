#!/usr/bin/env python3
"""够用的 SVG 小工具：读 DiceBear 出的头像 SVG（g 嵌套、translate / matrix 变换、填充的 path 和 rect），
画进 cairo（出设计稿），或者压平成 Android VectorDrawable（每个 path 已经乘好变换，不留 group）。

只支持头像里用到的：path（d、fill、fill-rule）、rect（x、y、width、height、rx、fill）、g（transform、fill、fill-rule 继承）。
mask、metadata、style 一律跳过（DiceBear 的 mask 只是把画面裁成正方形）。
"""
import math
import re
import xml.etree.ElementTree as ET

# ---------------------------------------------------------------- path → 绝对坐标的 M / L / C / Z
_NUM = re.compile(r"[-+]?(?:\d*\.\d+|\d+\.?)(?:[eE][-+]?\d+)?")


class _Scanner:
    def __init__(self, d):
        self.d, self.i = d, 0

    def _skip(self):
        while self.i < len(self.d) and self.d[self.i] in " ,\t\n\r":
            self.i += 1

    def cmd(self):
        self._skip()
        if self.i < len(self.d) and self.d[self.i].isalpha():
            c = self.d[self.i]
            self.i += 1
            return c
        return None

    def has_number(self):
        self._skip()
        return self.i < len(self.d) and (self.d[self.i].isdigit() or self.d[self.i] in "-+.")

    def num(self):
        self._skip()
        m = _NUM.match(self.d, self.i)
        if not m:
            raise ValueError(f"path 第 {self.i} 个字符处要一个数：{self.d[self.i:self.i + 12]!r}")
        self.i = m.end()
        return float(m.group(0))

    def flag(self):
        # 弧线的两个标志位可能挤在一起写（「001」）：一次只读一个字符
        self._skip()
        c = self.d[self.i]
        self.i += 1
        return c == "1"


def _arc(x1, y1, rx, ry, phi, large, sweep, x2, y2):
    """SVG 弧线（端点参数）→ 若干段三次贝塞尔（W3C SVG 附录 F.6）。"""
    if rx == 0 or ry == 0 or (x1 == x2 and y1 == y2):
        return [("L", x2, y2)]
    rx, ry = abs(rx), abs(ry)
    cp, sp = math.cos(math.radians(phi)), math.sin(math.radians(phi))
    dx, dy = (x1 - x2) / 2, (y1 - y2) / 2
    x1p, y1p = cp * dx + sp * dy, -sp * dx + cp * dy
    lam = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry)
    if lam > 1:
        rx, ry = rx * math.sqrt(lam), ry * math.sqrt(lam)
    num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
    den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
    co = math.sqrt(max(0.0, num / den)) * (-1 if large == sweep else 1)
    cxp, cyp = co * rx * y1p / ry, -co * ry * x1p / rx
    cx, cy = cp * cxp - sp * cyp + (x1 + x2) / 2, sp * cxp + cp * cyp + (y1 + y2) / 2

    def ang(ux, uy, vx, vy):
        return math.atan2(ux * vy - uy * vx, ux * vx + uy * vy)

    t1 = ang(1, 0, (x1p - cxp) / rx, (y1p - cyp) / ry)
    dt = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
    if not sweep and dt > 0:
        dt -= 2 * math.pi
    elif sweep and dt < 0:
        dt += 2 * math.pi
    n = max(1, int(math.ceil(abs(dt) / (math.pi / 2) - 1e-9)))
    step = dt / n
    k = 4 / 3 * math.tan(step / 4)
    out = []
    for j in range(n):
        a1, a2 = t1 + j * step, t1 + (j + 1) * step
        e1x, e1y, e2x, e2y = math.cos(a1), math.sin(a1), math.cos(a2), math.sin(a2)
        pts = []
        for ux, uy in ((e1x - k * e1y, e1y + k * e1x), (e2x + k * e2y, e2y - k * e2x), (e2x, e2y)):
            ux, uy = ux * rx, uy * ry
            pts += [cp * ux - sp * uy + cx, sp * ux + cp * uy + cy]
        out.append(("C", *pts))
    return out


def segments(d):
    """path 的 d → [('M',x,y) | ('L',x,y) | ('C',x1,y1,x2,y2,x,y) | ('Z',)]，全部是绝对坐标。"""
    s = _Scanner(d)
    out = []
    x = y = sx = sy = 0.0
    lc = None  # 上一段三次曲线的第二个控制点（S 用）
    lq = None  # 上一段二次曲线的控制点（T 用）
    last = None
    while True:
        c = s.cmd()
        if c is None:
            if not s.has_number() or last is None:
                break
            c = last  # 省略了命令字母：沿用上一个（M 之后的是 L）
        rel, C = c.islower(), c.upper()
        if C == "Z":
            out.append(("Z",))
            x, y = sx, sy
            lc = lq = None
            last = c
            continue
        if C == "M":
            nx, ny = s.num(), s.num()
            if rel:
                nx, ny = x + nx, y + ny
            out.append(("M", nx, ny))
            x, y, sx, sy = nx, ny, nx, ny
            lc = lq = None
            last = "l" if rel else "L"
            continue
        if C == "L":
            nx, ny = s.num(), s.num()
            if rel:
                nx, ny = x + nx, y + ny
            out.append(("L", nx, ny))
            x, y = nx, ny
            lc = lq = None
        elif C == "H":
            nx = s.num()
            x = x + nx if rel else nx
            out.append(("L", x, y))
            lc = lq = None
        elif C == "V":
            ny = s.num()
            y = y + ny if rel else ny
            out.append(("L", x, y))
            lc = lq = None
        elif C == "C":
            a = [s.num() for _ in range(6)]
            if rel:
                a = [a[0] + x, a[1] + y, a[2] + x, a[3] + y, a[4] + x, a[5] + y]
            out.append(("C", *a))
            lc, lq = (a[2], a[3]), None
            x, y = a[4], a[5]
        elif C == "S":
            a = [s.num() for _ in range(4)]
            if rel:
                a = [a[0] + x, a[1] + y, a[2] + x, a[3] + y]
            c1 = (2 * x - lc[0], 2 * y - lc[1]) if lc else (x, y)
            out.append(("C", c1[0], c1[1], *a))
            lc, lq = (a[0], a[1]), None
            x, y = a[2], a[3]
        elif C in "QT":
            if C == "Q":
                qx, qy, nx, ny = [s.num() for _ in range(4)]
                if rel:
                    qx, qy, nx, ny = qx + x, qy + y, nx + x, ny + y
            else:
                nx, ny = s.num(), s.num()
                if rel:
                    nx, ny = nx + x, ny + y
                qx, qy = (2 * x - lq[0], 2 * y - lq[1]) if lq else (x, y)
            out.append(("C", x + 2 / 3 * (qx - x), y + 2 / 3 * (qy - y), nx + 2 / 3 * (qx - nx), ny + 2 / 3 * (qy - ny), nx, ny))
            lq, lc = (qx, qy), None
            x, y = nx, ny
        elif C == "A":
            rx, ry, phi = s.num(), s.num(), s.num()
            large, sweep = s.flag(), s.flag()
            nx, ny = s.num(), s.num()
            if rel:
                nx, ny = nx + x, ny + y
            out += _arc(x, y, rx, ry, phi, large, sweep, nx, ny)
            x, y = nx, ny
            lc = lq = None
        else:
            raise ValueError(f"不支持的 path 命令 {c}")
        last = c
    return out


# ---------------------------------------------------------------- 仿射变换（a b c d e f，同 SVG matrix）
IDENT = (1.0, 0.0, 0.0, 1.0, 0.0, 0.0)


def mul(m, n):
    """m · n：先做 n，再做 m。"""
    a, b, c, d, e, f = m
    a2, b2, c2, d2, e2, f2 = n
    return (a * a2 + c * b2, b * a2 + d * b2, a * c2 + c * d2, b * c2 + d * d2, a * e2 + c * f2 + e, b * e2 + d * f2 + f)


def parse_transform(t):
    m = IDENT
    for name, args in re.findall(r"([a-zA-Z]+)\s*\(([^)]*)\)", t or ""):
        v = [float(x) for x in _NUM.findall(args)]
        if name == "translate":
            n = (1, 0, 0, 1, v[0], v[1] if len(v) > 1 else 0)
        elif name == "scale":
            n = (v[0], 0, 0, v[1] if len(v) > 1 else v[0], 0, 0)
        elif name == "matrix":
            n = tuple(v)
        elif name == "rotate":
            r = math.radians(v[0])
            n = (math.cos(r), math.sin(r), -math.sin(r), math.cos(r), 0, 0)
            if len(v) == 3:
                n = mul(mul((1, 0, 0, 1, v[1], v[2]), n), (1, 0, 0, 1, -v[1], -v[2]))
        else:
            raise ValueError(f"不支持的变换 {name}")
        m = mul(m, n)
    return m


def apply(m, x, y):
    a, b, c, d, e, f = m
    return a * x + c * y + e, b * x + d * y + f


def transform_segs(segs, m):
    out = []
    for sg in segs:
        if sg[0] == "Z":
            out.append(sg)
        elif sg[0] in "ML":
            out.append((sg[0], *apply(m, sg[1], sg[2])))
        else:
            p = []
            for i in range(1, 7, 2):
                p += apply(m, sg[i], sg[i + 1])
            out.append(("C", *p))
    return out


def rect_segs(x, y, w, h, rx=0.0, ry=None):
    ry = rx if ry is None else ry
    rx, ry = min(rx, w / 2), min(ry, h / 2)
    if rx <= 0 or ry <= 0:
        return [("M", x, y), ("L", x + w, y), ("L", x + w, y + h), ("L", x, y + h), ("Z",)]
    k = 0.5522847498
    return [
        ("M", x + rx, y), ("L", x + w - rx, y), ("C", x + w - rx + k * rx, y, x + w, y + ry - k * ry, x + w, y + ry),
        ("L", x + w, y + h - ry), ("C", x + w, y + h - ry + k * ry, x + w - rx + k * rx, y + h, x + w - rx, y + h),
        ("L", x + rx, y + h), ("C", x + rx - k * rx, y + h, x, y + h - ry + k * ry, x, y + h - ry),
        ("L", x, y + ry), ("C", x, y + ry - k * ry, x + rx - k * rx, y, x + rx, y), ("Z",),
    ]


# ---------------------------------------------------------------- SVG → 一串「填充的形状」
class Shape:
    def __init__(self, segs, fill, evenodd):
        self.segs, self.fill, self.evenodd = segs, fill, evenodd


def _tag(e):
    return e.tag.split("}")[-1]


def parse(svg_text):
    """→ (viewBox 宽, 高, [Shape])。坐标已经乘好所有变换。"""
    root = ET.fromstring(svg_text)
    vb = [float(v) for v in _NUM.findall(root.get("viewBox", "0 0 100 100"))]
    shapes = []

    def walk(e, m, fill, evenodd):
        tag = _tag(e)
        if tag in ("mask", "metadata", "defs", "title", "desc", "clipPath"):
            return
        m = mul(m, parse_transform(e.get("transform")))
        fill = e.get("fill", fill)
        evenodd = (e.get("fill-rule") == "evenodd") if e.get("fill-rule") else evenodd
        if tag == "path" and fill not in (None, "none"):
            shapes.append(Shape(transform_segs(segments(e.get("d", "")), m), fill, evenodd))
        elif tag == "rect" and fill not in (None, "none"):
            g = lambda k, dflt=0.0: float(e.get(k, dflt))
            shapes.append(Shape(transform_segs(rect_segs(g("x"), g("y"), g("width"), g("height"), g("rx"), float(e.get("ry", e.get("rx", 0)))), m), fill, evenodd))
        for ch in e:
            walk(ch, m, fill, evenodd)

    # SVG 里没写 fill 的默认是黑色（Material 图标就是这样）
    walk(root, (1, 0, 0, 1, -vb[0], -vb[1]), root.get("fill", "#000"), False)
    return vb[2], vb[3], shapes


def bbox(segs):
    xs, ys = [], []
    for sg in segs:
        if sg[0] != "Z":
            xs += sg[1::2]
            ys += sg[2::2]
    return (min(xs), min(ys), max(xs), max(ys)) if xs else (0, 0, 0, 0)


def crop(shapes, x, y, w, h):
    """平移到 (x, y) 为原点，去掉完全落在 w×h 以外的形状（裁剪交给画布或 VectorDrawable 的视口）。"""
    out = []
    m = (1, 0, 0, 1, -x, -y)
    for sh in shapes:
        segs = transform_segs(sh.segs, m)
        x0, y0, x1, y1 = bbox(segs)
        if x1 < 0 or y1 < 0 or x0 > w or y0 > h:
            continue
        out.append(Shape(segs, sh.fill, sh.evenodd))
    return out


def hex_rgba(h):
    h = h.strip().lstrip("#")
    if len(h) == 3:
        h = "".join(c * 2 for c in h)
    r, g, b = (int(h[i:i + 2], 16) / 255 for i in (0, 2, 4))
    a = int(h[6:8], 16) / 255 if len(h) == 8 else 1.0
    return r, g, b, a


# ---------------------------------------------------------------- 画进 cairo / 压成 VectorDrawable
def draw(ctx, shapes, x, y, size, vw, vh=None, ink=None):
    """把形状画进 (x, y, size, size) 的方块。ink：把黑色（#000）换成这个颜色（rgb 元组），其余不变。"""
    import cairo

    vh = vh or vw
    ctx.save()
    ctx.translate(x, y)
    ctx.scale(size / vw, size / vh)
    for sh in shapes:
        ctx.new_path()
        for sg in sh.segs:
            if sg[0] == "M":
                ctx.move_to(sg[1], sg[2])
            elif sg[0] == "L":
                ctx.line_to(sg[1], sg[2])
            elif sg[0] == "C":
                ctx.curve_to(*sg[1:])
            else:
                ctx.close_path()
        r, g, b, a = hex_rgba(sh.fill)
        if ink is not None and (r, g, b) == (0, 0, 0):
            r, g, b = ink
        ctx.set_source_rgba(r, g, b, a)
        ctx.set_fill_rule(cairo.FILL_RULE_EVEN_ODD if sh.evenodd else cairo.FILL_RULE_WINDING)
        ctx.fill()
    ctx.restore()


def _fmt(v):
    s = f"{v:.1f}"
    s = s.rstrip("0").rstrip(".") if "." in s else s
    return "0" if s in ("-0", "") else s


def path_data(segs):
    out = []
    for sg in segs:
        if sg[0] == "Z":
            out.append("Z")
        else:
            out.append(sg[0] + " ".join(_fmt(v) for v in sg[1:]))
    return "".join(out)


def vector_drawable(shapes, vw, vh, dp=96, comment=None, colors=None):
    """→ VectorDrawable XML。colors：{原颜色(小写 #rrggbb): 新颜色}，用来换主题色。"""
    def norm(c):
        r, g, b, a = hex_rgba(c)
        return "#%02X%02X%02X" % (round(r * 255), round(g * 255), round(b * 255)) if a >= 1 else "#%02X%02X%02X%02X" % (round(a * 255), round(r * 255), round(g * 255), round(b * 255))

    lines = ['<?xml version="1.0" encoding="utf-8"?>']
    if comment:
        lines.append(f"<!-- {comment} -->")
    # 手绘的线条路径很长：VectorPath 提示（长路径影响首次绘制）不适用于这种只画一次就缓存的小头像
    lines.append(
        '<vector xmlns:android="http://schemas.android.com/apk/res/android" xmlns:tools="http://schemas.android.com/tools" tools:ignore="VectorPath"'
        f' android:width="{dp}dp" android:height="{dp}dp" android:viewportWidth="{_fmt(vw)}" android:viewportHeight="{_fmt(vh)}">'
    )
    for sh in shapes:
        c = norm(sh.fill)
        if colors:
            c = colors.get(c.lower(), c)
        fill_type = ' android:fillType="evenOdd"' if sh.evenodd else ""
        lines.append(f'    <path android:fillColor="{c}"{fill_type} android:pathData="{path_data(sh.segs)}" />')
    lines.append("</vector>")
    return "\n".join(lines) + "\n"
