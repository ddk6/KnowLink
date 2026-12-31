# KBDoctor 使用与恢复手册

适用于维护 KnowLink 的管理员。用一位读者、一份指定文件、一个应命中的短语和一个独立的正常查询，区分任务未完成、解析结果缺失、权限缓存不一致和索引内容漂移。写操作仅限证据充分的单文件重解析或单文件重建。项目为原有的 Java 17 / Spring Boot 3.4.2 后端，未新增前端页面。

另见 [DeepSeek 诊断对照、修复和失败案例](kbdoctor-deepseek.md)。付费实验独立启用。

本文中的固定流程和历史测试计数对应初版。当前实现请同时参考 [多因诊断和报障接口](kbdoctor-field.md) 与 [工单评测](kbdoctor-results.md)。

## 一次可复现的实验

在仓库根目录的 PowerShell 执行。先看单元测试，再跑真实基础设施。未缓存 Maven 依赖时需联网下载。下面的实验不需要模型密钥。

```powershell
mvn "-Dtest=DoctorAgentTest,DoctorFlowTest,DoctorEvaluationTest" test
mvn "-Dtest=DoctorLabIT" test
mvn "-Dtest=DoctorIndexIT,DoctorReplayIT" test
```

最后两个命令需本机 Docker 已启动。测试使用本地镜像，带 `--pull=never`，没有镜像时会明确失败。镜像为 `mysql:8.0`、`redis:7`、`minio/minio:RELEASE.2025-04-22T22-12-26Z`、`bitnamilegacy/kafka:latest`（本机为 4.0.0）和 `elasticsearch:8.10.4`。测试创建临时容器、随机映射回环端口，结束时停止自己创建的容器。不要改为业务库地址。最后两条独立 ES 用例只需 ES 镜像。

[DoctorLabIT](../src/test/java/com/yizhaoqi/smartpai/doctor/DoctorLabIT.java) 从后端上传服务和合并控制器进入，提交两份单分片纯文本。消费端读取合并对象，Tika 切片，写入数据库和 ES。检查一次消费记录和解析器名称。随后仅在临时 ES 移除差旅文件的索引，保留数据库切片，发起诊断并在测试中调用审批，最后重新查询。

| 步骤 | 应看到的结果 | 证据 |
|---|---|---|
| 上传差旅与休假文件 | `NOT_REPRODUCED` | 查询 `travel limit` 可命中含 `600` 的目标块 |
| 仅移除目标 ES 记录 | `INDEX_DRIFT`，建议 `REINDEX` | 数据库非空，ES 的块数和摘要已变，`parental leave` 有对照 |
| 测试批准，生成候选索引 | `PROPOSED → APPROVED → SWITCHED → VERIFIED` | 审计事件、目标条款、对照摘要 |
| 再查一次 | `NOT_REPRODUCED` | 当前 ES 与 MySQL 的块内容再次一致 |

可在控制台搜索 `LAB NOT_REPRODUCED`。这里使用真实的五种中间件、Tika、Spring AI 工具回调和 ES 短语搜索。向量生成使用固定二维测试替身，ES 使用标准分词。上述默认实验没有启动浏览器、登录真实账号，也没有运行 MinerU、IK、真实向量服务、生产问答链或真实语言模型。HTTP 权限与审批约束另由 MockMvc + H2 测试。模型协议测试使用本地 HTTP 替身。其余评测见 [72 例回归](kbdoctor-evaluation.md)。

### 本地核验记录

基于 `a1a4d30` 的本地修改，Windows、JDK 21.0.8、Java release 17、Maven 3.9.12。原版 `testCompile` 缺少 MinerU 示例中嵌套类型的导入。补齐后，8 项测试在 Spring 上下文初始化时因密钥长度报错。只在测试配置中增加独立的 16 字节示例密钥后，原有 55 项通过。

| 检查 | 实际结果 |
|---|---|
| `mvn -o -B package` | 152 项通过，0 失败、0 错误、0 跳过。含 72 例规则回归。Spring Boot 重打包成功。普通上下文测试会尝试连接本机默认 ES/Kafka，服务未启动时有连接告警。 |
| `DoctorFlowTest` | 5 项通过，已计入 152 项。包含越权、内容篡改、并发抢占、一次性审批、真实文本重解析、权限漂移和对照变化后的补偿。 |
| `DoctorLabIT`、`DoctorIndexIT`、`DoctorReplayIT` | 另计 3 项通过。完整联调观察到 `NOT_REPRODUCED → INDEX_DRIFT → VERIFIED → NOT_REPRODUCED`。独立 ES 测试也验证了旧版排名、同内容异用户、快照漂移和回切前写入保护。 |

一次真实消费暴露了原有记录错误。关闭 MinerU 时，消费者仍把 PROCESSING 的解析器设为 MINERU，完成时不更新，导致实际 Tika 解析被误记。实验先得到预期 TIKA、实际 MINERU，修复后在 `DoctorLabIT.ingest` 保留断言。存量历史记录未回填。

## 启用边界

沿用仓库的 MySQL、Redis、MinIO、Kafka、ES 配置及用户权限。存量应用不设置下列开关时没有诊断端点，也不会创建三张诊断表。Spring Boot 可通过命令行属性或外部配置设置，以下为**只读诊断模式**的配置示例。诊断会写自身审计记录，业务索引不改动。

```yaml
kbdoctor:
  enabled: true
  model-enabled: false
  repair-enabled: false
```

- 开启模块后会执行三条 `CREATE TABLE IF NOT EXISTS`，详见 [DoctorJournal.init](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorJournal.java)。表名为 `kbdoctor_ingest`、`kbdoctor_job` 和 `kbdoctor_audit`。应用账号需有相应权限。关闭模块不会删表或删除审计证据。
- 空库且原 ES 初始化器启用时，创建物理索引 `knowledge_base-v1` 和普通单目标写别名 `knowledge_base`。正式 mapping 仍要求 IK、2048 维向量。已有的同名物理索引继续使用，KBDoctor 只读。迁移需安排独立维护窗口，在新环境准备别名和兼容 mapping，复制、核对内容与权限、验证回切方案后再切换应用连接。本模块不删旧库，不自动迁移。
- `model-enabled=true` 只允许显式的 `?mode=MODEL` 请求使用当前 LLM 配置的 OpenAI 兼容函数调用。需事先确认服务支持、外发范围和费用。固定流程 `SOP` 为默认值，完全不需要 LLM。
- `repair-enabled=true` 才允许人工审批执行。会重新调用项目现有 Embedding 服务，传输本文件切片并按审批者账号计量，可能消耗额度。两个开关各自独立。原有管理端重建接口并不自动经过 KBDoctor 的审批机制，应避免在同一维护窗口并行使用。

## 管理员 API

沿用 `SecurityConfig` 中 `/api/v1/admin/**` 的 ADMIN 角色校验。API 前缀为 `/api/v1/admin/kbdoctor`。仅接受后台文件记录 ID 和目标读者的数字 ID。查询、预期原文和对照应从经授权的故障描述取得，不要把凭证或整份文档交给模型。

| 请求 | 行为 |
|---|---|
| `POST /api/v1/admin/kbdoctor?mode=SOP` | 诊断并返回 traceId、version、六项证据、原因、动作和状态 |
| `GET /api/v1/admin/kbdoctor/{traceId}` | 读已保存的报告和审计，超时或重启后先查这里 |
| `POST /api/v1/admin/kbdoctor/{traceId}/reject` | 终止未执行提议 |
| `POST /api/v1/admin/kbdoctor/{traceId}/approve` | 重传原问题及确认的动作和版本，重新核验后同步执行 |

以下 PowerShell 片段用于已启动的隔离开发环境。请将地址、示例 ID 和短语换成该环境中实际存在的值。令牌从进程环境读取，不写入源码。

```powershell
$api = 'http://127.0.0.1:8081/api/v1/admin/kbdoctor'
$headers = @{ Authorization = "Bearer $env:KNOWLINK_ADMIN_TOKEN" }
$incident = @{
  fileId = 101
  viewerId = 27
  query = "差旅补贴"
  expectedText = "每日600元"
  controlQuery = "陪产假"
}
$job = Invoke-RestMethod -Method Post -Uri $api -Headers $headers -ContentType 'application/json; charset=utf-8' -Body ($incident | ConvertTo-Json)
$job | ConvertTo-Json -Depth 8
```

`query` 是 ES 短语，`expectedText` 是应出现在同一目标块内的原句片段。自然语言问题无法匹配短语、跨块文本或图片 OCR 失败都可能导致漏判。先核验文件、发起人、读者、动作、费用、停写时段、候选存储空间与可回退条件。**只有人工选择执行后**才运行下一段。若决定拒绝，调用 reject 即可。

```powershell
if ($job.state -ne 'PROPOSED') { throw '没有可审批的修复' }
$chosen = Read-Host '核对计划后键入 REINDEX 或 REPARSE，其他内容均取消'
if ($chosen -cne $job.report.decision.action) { throw '动作未确认' }
$body = @{ incident = $incident; version = $job.version; action = $chosen } | ConvertTo-Json -Depth 5
$result = Invoke-RestMethod -Method Post -Uri "$api/$($job.traceId)/approve" -Headers $headers -ContentType 'application/json; charset=utf-8' -Body $body
$result | ConvertTo-Json -Depth 8
```

审批与发起诊断可以由同一管理员完成，未实现双人复核。版本或动作不符、超过 15 分钟或并发占用会返回 409。HTTP 200 只表示拿到了报告，**只有 `VERIFIED` 表示本次修复通过核验**。

## 证据如何绑定

1. `ACCESS` 检查 DB 组织权限及 Redis 有效标签。缓存缺失会沿用原项目逻辑，从直接标签展开父链并加入 DEFAULT。回放取数据库与实际缓存权限的交集，无法越权放大结果。
2. `TASK` 检查合并和解析状态、投递时间与消费次数。合并请求生成上传 traceId 进入 Kafka 消息，任务证据中的 reference 把它与本次诊断 traceId 关联。多次接收是重试或重复投递线索，不能证明重复写入。超 5 分钟未完成仅提示检查，没有读取 broker 的真实 lag 或 DLT。历史文件不会补造事件。
3. `SOURCE` 在现有 `uploads/merged/{md5}` 上执行 stat，检查大小，绑定 ETag 和对象版本。没有把 multipart ETag 当作 MD5，也没有逐字节证明原文正确。
4. `CHUNKS` 读取同一上传者和 MD5 的数据库块，核对重复、权限、实际数量、目标文本及最新 MinerU 结果标识。只取最多 2001 行，超过 2000 直接拦截。遇到多个相同 MD5 的文件记录时，因原件及部分旧表只按 MD5 组织而拒绝执行。
5. `INDEX` 检查别名、物理索引、作用域内文档数和按块序号与正文构造的摘要。数量相同也可能内容不同。摘要不校验向量质量、语义等价或每一项元数据。
6. `REPLAY` 按目标读者做两次 ES `match_phrase`，Top 20 内查目标原句与更靠前的同上传者同名旧文件，对独立文件的前 3 个对照块做摘要。旧版判定只是时间和文件名线索，不能断言制度失效。没有复现 query rewrite、kNN、RRF、重排或 LLM 回答生成。

[DoctorAgent](../src/main/java/com/yizhaoqi/smartpai/doctor/DoctorAgent.java) 先固定检查权限和归属。SOP 顺序调用剩余工具，MODEL 通过 Spring AI `FunctionToolCallback` 和已有模型配置选择剩余步骤，最多 4 次规划、共 6 次工具调用。证据齐全后 MODEL 还会发出 1 次结构化诊断请求。模型给出根因、动作和各工具的状态引用。`report.model` 保留原始判断，引用必须和观测吻合。写入建议还要经过后端根因和动作核验，只有 `report.decision.action` 可用于审批。若 `stop=MODEL_BLOCKED`，建议已被拦截。工具无参，文件与读者由后端固定。每轮只向规划模型提供状态、计数、摘要是否相同及可用函数定义。没有写工具、自定义 SQL 或命令执行接口。遇到多调用、未知工具、没有新证据、错误或超限时转人工。45 秒是步骤间的耗时检查，每个规划 HTTP 请求上限 12 秒，阻塞中的存储调用仍受其客户端超时控制。审批阶段另做两次独立 SOP 复核，不占用诊断的 6 次预算。

## 修复条件与失败处理

| 路径 | 执行条件与限制 |
|---|---|
| REINDEX | 文件已完成，数据库块含预期原文且无歧义，ES 摘要或数量不同，目标未命中，正常对照存在。重新生成向量。 |
| REPARSE | 已确认失败且至少静置两分钟，若有投递记录还需达到当前消费者的 5 次尝试，数据库与 ES 均为空，原件可用且有对照。最多 32 MiB，Tika/PDFBox 暂存切片，取不到目标原句时停止。部分切片、复杂表格和扫描件需人工确认。 |
| 只读 | 缓存不一致、同名旧版、组合故障、任务在途、权限异常、对照不足、已有实体索引等。不得自动清缓存、删文件或改授权。 |

`DoctorService.approve` 绑定问题、动作、原件和证据摘要。数据库条件更新、全局唯一活动锁和幂等键共同防重。全局锁只串行化 KBDoctor 作业，不会锁住原有上传流程。ES 克隆会对源索引设置写阻塞，必须安排维护窗口，并为整个索引的候选副本预留空间。冻结后再校验目标快照。候选内只替换指定用户和文件的块，用 create 防止撞 ID 覆盖他人内容，检查每个 bulk 项、目标正文和总数，再原子切别名。旧索引保留写阻塞。新别名生效后回放目标和对照，最后在一个数据库事务中保存必要的解析结果与完成审计。

- `FAILED` 表示在切换前中止。按审计阶段检查版本漂移、文件大小、向量服务和配额。重新诊断前应核对可能已产生的外部计量。
- `ROLLED_BACK` 表示切换后验证未通过，已回切旧索引。这是一次修复失败，不能计入成功分子。
- `RUNNING` 长时间未结束、`REVIEW` 或接口超时，应保留现场。首先通过 GET 查审计，再只读检查 `GET /_alias/knowledge_base`、候选 `kbdoctor-{traceId}`、源索引写阻塞、mapping 中的回滚标记与分片序号。核对数据库现有切片和审批状态。切换后有新写入会阻止自动回滚，以免覆盖增量。连接断开时请求可能已生效。
- MySQL 与 ES 没有分布式事务。进程中断可能留下切换已生效但数据库未提交的窗口。当前没有自动解锁、定时重试或在线清理端点。必须由运维核实写入归属、补偿和审计，确认无未完成切换后再按本地变更流程处置锁及旧索引。不要仅根据超时清锁，也不要在未核实别名和备份前删除索引。

可用 `git diff` 对照旧服务。既有 `DocumentService.reindexDocument` 是独立路径，其行为不受这里的审批控制。常规用户检索仍沿用原 HybridSearchService，KBDoctor 回放不会修补该路径原有的权限过滤或问答质量问题。
