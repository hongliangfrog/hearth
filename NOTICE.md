# 第三方组件

端侧管家使用了以下开源组件，各自遵循其许可证：

- llama.cpp（`llama-server`，MIT）：本机推理，编译为 `libllama-server.so` 打入安装包。
- Qwen3.5 系列模型（Apache-2.0，unsloth GGUF 量化版）与 bge-small-zh-v1.5（MIT，CompendiumLabs GGUF 版）：运行时下载或导入，不随安装包分发。
- SQLCipher for Android（`net.zetetic:sqlcipher-android`，BSD-style）：本机数据库加密。
- ML Kit 文字识别（中文，捆绑模型）：本机 OCR。
- SKILL.md 格式沿用 Agent Skills 开放约定；工具接口形态参考 MCP（Model Context Protocol）。
- 智能体头像：Notionists（设计 Zoish，CC0 1.0），用 DiceBear（MIT）按 `scripts/design/portraits.json` 生成后转成 VectorDrawable；没有头像时的图标用 Material Icons（Apache-2.0）。
