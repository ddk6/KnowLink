# KBDoctor 入库追踪、原件核验和检索回放

当用户报障“文件已经上传，为什么检索不到第十八条”，先按用户原来的权限复现，再看证据在哪一段出现变化。本文的功能是对 [V3 诊断与受控修复](kbdoctor-field.md) 的增量。六工具诊断、模型预算及历史评测保留原口径。原件比对和分阶段搜索由管理员按需调用，前者会读取完整文件，后者可能将文本发往模型服务。两者不在原有四次工具预算内，也不会自动改变诊断结论或授权写入。

## 开启前

- **默认行为**　`kbdoctor.enabled` 缺省关闭。开启后沿用原诊断表，启动时新增 `kbdoctor_ingest_attempt`。先在测试库核对建表权限、审计数据容量和告警，确认没有旧消费者同时写同一批数据。旧消息无追踪号时走兼容路径。新开关关闭也不会撤销已生效的常规检索权限修复、MinerU V2 切片改进和客户端日志脱敏。
- **最小配置**　仅开启 `kbdoctor.enabled=true`，管理员即可进行本地策略诊断、读取追踪、核验原件、文本回放和查看计划。服务仍需使用原有 MySQL、Redis、Kafka、MinIO 和 ES 配置。该开关不停止原有上传向量化等外部业务调用。新图片补述、回放外发、模型规划和修复各自默认关闭。
- **可选能力**　`kbdoctor.search.exact-enabled` 只启用条款和地域的对照检索。`kbdoctor.search.external-enabled` 和请求 `allowExternal=true` 同时成立才允许回放调用向量和重排。`kb4.vision.enabled` 单独控制无图注时的图片补述。`kbdoctor.model-enabled` 控制真实诊断模型，`kbdoctor.repair-enabled` 控制执行。按业务数据外发范围和额度分别开启。上线前先核对 [切片与图像设置](kb4-parse.md) 和 [外发边界](kb4-search.md)。
- **变更风险**　常规带权限检索把可见性约束送入 `knn.filter`，按 ID 回查也检查可见性。需要用真实组织、私有和公开文档做回归，尤其注意组织缓存变更。已入库数据不自动迁移。已有随机 ES ID 与新稳定 ID 并存时先核对重复记录，禁止直接批量删除。

## 一次报障如何操作

以下请求均需 ADMIN 身份，统一前缀为 `/api/v1/admin/kbdoctor`。ID 和条款是示意值。先取得上传合并返回的 `data.traceId`。上传追踪号定位 Kafka 消费，后面的作业号定位某次诊断。两者通过报告中 `TASK.reference` 关联。

1. `GET /ingest/{ingestTraceId}`。读取 [各次消费记录](kb4-ingest.md)。如果同一个分区偏移量先在 EMBED 失败再成功，核对 `reused` 和块写入回执。不同 offset 也可能是同一上传任务。接收次数不能证明实际写了几次，偏移量也不能代表消费组已提交。
2. `POST /v2?strategy=ADAPTIVE&profile=AMPLE`。用报障用户和独立正常对照发起诊断，保存返回的作业 `traceId` 与 `version`。若有症状字段 `symptoms`，后续复核保留相同输入。

```json
{
  "fileId": 101,
  "viewerId": 42,
  "query": "夜间交通补助",
  "expectedText": "夜间交通补助每次上限八十元",
  "controlQuery": "访客临时通行"
}
```

3. 需要区分漏解析和切片丢失时，`POST /{id}/content-check`，请求体与步骤 2 一致。用 MinIO 原件独立提取文本，将预期片段同可用的 MinerU Markdown 和数据库切片核对。返回 `sourcePages`、`markdownMatch`、`chunkIds` 和 `finding`，记录 `CONTENT_CHECK` 审计。前后复核原件和可见性等证据。证据变化返回 409，重新诊断。重复接收时允许只读核验，写入限制仍在。
4. 原文和切片都有目标时，`POST /search-replay` 查看检索排名。以下请求默认只运行文本路径。允许外发时再显式启用外部回放。查看 [词法、向量、融合、候选、重排、最终截断](kb4-search.md) 的单独状态。`TEXT_ONLY` 和 `DEGRADED` 均不证明完整检索链路恢复。

```json
{
  "fileId": 101,
  "viewerId": 42,
  "query": "夜间交通补助",
  "expectedText": "夜间交通补助每次上限八十元",
  "topK": 5,
  "allowExternal": false
}
```

### 原件核验结果如何解释

| finding | 证据与下一步 |
|---|---|
| SOURCE_UNREADABLE | 扫描件、空页、编码或提取限制可能导致无法确认。人工查原页，有需要再走 OCR。 |
| NOT_FOUND_IN_SOURCE_TEXT | 独立提取文本没找到预期片段。确认条文版本、措辞、附件和页码。 |
| PARSED_ARTIFACT_UNAVAILABLE | 原件有目标、切片未命中，但缺少可比对的成功 MinerU 产物。定位还不充分。 |
| MISSING_FROM_MARKDOWN | 原件命中，Markdown 与切片均未匹配。人工定位解析阶段和版面差异。 |
| MISSING_FROM_CHUNKS | 原件和 Markdown 命中，持久化切片未命中。检查切分和保存。 |
| SPLIT_ACROSS_CHUNKS | 需要相邻两个块才能拼出条款。优先检查切片边界。 |
| PRESENT_IN_CHUNK | 原件和单块均命中。继续排查索引、权限、查询和排序。 |

独立提取支持 PDF 文本层及 UTF-8 TXT、MD。单节点同时 2 次，最多 16 MiB、PDF 300 页，提取文本上限 200 万字符。按去空白的连续片段匹配，可跨相邻页或连续两个块。Markdown 可能有格式字符，PDF 也可能乱序。未命中不能直接等同于原文缺失，命中只提供位置线索。

## 审批与故障恢复

- `GET /{id}/plan` 仅供有建议的 `PROPOSED` 作业查看，其他状态返回 409。包含动作、索引、旧块数、预计新块数、影响、回切条件和验证方式。`REPARSE` 未知新块数时为 null。`enabled` 只反映执行开关，`expiresAt` 为作业创建后 15 分钟的时间戳。计划来自诊断快照，执行仍需实时复核。
- 若补充证据与建议冲突，使用 `POST /{id}/reject` 并重新取证。补充检查没有接入自动否决。仅在影响可接受、独立对照查询正常且无矛盾时，管理员按原接口提交 `POST /{id}/approve`，携带原 `incident`、`version` 和 `action`。沿用版本校验、幂等保护和权限检查。重建只改目标文档内容，克隆保护期间会阻塞整个源索引写入，需要协调写窗口。重解析沿用本地解析器。
- 切换前核对候选，切换后走既有目标与对照查询验证。若业务关心排序，再独立运行 `search-replay`。失败仅在旧索引受保护且双方版本未变化时尝试回切。并发变更时保留现场并转人工。
- 进程中断后查 `GET /recovery` 读取仍有活动锁的 `RUNNING` 和 `REVIEW`。`ORIGINAL_ACTIVE`、`ORIGINAL_BLOCKED` 表示别名仍指旧索引。`CANDIDATE_AT_MARKER` 表明当前别名指向预期候选且两侧版本仍与标记一致。即使数据库还没记下切换，也可以按作业号找到预期候选。`VERSIONS_CHANGED`、`CANDIDATE_BLOCKED`、`ALIAS_AMBIGUOUS`、`ALIAS_CHANGED`、`UNEXPECTED_TARGET`、`BACKUP_UNVERIFIED` 或 `UNAVAILABLE` 均需人工查证。
- 该查询不冻结写入，也不自动回切或解锁。先确认旧执行者停止，协调暂停并发写，核对物理 UUID、主分片序列号、别名、阻写状态、数据库版本和审批审计，再按运维变更流程处理。消费遗留的 `RUNNING` 另查 `/ingest/{ingestTraceId}`，不能仅凭超时抢占。

## 本地复现

在独立工作副本根目录执行。JDK 21、编译目标 17、Maven 3.9.12。`-o` 需要本机已有缓存。Docker 集成还需预先准备 [修复实验](kbdoctor-repair-lab.md) 所用镜像。不要在生产实例运行故障注入。若已有 `target/kbdoctor-expanded-ADAPTIVE.json`，另建独立副本保存本次结果。

```powershell
mvn -o -B package
mvn -o -B "-Dtest=DoctorLabIT,DoctorIndexIT,SearchReplayIT" "-Dkbdoctor.expanded=true" "-Dkbdoctor.labStrategy=ADAPTIVE" "-Dkbdoctor.verifyIngest=true" test
foreach ($suite in 'regression','challenge','dev','test','holdout','confirm') {
    mvn -o -B "-Dtest=DoctorFieldIT" "-Dkbdoctor.field=$suite" test
    if ($LASTEXITCODE -ne 0) { throw "Failed $suite" }
}
```

`DoctorLabIT` 启动隔离依赖，`kbdoctor.verifyIngest` 额外验证重投和向量服务中断。查 `INGEST_LAB`、`RETRY_LAB` 和修复矩阵 JSON。生成向量和重排使用可控替身，解析回归使用构造的 V2 输入。上述命令不验证真实视觉模型、在线重排质量、生产性能或新版本真实 DeepSeek 准确率。历史实验单独保留。
