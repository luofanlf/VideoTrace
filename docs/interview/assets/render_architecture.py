#!/usr/bin/env python3
"""Render the one-page VideoTrace architecture diagram to PNG and SVG.

Coordinates are authored at 1x (2200x1500); both outputs are scaled 2x for
crisp text. The same primitive list feeds Pillow and a hand-written SVG so the
two files stay in sync.
"""
from __future__ import annotations

import subprocess
import sys
from dataclasses import dataclass, field
from pathlib import Path
from xml.sax.saxutils import escape

try:
    from PIL import Image, ImageDraw, ImageFont
except ImportError:  # pragma: no cover
    subprocess.run([sys.executable, "-m", "pip", "install", "--quiet", "Pillow"], check=True)
    from PIL import Image, ImageDraw, ImageFont

W, H = 2200, 1500
S = 2  # supersampling

FONT_PATH = "/System/Library/Fonts/Hiragino Sans GB.ttc"
OUT = Path(__file__).resolve().parent

BG = "#F7F8FA"
INK = "#1F2933"
MUTED = "#5B6773"
LINE = "#B7C2CE"

WRITE_FILL = "#EEF3FB"
WRITE_STROKE = "#C4D6EF"
WRITE_ACCENT = "#2F5D9E"
READ_FILL = "#EDF7F1"
READ_STROKE = "#BFE0CF"
READ_ACCENT = "#2C7A57"
BAND_FILL = "#F0F2F5"
BAND_STROKE = "#D3DAE2"
EXT_FILL = "#FFF8EA"
EXT_STROKE = "#E7CB93"

_fonts: dict[tuple[int, int], ImageFont.FreeTypeFont] = {}


def font(size: int, weight: int = 0) -> ImageFont.FreeTypeFont:
    key = (size, weight)
    if key not in _fonts:
        _fonts[key] = ImageFont.truetype(FONT_PATH, size * S, index=weight)
    return _fonts[key]


@dataclass
class Canvas:
    ops: list[tuple] = field(default_factory=list)

    def rect(self, x, y, w, h, r=8, fill="#fff", stroke=None, width=1, dash=None):
        self.ops.append(("rect", x, y, w, h, r, fill, stroke, width, dash))

    def text(self, x, y, s, size=18, color=INK, weight=0, anchor="left"):
        self.ops.append(("text", x, y, s, size, color, weight, anchor))

    def line(self, x1, y1, x2, y2, color=LINE, width=2, dash=None, arrow=False):
        self.ops.append(("line", x1, y1, x2, y2, color, width, dash, arrow))

    def circle(self, cx, cy, r, fill, stroke=None):
        self.ops.append(("circle", cx, cy, r, fill, stroke))


def text_width(s: str, size: int, weight: int = 0) -> float:
    return font(size, weight).getlength(s) / S


def fit(s: str, size: int, max_width: float, weight: int = 0) -> int:
    while size > 12 and text_width(s, size, weight) > max_width:
        size -= 1
    return size


def draw_text_pil(draw: ImageDraw.ImageDraw, x, y, s, size, color, weight, anchor):
    f = font(size, weight)
    w = f.getlength(s) / S
    dx = 0 if anchor == "left" else (-w / 2 if anchor == "center" else -w)
    draw.text(((x + dx) * S, y * S), s, font=f, fill=color)


def render_png(c: Canvas, path: Path):
    img = Image.new("RGB", (W * S, H * S), BG)
    draw = ImageDraw.Draw(img)
    for op in c.ops:
        kind = op[0]
        if kind == "rect":
            _, x, y, w, h, r, fill, stroke, width, dash = op
            draw.rounded_rectangle(
                (x * S, y * S, (x + w) * S, (y + h) * S),
                radius=r * S, fill=fill, outline=stroke, width=width * S,
            )
        elif kind == "text":
            draw_text_pil(draw, *op[1:])
        elif kind == "line":
            _, x1, y1, x2, y2, color, width, dash, arrow = op
            if dash:
                draw_dashed(draw, x1, y1, x2, y2, color, width, dash)
            else:
                draw.line((x1 * S, y1 * S, x2 * S, y2 * S), fill=color, width=width * S)
            if arrow:
                draw_arrow_pil(draw, x1, y1, x2, y2, color, width)
        elif kind == "circle":
            _, cx, cy, r, fill, stroke = op
            draw.ellipse(((cx - r) * S, (cy - r) * S, (cx + r) * S, (cy + r) * S),
                         fill=fill, outline=stroke, width=2 * S)
    img.save(path, "PNG", optimize=True)


def draw_dashed(draw, x1, y1, x2, y2, color, width, dash):
    import math
    dash = float(str(dash).split()[0])
    total = math.hypot(x2 - x1, y2 - y1)
    if total == 0:
        return
    ux, uy = (x2 - x1) / total, (y2 - y1) / total
    pos = 0.0
    on = True
    while pos < total:
        seg = min(dash, total - pos)
        if on:
            draw.line(((x1 + ux * pos) * S, (y1 + uy * pos) * S,
                       (x1 + ux * (pos + seg)) * S, (y1 + uy * (pos + seg)) * S),
                      fill=color, width=width * S)
        pos += seg
        on = not on


def draw_arrow_pil(draw, x1, y1, x2, y2, color, width):
    import math
    size = 9
    angle = math.atan2(y2 - y1, x2 - x1)
    for sign in (1, -1):
        a = angle + sign * math.radians(26)
        draw.line(((x2 - size * math.cos(a)) * S, (y2 - size * math.sin(a)) * S,
                   x2 * S, y2 * S), fill=color, width=width * S)


def render_svg(c: Canvas, path: Path):
    parts = [f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}">',
             f'<rect width="{W}" height="{H}" fill="{BG}"/>',
             f'<g font-family="Hiragino Sans GB, PingFang SC, Microsoft YaHei, sans-serif">']
    for op in c.ops:
        kind = op[0]
        if kind == "rect":
            _, x, y, w, h, r, fill, stroke, width, dash = op
            style = f'fill="{fill}"'
            if stroke:
                style += f' stroke="{stroke}" stroke-width="{width}"'
            if dash:
                style += f' stroke-dasharray="{dash}"'
            parts.append(f'<rect x="{x}" y="{y}" width="{w}" height="{h}" rx="{r}" {style}/>')
        elif kind == "text":
            _, x, y, s, size, color, weight, anchor = op
            f = font(size, weight)
            w = f.getlength(s)
            dx = 0 if anchor == "left" else (-w / 2 if anchor == "center" else -w)
            baseline = y + f.getmetrics()[0] / S
            parts.append(
                f'<text x="{x + dx / S:.1f}" y="{baseline:.1f}" font-size="{size}" '
                f'fill="{color}" font-weight="{600 if weight else 400}">{escape(s)}</text>')
        elif kind == "line":
            _, x1, y1, x2, y2, color, width, dash, arrow = op
            d = f' stroke-dasharray="{dash}"' if dash else ""
            parts.append(f'<line x1="{x1}" y1="{y1}" x2="{x2}" y2="{y2}" stroke="{color}" '
                         f'stroke-width="{width}"{d} stroke-linecap="round"/>')
            if arrow:
                import math
                size = 9
                angle = math.atan2(y2 - y1, x2 - x1)
                pts = []
                for sign in (1, -1):
                    a = angle + sign * math.radians(26)
                    pts.append(f"{x2 - size * math.cos(a):.1f},{y2 - size * math.sin(a):.1f}")
                pts.append(f"{x2},{y2}")
                parts.append(f'<polygon points="{" ".join(pts)}" fill="{color}"/>')
        elif kind == "circle":
            _, cx, cy, r, fill, stroke = op
            style = f'fill="{fill}"'
            if stroke:
                style += f' stroke="{stroke}" stroke-width="2"'
            parts.append(f'<circle cx="{cx}" cy="{cy}" r="{r}" {style}/>')
    parts.append("</g></svg>")
    path.write_text("\n".join(parts), encoding="utf-8")


def card(c: Canvas, x, y, w, h, number, title, lines, accent, badge=None):
    c.rect(x, y, w, h, 12, "#FFFFFF", LINE, 1)
    c.rect(x, y, 6, h, 3, accent, None)
    c.circle(x + 34, y + 30, 15, accent)
    c.text(x + 34, y + 20, str(number), 17, "#FFFFFF", 1, "center")
    size = fit(title, 22, w - 150, 1)
    c.text(x + 60, y + 17, title, size, INK, 1)
    if badge:
        c.text(x + w - 20, y + 21, badge, 15, accent, 1, "right")
    body_size = 16
    max_w = w - 90
    for i, line in enumerate(lines):
        s = fit(line, body_size, max_w)
        c.text(x + 60, y + 58 + i * 25, line, s, MUTED)
    if len(lines) > 0:
        pass


def chip(c: Canvas, x, y, w, h, title, lines, accent=EXT_STROKE):
    c.rect(x, y, w, h, 10, "#FFFFFF", accent, 1)
    c.text(x + 14, y + 12, title, fit(title, 17, w - 28, 1), INK, 1)
    for i, line in enumerate(lines):
        c.text(x + 14, y + 40 + i * 22, line, fit(line, 14, w - 28), MUTED)


def arrow_v(c, x, y1, y2, color=LINE, dash=None, label=None):
    c.line(x, y1, x, y2, color, 2, dash, True)
    if label:
        c.text(x + 10, (y1 + y2) / 2 - 10, label, 13, MUTED)


def main():
    c = Canvas()

    # ---- header -------------------------------------------------------
    c.text(70, 44, "VideoTrace 架构总览", 40, INK, 1)
    c.text(70, 96, "写链路发布 (taskId + generation) 到 MySQL，读链路只读已发布结果；MySQL 是唯一事实源，Qdrant / Lucene / Redis 均可重建",
           17, MUTED)

    # ---- lanes --------------------------------------------------------
    c.rect(50, 135, 1040, 1095, 16, WRITE_FILL, WRITE_STROKE, 2)
    c.rect(1110, 135, 1040, 1095, 16, READ_FILL, READ_STROKE, 2)
    c.text(80, 158, "写链路：上传 → 解析 → 发布", 24, WRITE_ACCENT, 1)
    c.text(1140, 158, "读链路：路由 → 检索 → 作答", 24, READ_ACCENT, 1)
    c.text(1140, 194, "只读已发布快照（taskId + generation）", 14, READ_ACCENT, 1)

    # ---- write lane cards --------------------------------------------
    wx, ww = 80, 980
    card(c, wx, 220, ww, 140, 1, "上传与秒传",
         ["5 MiB 分片 · 3 并发；一次遍历算出整文件 MD5 + 每片 MD5（Web Worker）",
          "Redis 记已确认分片（24 h）→ MinIO compose → 合并后流式复算整文件 MD5",
          "media_file 唯一键 = 内容 MD5：断点续传 / 秒传 / 原片过期后恢复同一 mediaId"],
         WRITE_ACCENT, "MinIO · Redis · MySQL")
    arrow_v(c, wx + ww / 2, 360, 392)
    card(c, wx, 392, ww, 112, 2, "提交与 Outbox",
         ["锁 media 行 → (内容 MD5, 解析版本) 去重；已有任务直接复用，不扣令牌",
          "同一事务写 parse_task + parse_outbox，返回 202；入口令牌桶 20 容量 / 10 QPS"],
         WRITE_ACCENT, "MySQL")
    arrow_v(c, wx + ww / 2, 504, 536, dash="7 6", label="异步")
    card(c, wx, 536, ww, 112, 3, "RocketMQ 调度",
         ["Outbox 每 500 ms 扫描；topic/group 后缀 = 解析版本，旧消息不会被新解析器消费",
          "消费端 Redisson 锁 + 终态双检 + generation 栅栏；拿不到锁直接让出，15 min 后重投"],
         WRITE_ACCENT, "RocketMQ · Redis")
    arrow_v(c, wx + ww / 2, 648, 680)
    card(c, wx, 680, ww, 150, 4, "双路并行解析",
         ["CompletableFuture：ASR（30 s 段）｜抽帧 12/窗 + OCR 4 张/批，thenCombine 等两路都结束",
          "信号量限 2 个视频、4 个专用线程；证据统一编号 F/O/T，全部使用原片时间",
          "FFmpeg 900 s 超时强制 kill；临时目录在两路结束后才清理"],
         WRITE_ACCENT, "DeepSeek · FFmpeg")
    arrow_v(c, wx + ww / 2, 830, 862)
    card(c, wx, 862, ww, 140, 5, "章节 / 大纲与发布",
         ["legacy：每 120 s 一章，Writer → 证据校验 → Critic → 最多 1 次修订",
          "timeline：300 s/批摘要 → 合并 3–15 章；单事务发布 timeline + chapters + index job",
          "generation 不匹配则整体回滚，不留下半成品"],
         WRITE_ACCENT, "DeepSeek · MySQL")
    arrow_v(c, wx + ww / 2, 1002, 1034)
    card(c, wx, 1034, ww, 150, 6, "索引构建",
         ["Qdrant：BGE-M3 dense 1024 维，payload 按 task_id + generation + kind 过滤",
          "Lucene：CJK 二元分词 + BM25(k1=1.2, b=0.75)，堆内索引，LRU 32",
          "租约领取（SKIP LOCKED）；text_hash 相同跳过 embed；确定性 UUIDv5 幂等 upsert"],
         WRITE_ACCENT, "Qdrant · Lucene · BGE-M3")

    # ---- read lane cards ---------------------------------------------
    rx, rw = 1140, 980
    card(c, rx, 220, rw, 130, 1, "会话与意图",
         ["会话绑定 taskId + generation；同一会话行锁串行，多会话可并存",
          "社交/视频分流；追问改写检索词；topicStart 限定话题范围"],
         READ_ACCENT, "MySQL")
    arrow_v(c, rx + rw / 2, 350, 382)
    card(c, rx, 382, rw, 130, 2, "检索路由",
         ["显式时间 → 时间轴直查（不走向量）；总结/跨章 → 全片",
          "单章 → 选章 ≤2；选章失败自动回退全片（规则路由，无额外模型调用）"],
         READ_ACCENT, "MySQL")
    arrow_v(c, rx + rw / 2, 512, 544)
    card(c, rx, 544, rw, 140, 3, "混合检索",
         ["Dense top12 + BM25 top12 → RRF(k=60) → 前 8 行 + 邻行，最多 12 行",
          "两通道独立降级：向量不可用仍可 BM25 / 时间直查；索引未 READY 自动跳过 dense"],
         READ_ACCENT, "Qdrant · Lucene · BGE-M3")
    arrow_v(c, rx + rw / 2, 684, 716)
    card(c, rx, 716, rw, 140, 4, "上下文与记忆",
         ["三层记忆：最近两轮｜上一轮引用按 seq 回表｜滚动抽取摘要（摘要不可引用）",
          "8k 字符分 section 拼装，证据优先；token 预算只做观测，L1–L3 压缩默认关闭"],
         READ_ACCENT, "MySQL")
    arrow_v(c, rx + rw / 2, 856, 888)
    card(c, rx, 888, rw, 160, 5, "作答：one-shot 或 ReAct",
         ["JSON 契约：answer + citations + needsFrames；正文 [#n] 与 citations 双向校验",
          "ReAct（opt-in）四工具：search / read_range / read_chapter / read_frames",
          "预算 3 轮 · 3 工具 · 2 原帧 · 4 次模型 · 20 s；任何失败回退 one-shot"],
         READ_ACCENT, "DeepSeek")
    arrow_v(c, rx + rw / 2, 1048, 1080)
    card(c, rx, 1080, rw, 104, 6, "回答与 trace",
         ["引用 = 时间区间 + 原帧 URL；qa_agent_run.trace_json 落库",
          "前端「调查过程」默认折叠，刷新后按 message 恢复"],
         READ_ACCENT, "MySQL")

    # ---- storage / external band --------------------------------------
    c.rect(50, 1250, 2100, 200, 16, BAND_FILL, BAND_STROKE, 2)
    c.text(80, 1266, "共享状态与外部依赖", 21, INK, 1)
    c.text(300, 1272, "MySQL 存事实；其余为可重建的派生数据或外部服务", 15, MUTED)

    chips = [
        ("MySQL 8", ["media_file / parse_task / outbox", "evidence / timeline / conversation"]),
        ("Redis", ["上传会话与分片 · 令牌桶", "解析锁 · 查询向量缓存"]),
        ("MinIO", ["chunks/ · videos/", "parse-frames/{task}/{gen}/"]),
        ("RocketMQ", ["版本化 topic / group", "至少一次 · 失败重投"]),
        ("Qdrant", ["章节 / 时间轴向量", "task + generation 过滤"]),
        ("Lucene", ["堆内 BM25 索引", "LRU 32 · 重启 warm"]),
        ("DeepSeek", ["ASR · OCR · Chat", "解析调用每步 3 次 · 退避"]),
        ("BGE-M3 / Ollama", ["1024 维 dense", "换模型 = 换集合"]),
    ]
    cw, gap, cy, ch = 245, 15, 1310, 116
    x = 65
    for title, lines in chips:
        chip(c, x, cy, cw, ch, title, lines)
        x += cw + gap

    # small legend
    c.line(80, 1472, 130, 1472, LINE, 2, None, True)
    c.text(140, 1462, "同步数据流", 14, MUTED)
    c.line(260, 1472, 310, 1472, LINE, 2, "7 6", True)
    c.text(320, 1462, "异步 / 事件", 14, MUTED)
    c.text(2130, 1462, "源：docs/interview/architecture.md · 生成脚本 assets/render_architecture.py", 13, MUTED, 0, "right")

    render_png(c, OUT / "architecture.png")
    render_svg(c, OUT / "architecture.svg")
    print("wrote", OUT / "architecture.png", OUT / "architecture.svg")


if __name__ == "__main__":
    main()
