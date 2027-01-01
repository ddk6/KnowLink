# KBDoctor 分阶段检索回放

管理员排查“文本存在，但最终候选没有这段”时使用。组件与短语回放、修复审批相互独立，不写工单或索引，不改变修复条件。当前为同步单条查询，结果不含查询、改写正文、分块、文件名、用户、组织、索引 ID 或向量。

## 使用范围

开启 `kbdoctor.enabled=true` 后，以 ADMIN 身份向 `POST /api/v1/admin/kbdoctor/search-replay` 提交 JSON。下例为占位输入，须在实际权限内替换。`fileId` 是上传记录主键，`viewerId` 是需要复现检索的用户。`query` 最长 240，`expectedText` 最长 300，`topK` 取 1 到 20。目标指同一上传人、文件摘要且正文包含预期片段的块，记录其中最高的名次。

```json
{
  "fileId": 1,
  "viewerId": 7,
  "query": "第十八条 北京？",
  "expectedText": "425",
  "topK": 5,
  "allowExternal": false
}
```

| 服务端配置 | 请求参数 | 行为 |
|---|---|---|
| `kbdoctor.search.external-enabled` 默认 false | 省略 `allowExternal` 或 false | 本地改写、真实 ES 严格词法和纯文本降级检索，不调用向量或重排 |
| 关闭 | `allowExternal=true` | 拒绝，HTTP 403 |
| 打开 | `allowExternal=true` | 向量和重排客户端可访问已配置服务，可能产生费用、限流计数和额度使用 |
| `kbdoctor.search.exact-enabled` 默认 false | 可选 `clause`、`region` | 仅在服务端打开时允许。各字段最长 32，非空且须出现在原查询 |

外部开关与诊断规划模型的 `kbdoctor.model-enabled` 互相独立。只有获准外发数据和使用额度时才启用外部请求。向量客户端接收改写后的查询，按发起管理员账号计量。重排客户端接收原查询和经权限复核的候选正文，沿用项目限流及每条 4000 字符截断。`expectedText` 仅用于本地核验，若它本来就出现在请求或候选中，仍可能随文本发出。改写和模型客户端去掉了直接打印查询、正文、向量服务响应头等日志，不涵盖网关和第三方日志策略。

## 如何读报告

`rewriteChanged` 表示回放使用的查询是否变化，`expansions` 为扩词数量。每段返回 `status`、`count`、`targetRank`。名次从 1 开始，未命中或未执行均为空，需同时看状态。数量是本次实际取回的窗口内条数。

| 字段 | 含义 |
|---|---|
| `bm25` | 改写后的全文 AND 匹配，窗口为 30 × topK |
| `vector` | 相同窗口的向量召回。向量未启用或生成失败分别标 `EXTERNAL_OFF`、`EMBEDDING_FAILED` |
| `fusion` | 复用 `HybridSearchService.rrfFusion` 和已配置的两路权重、平滑参数 |
| `candidates` | 取融合结果前若干条，受 `rerankTopN` 与 `maxRerankDocs` 较小值限制 |
| `rerank` | 对原查询重排，校验全部候选位置无越界、无重复，分数有限 |
| `topK` | 最终截断。纯文本路径用项目的普通 match 和 0.3 最低分，重排降级时用原候选顺序 |
| `exactProbe` | 可选条款和地域对照。每个原始片段都要满足 match_phrase，召回后再逐字核对，独立展示，未合入正式排名 |

只有完整路径返回 `HIT` 或 `MISS`。没有任何候选时无需调用重排，可直接报告 `MISS`。`TEXT_ONLY` 表示只复现文本降级，`DEGRADED` 表示有候选但重排禁用、异常或响应非法。两种情况下即使 `topK.targetRank` 有值，也不能计作完整链路恢复。精确对照仅为附加检索，不构成质量提升或线上效果证据。

字段 `finding` 区分 `TEXT_ONLY`、`RERANK_UNAVAILABLE`、`IN_TOP_K`、`NOT_RECALLED`、`OUTSIDE_RERANK_WINDOW`、`RERANK_DEMOTED` 和 `BELOW_TOP_K`。只有目标在候选顺序中原本处于前 K，重排后落到 K 之外时，才标为重排降位。名次变化只说明目标在该阶段掉出窗口，不能推断服务异常或模型判断错误。

## 权限和一致性边界

回放借用 `DoctorReplay.scope`，取数据库授权和 Redis 可见标签的交集，不回填缓存。目标无权或缓存已影响目标可见性时拒绝。词法和精确对照用布尔过滤，向量用 `knn.filter` 直接约束近邻。每批命中再按上传者和文件摘要查库，检查组织与公开标记，缺记录、字段冲突或越权时阻断。外部调用前及响应前复核目标和权限，重排前再次校验候选。不同步骤的读取不具备跨存储原子快照。检测到冲突、超时或部分分片时中止，不能将取证失败记成未命中。

常规 `HybridSearchService.searchWithPermission` 与回放共用可见性构造、改写、词法条件、召回窗口、融合和客户端。此前常规检索把权限放在与 kNN 并列的顶层 query，按 ID 回查时也没有再次过滤。现在两条检索路径都把可见性条件直接放入 `knn.filter`，常规路径回查正文时同时要求匹配候选 ID 和可见性，避免已在 ES 改成私有的候选进入重排。

常规路径仍使用请求开始时取到的有效组织标签，回放则取 DB 与 Redis 的交集，复核上传记录并使用已核验的召回正文。组织授权缓存失效、索引变化、同分排序或配置差异都可能影响两者结果。这里不保证常规路径实时发现数据库撤权，也未改变不带权限的历史 `search` 方法。

## 本地核验

从项目根目录串行执行，避免两个 Maven 进程并发重写同一个 target。

```powershell
mvn -o '-Dtest=HybridSearchVisibilityTest,SearchReplayTest,DoctorReplayTest' test
mvn -o '-Dtest=SearchReplayIT' test
```

本地 21 项单元测试与 1 项隔离集成测试通过。`HybridSearchVisibilityTest` 从常规检索入口捕获 Java 客户端构建的实际请求，模拟回查前文档可见范围收窄。修复前两项回归分别观察到向量检索仍有顶层 query、重排收到已撤权正文。修复后检查向量与词法使用同一权限条件、回查同时约束 ID 和可见性，重排只收到有权正文。

回放集成测试复用 `DoctorIndexIT.withElasticsearch`，仅启动临时的本地 `elasticsearch:8.10.4`，禁止拉取镜像。实际执行查询改写、ES 文本与向量召回、融合和截断，数据库、权限缓存、向量生成和重排服务使用测试替身。三份文档中一份无权且向量最相似，未进入两路结果。目标词法第 2，向量第 1，融合第 1，替身重排第 2，Top 1 未命中。未调用外部模型，未验证线上流量、真实模型质量或正式中文 IK 映射。
