# ResumeLens AI Orchestrator (`ai-orchestrator-py`)

面向 **ResumeLens（简历/JD 智能匹配系统）** 打造的独立 Python AI 编排与文档版面智能 Sidecar（**FastAPI + Pydantic v2 + PyMuPDF + NumPy + scikit-learn + LangGraph**），已与 `jd-rag-resume-backend/`（Spring Boot 3.5 / Java 21）通过零额外依赖的 JDK 21 `HttpClient` 实现**生产级双栈直连 + 毫秒级自动降级回退**。

---

## 1. 为什么不能全用 Java 写？（双栈不可替代能力分工）

```mermaid
flowchart LR
    FE["Next.js 16 前端 / 浏览器插件"]
    SB["Spring Boot 主后端 (Java 21)<br/>JWT 鉴权 / MySQL 落库 / Lucene + ONNX 向量检索<br/>PythonSidecarClient (直连无代理 + 自动降级)"]
    PY["Python Sidecar (ai-orchestrator-py)<br/>1. PyMuPDF + NumPy XY-Cut 双栏 PDF 还原<br/>2. scikit-learn + NumPy 交叉交互特征精排<br/>3. LangGraph 自愈引用校验 + SSE 流式编排"]
    LLM["OpenAI 兼容大模型 (DeepSeek / OpenAI / Mock)"]

    FE -->|"REST / SSE"| SB
    SB -->|"1. PDF 上传 -> POST /v1/parse/pdf-layout (失败回退 Apache Tika)"| PY
    SB -->|"2. RAG 检索 -> POST /v1/rerank (严守 Java 0.72 门控)"| PY
    SB -->|"3. 深度诊断 -> POST /v1/diagnose (经 PromptRedactor 脱敏)"| PY
    PY -->|"仅传外发脱敏副本"| LLM
```

| 能力维度 | Java 原生生态痛点 | Python Sidecar 硬核解法 | Java 侧降级兜底 |
| --- | --- | --- | --- |
| **双栏 PDF 简历解析** | `Apache Tika` 按 PDF 流顺序提取文本，遇到左右双栏简历（左栏技能/教育，右栏项目/经历）常把同一 Y 高度的左右两行横向拼成乱码 | `pdf_layout.py` 用 **PyMuPDF (`pymupdf`)** 提取行/Span 级精确几何框 `(x0, y0, x1, y1)`，结合 **NumPy X 轴投影直方图谷底检测（XY-Cut 算法）** 自动识别通栏 Header 与分栏沟道 `split_x`，按「顶部通栏 -> 左栏自上而下 -> 右栏自上而下」严格重组阅读顺序 | `ResumeTextExtractor` 在 Sidecar 关闭、超时、500 或质检不通过时，**零报错无缝回退 Apache Tika** |
| **交叉交互特征矩阵精排** | 双塔 ONNX 向量点积缺少细粒度局部短语交叉交互，Java 生态缺少轻量化、开箱即用的向量化矩阵精排库 | `reranker.py` 用 **scikit-learn (`TfidfVectorizer` 字符 2/3-gram + 词级联合稀疏空间)** + **NumPy** 实时计算 **BM25F 饱和词频交互 + 局部短语对齐 + 技能覆盖香农信息熵**，输出可解释的 `feature_breakdown` | `ResumeRagService` 在 Sidecar 不可达时自动回退 Java 原生排序，且 **Java 侧二次强守 `rawSimilarity >= 0.72` 硬门控** |
| **有状态自愈 AI 工作流** | 状态机流转、引用自愈回路、SSE 节点推送与离线批量并发评测在 Java 侧迭代重 | `graph.py` 用 **LangGraph `StateGraph`** 编排零证据短路、外发脱敏、`verify_citations` 程序化核验与 `repair_diagnosis` 自愈回路 | `SidecarDiagnosisController` 受 JWT + IP/用户双层限流 + `findByIdAndUserId` IDOR 校验保护，Sidecar 未开启返回明确 `503` |

---

## 2. 核心技术实现细节

### 2.1 `POST /v1/parse/pdf-layout` — PyMuPDF + NumPy XY-Cut 双栏版面还原
1. **Span 级宽沟道切分**：解析 `page.get_text("dict")`，即使 PDF 生成器把同一 Y 坐标的左右栏误合到同一个 block/line，也会根据水平间隙阈值自动拆成独立片段。
2. **NumPy 200-bin X 轴投影直方图**：忽略顶部通栏 Header 与超宽分隔线，将主体片段投影到水平覆盖直方图，在 `[22%, 78%]` 宽度区间寻找零覆盖/极低密度空白沟道，再通过**左右文本量 + Y 轴垂直重叠度**二次几何校验，彻底避免把普通缩进单栏误判为双栏。
3. **阅读顺序重组与页眉页脚去噪**：自动剔除页边 `1 / 2`、`Page 1` 等页码噪音，按 `top_banner -> left_column -> right_column -> bottom_banner` 重建文本并提取有序章节标题 `detected_sections`。
4. **双契约支持**：支持 JSON Base64（`{"filename": "...", "pdf_base64": "..."}`，供 Java JDK 21 `HttpClient` 零依赖发送）以及原生 `Content-Type: application/pdf` 二进制流直传。

### 2.2 `POST /v1/rerank` — scikit-learn + NumPy 交叉特征精排（严守 0.72 门控）
- **BM25F 饱和词频交互 (`bm25f_interaction`)**：按简历章节域权重（`projects=1.25`、`skills=1.15`、`education=0.95`）构造 NumPy 词频矩阵计算饱和 BM25F 得分。
- **字符 2/3-gram + 词级联合空间对齐 (`char_ngram_alignment`)**：用 `scikit-learn` `TfidfVectorizer(analyzer="char_wb", ngram_range=(2, 3))` 与词级向量化矩阵乘法精准捕捉中英混排局部短语对齐。
- **技能覆盖香农信息熵 (`skill_coverage_entropy`)**：同时衡量技能覆盖率与分布熵，惩罚单一关键词重复堆砌、奖励多技能真实协同项目证据。
- **0.72 硬门控铁律**：所有交互加分仅用于重排过阈 chunk，**绝不允许 `raw_score < 0.72` 的负样本跨过门槛**，且 Java 侧在消费返回值时仍强制以本地原始 `rawSimilarity` 做二次门控。

### 2.3 LangGraph 有状态自愈工作流（`/v1/diagnose` & `/v1/diagnose/stream`）
```mermaid
flowchart TD
    S(["START"]) --> N1["parse_and_redact<br/>外发 PII 脱敏副本 + 保留原文"]
    N1 --> N2["hybrid_rerank_gate<br/>scikit-learn 交叉精排 + 0.72 门控"]
    N2 -->|"kept_chunks 为空 (零证据短路)"| SC["short_circuit_report<br/>0 次 LLM 调用直接返回缺口报告"]
    SC --> E(["END"])
    N2 -->|"存在过阈证据"| N3["generate_diagnosis<br/>异步调用 LLM (仅传脱敏副本)"]
    N3 --> N4["verify_citations<br/>程序化核验 chunk_id 与原文引用"]
    N4 -->|"校验全部通过"| N6["finalize_report<br/>硬技能 score_cap 封顶并输出"]
    N4 -->|"发现幻觉引用 且 retries < max"| N5["repair_diagnosis<br/>回传校验错误反馈给 LLM 重修"]
    N5 --> N4
    N4 -->|"重试耗尽仍存在伪造引用"| N6
    N6 --> E
```

---

## 3. Spring Boot 主后端接入与一键双栈联调

### 3.1 Spring Boot 配置开关（默认关闭，零侵入生产与 CI）

`jd-rag-resume-backend/src/main/resources/application.properties` 新增独立前缀 `app.python-sidecar.*`（不改动任何既有 RAG/Agent 默认值）：

```properties
app.python-sidecar.enabled=${PYTHON_SIDECAR_ENABLED:false}
app.python-sidecar.base-url=${PYTHON_SIDECAR_BASE_URL:http://127.0.0.1:8010}
app.python-sidecar.connect-timeout-ms=${PYTHON_SIDECAR_CONNECT_TIMEOUT_MS:1500}
app.python-sidecar.read-timeout-ms=${PYTHON_SIDECAR_READ_TIMEOUT_MS:5000}
app.python-sidecar.diagnose-timeout-ms=${PYTHON_SIDECAR_DIAGNOSE_TIMEOUT_MS:15000}
app.python-sidecar.pdf-layout-enabled=${PYTHON_SIDECAR_PDF_LAYOUT_ENABLED:true}
app.python-sidecar.rerank-enabled=${PYTHON_SIDECAR_RERANK_ENABLED:true}
```

Spring Boot 侧接入点一览：
1. `PythonSidecarClient`：纯 JDK 21 `HttpClient`（`ProxySelector.of(null)` 强制直连绕过系统代理）+ Jackson + `LogSafe.describe(ex)` + `PromptRedactor.redact(...)`。
2. `ResumeTextExtractor`：PDF 上传时优先调 `/v1/parse/pdf-layout`，失败无缝回退 Apache Tika。
3. `ResumeRagService`：存在过阈候选块时调 `/v1/rerank` 交叉精排，失败无缝回退 Java 排序且铁壁守住 `0.72` 门控。
4. `SidecarDiagnosisController`：暴露受 JWT 鉴权、IP+用户双层限流和 `findByIdAndUserId` IDOR 防护的 `POST /api/resumes/{resumeId}/sidecar-diagnose` 与 `GET /api/sidecar/status`。

### 3.2 一键启动与跨进程真刀真枪联调

```powershell
# 1) 运行 Python 侧全量测试（含内存中真实绘制的双栏 PDF 与 scikit-learn 精排测试）
cd C:\code\ResumeLens\ai-orchestrator-py
.\.venv\Scripts\pytest.exe -v

# 2) 一键启动 Python Sidecar 服务（自动清理失效代理变量）
.\start-sidecar.ps1 -Port 8010

# 3) 一键执行跨进程 E2E 联调（自动拉起真实 uvicorn -> 运行 Java PythonSidecarIntegrationTests 实测双栏 PDF/精排/诊断 -> 自动停服清理）
.\verify-cross-stack.ps1
```

---

## 4. 面试官高频追问话术：“为什么不直接全用 Java 写？”

- **Q1：你们主后端已经是 Java 21 + Spring Boot + 本地 ONNX，为什么还要多拆一个 Python Sidecar？**
  > 我们不是为了“硬蹭 Python”而拆服务，而是精准拆分出 **Java 生态真正有明显短板的两类 AI/文档任务**：
  > 第一是**复杂 PDF 双栏版面还原**——主后端原先用 Apache Tika 做流式抽取，遇到市面上很常见的左右双栏简历会把左栏技能和右栏项目横向拼成串行乱码；Python 侧用 `PyMuPDF (C++ MuPDF 绑定)` 拿到 Span 级几何坐标，再配合 `NumPy` X 轴投影直方图做 XY-Cut 版面切分，几毫秒就能按人类阅读顺序干净还原。
  > 第二是**向量化交叉精排与有状态 AI 编排**——`scikit-learn` + `NumPy` 可以几行矩阵运算算出 BM25F、字符 n-gram 短语对齐和技能信息熵，同时 `LangGraph` 原生支持条件边、引用校验自愈回路和 `asyncio` 流式事件推送。
  > 两者通过清晰的 HTTP JSON 契约解耦：**Java 管强一致事务、JWT 鉴权、IDOR 隔离和核心吞吐，Python 管文档几何解析与 AI 编排**。
- **Q2：引入跨语言 Sidecar 后，如果 Python 进程挂了或者响应慢，会不会把 Java 主站拖垮？**
  > 完全不会，我们在 Java 侧 `PythonSidecarClient` 做了四重生产级保护：
  > 1. 独立开关 `app.python-sidecar.enabled` 默认 `false`，按需灰度开启；
  > 2. JDK 21 `HttpClient` 强制 `ProxySelector.of(null)` 直连环回地址，避免本机/容器代理干扰，并设严格连接超时（1.5s）与读超时（5s）；
  > 3. **全路径优雅降级**：PDF 解析失败自动回退 Apache Tika，精排失败自动回退 Java 原生排序，且 Java 侧始终坚持二次校验 `rawSimilarity >= 0.72` 硬门控，绝不把业务安全边界外包；
  > 4. **隐私与日志合规**：发往 Python 诊断端点的文本副本在离开 Java 前先走统一的 `PromptRedactor`，所有异常日志一律经 `LogSafe.describe(ex)` 禁止打印异常 message。
