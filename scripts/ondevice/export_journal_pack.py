#!/usr/bin/env python3
"""导出日记包给手机端侧管家——转调 ai_faminy_llm 的正式发布器（契约 I3/X2，hearth.pack/1）。

日记包的唯一实现在 ai_faminy_llm/pipeline/publish_journal_pack.py（带质量关卡、每个文件的 sha256）；
这里只为兼容老用法保留同样的参数，原样转过去。旧实现已移到 _backup/（见 MANIFEST.md）。

用法（与以前相同）：
  export_journal_pack.py --server http://127.0.0.1:18081 --out /tmp/journal-pack [--max-sens private] [--push SERIAL]
需要先在电脑上起嵌入服务（与手机同一个 bge-small-zh GGUF）：
  llama-server -m bge-small-zh-v1.5-f16.gguf --embedding --pooling cls --port 18081
"""
import os
import sys
from pathlib import Path

FAMINY = Path(__file__).resolve().parents[3] / "ai_faminy_llm"
VENV_PY = Path("/data/family_ai/venv/bin/python")

if not (FAMINY / "pipeline" / "publish_journal_pack.py").exists():
    sys.exit(f"找不到 {FAMINY}/pipeline/publish_journal_pack.py：日记包由 ai_faminy_llm 发布，请先 clone 该仓库")
args = [a for a in sys.argv[1:] if a != "--split"]  # 新实现默认切段；--no-split 关掉
py = str(VENV_PY) if VENV_PY.exists() else sys.executable
os.chdir(FAMINY)
os.execv(py, [py, "-m", "pipeline.publish_journal_pack", *args])
