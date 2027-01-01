# D-0：端侧运行时选型协议与发布清单

> 升级需求：[UPGRADE_REQUIREMENTS.md §3 D-0/D-1/D-2](UPGRADE_REQUIREMENTS.md)
> 日期：2026-10-06 ｜ 状态：协议就绪，待目标真机实测
> 目标机型：**荣耀 Magic 6**（16GB，骁龙 8 Gen 3，Android 14）——模型目录已按 16GB 加 4B 档

## 1. 目标

把「端侧运行时选型」从一句计划变成一次 15 分钟的真机操作：接运行时 → 跑基准 → 对照阈值出结论 → 发布模型档位。**结论不达标就等运行时/模型优化，不硬上。**

## 2. 选型判定（写死在 `DeviceBenchmark.passes` 里，与本文一致）

| 机型内存 | 首字延迟 | 生成速度      | 判定               |
| -------- | -------- | ------------- | ------------------ |
| ≥ 8GB    | < 1.5s   | ≥ 12 tokens/s | 达标               |
| 6–8GB    | < 2.5s   | ≥ 6 tokens/s  | 达标（限 0.6B 档） |

三项固定负载（harness 内置）：短对话、长输入（账单摘要）、工具 JSON 解析。任何一项不达标即整档不达标。

## 3. 实测步骤（在目标手机上）

1. **接运行时**（三选一，先测最顺的）：
   - **MNN-LLM**（首选：Qwen 官方端侧支持、中文生态）：`apps/android` 新建 `core/ondevice-mnn` 模块，依赖 MNN-LLM AAR，实现 `OnDeviceRuntime`（`core/data/src/main/kotlin/com/hearth/core/data/ondevice/OnDeviceLlmHolder.kt` 中的接口）；
   - **LiteRT-LM**（Google 官方路线）；
   - **llama.cpp JNI**（兜底）。
   - 实现 `META-INF/services/com.hearth.core.data.ondevice.OnDeviceRuntime` 注册，App 主工程不直接依赖推理库（见 D-1）。
2. **下载模型**：从 `DeviceModelManager.DEVICE_MODEL_CATALOG` 的地址下载 Qwen3 1.7B/0.6B 量化档。
3. **跑基准**：`DeviceBenchmark.run(llm)`，记录 `Result`（首字、tokens/s、三项负载）。
4. **稳定性**：连跑 10 次短对话，观察内存（`Debug.MemoryInfo`）与温度；后台切换大应用后回前台，确认自动释放与重载（D-5 电池策略）。
5. 把下表填好提交到本目录（文件名 `D0-results-<机型>.md`）。

## 4. 结果记录表模板

| 项                         | 值                            |
| -------------------------- | ----------------------------- |
| 机型 / 内存 / SoC          | 例：Pixel 8 / 8GB / Tensor G3 |
| 运行时 / 版本              | 例：mnn 1.x                   |
| 模型 / 量化                | 例：qwen3-1.7b-q4             |
| 短对话：首字 / tokens/s    |                               |
| 长输入：首字 / tokens/s    |                               |
| 工具 JSON：正确率（10 次） |                               |
| 连跑 10 次后的内存 / 温度  |                               |
| **结论**                   | 达标 / 不达标（原因）         |

## 5. 发布清单（达标后）

- [ ] `DeviceModelManager.DEVICE_MODEL_CATALOG` 填入实测模型的 `url` 与 `sha256`（`sha256sum <模型文件>`）；校验和为空的档位禁止下载，这是防装错权重的一道闸。
- [ ] `docs/adr/` 记录选型决定与 benchmark 数据（含不选的备胎及原因）。
- [ ] `OnDeviceLlmHolder` 自动加载运行时后，「手机直连云端」页的端侧状态会变为"运行时就绪"；在设置页开放模型下载（Wi-Fi 约束）。
- [ ] 把 D-3a（离线兜底问答）的验收用例过一遍（飞行模式 + 已配对）。

## 6. 不达标怎么办

- 首字慢 → 换更小档位（0.6B）、或运行时开启 KV cache 预热（`warmUp`）；
- 速度慢 → 换 INT8/INT4 更激进量化、或换 MNN-LLM 的 tokenizer 缓存路径；
- 都不行 → 端侧只保留 D-3d（出网脱敏）与 D-3b（离线记录入队，纯规则/服务端解析），对话兜底完全交给直连云端。这是产品上完全可接受的落点：**离线时的第一优先级是"交代的事不丢"，不是"离线也能聊"。**
