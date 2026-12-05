# 检索实验 Python 打分与 Java 对分脚本

本目录将原本写在 `jd-rag-resume-backend/src/test/java/com/arthur/jdragresume/rag/ThresholdSweepExperimentTests.java` 里的检索打分与汇总逻辑用 Python 标准库重写，并保留原有 Java 打分代码不变，支持用同一批 Java 检索结果（`experiments/threshold-sweep/logs/retrieve-raw.jsonl`）逐条核对分数。

## 文件说明

- `retrieval_scoring.py`：核心打分与汇总模块及 CLI（复刻 `scorePair`、`aggregate`、`chunk-scores`、`selectRagEvidence`、`scoreAblationPair`、`aggregateAblationRows` 及 CSV/JSON/Markdown 输出）。
- `compare_java_scores.py`：用同一批检索结果跑 Python 打分，并逐条、逐字段比对 Java 基准结果。
- `test_retrieval_scoring.py`：单元测试与 Java 基准零误差回归测试（纯标准库 `unittest`，无第三方依赖）。

## 用法

1. **逐条对分（Java vs Python，零误差校验）**：

```powershell
python experiments/scoring/compare_java_scores.py --abs-tol 0
```

会基于 `experiments/threshold-sweep/logs/retrieve-raw.jsonl` 同一批检索结果核对：
- `threshold-sweep/results/pair-by-threshold.json` 与 `retrieve-raw.jsonl` 内嵌 `metrics`（198 条 × 28 字段）
- `threshold-sweep/results/threshold-metrics.json`（11 档阈值 × 28 字段）
- `threshold-sweep/results/chunk-scores.csv`、`pair-by-threshold.csv`、`threshold-metrics.csv`（逐行逐字符比对）
- `rag-ablation/results/pair-metrics.json` 与 `config-metrics.json` 中 `chunkSize=900` 分片（288 条配对 + 16 档配置；默认使用 `--ablation-line-ending crlf` 对齐已提交 Java 基准在 Windows 检出下记录的换行字节，避免 Linux/CI 检出 LF 时误报差异）

2. **用 Python 独立重算并输出到自定义目录（不覆盖 Java 原始结果）**：

```powershell
python experiments/scoring/retrieval_scoring.py --output-dir experiments/scoring/.out
```

3. **运行单元测试**：

```powershell
python -m unittest discover -s experiments/scoring -p "test_*.py" -v
```
