# KBDoctor 本地修复实验的预登记与复现

2026 年 12 月 30 日，在写扩展用例和运行实验前登记以下场景。它们是人工构造的故障与保护性用例，不来自线上统计。三种策略使用相同的注入步骤、查询、审批规则和预期，按下表顺序在各自全新的临时容器里执行。每例一份不同的目标文件，正常对照全文来自另一份已入库的文件。最初一次旧 SOP 冒烟修复不计入这 30 例。

## 预期清单

“可恢复”按首次诊断时的真实输入预先判定。需要原文或可信切片足以重建，预期条款和问题确实能在同一分块命中，权限、版本、对照允许修复。诊断之后才注入的并发变更、向量故障及人工拒绝均保留在可恢复分母中。动作是预期允许进入审批的动作，最终状态包含审批及实际执行结果。前六行复用原实验。

| 序号 | 标识 | 注入情形 | 可恢复 | 动作 | 最终状态 |
|---:|---|---|:---:|---|---|
| 01 | missing | 上传后该文档的全文索引消失 | 是 | REINDEX | VERIFIED |
| 02 | replaced | 旧文替换唯一分块，条数相同但查询短语消失 | 是 | REINDEX | VERIFIED |
| 03 | reparse | 历史纯文本解析失败，原件完整，两个存储都没有块 | 是 | REPARSE | VERIFIED |
| 04 | absentClause | 历史失败文件中并无用户声称的条款，解析后拒绝发布 | 否 | REPARSE | FAILED |
| 05 | badQuery | 原件中有条款但没有用户提供的检索短语，切换后回放失败 | 否 | REINDEX | ROLLED_BACK |
| 06 | noControl | 独立对照没有任何命中 | 否 | NONE | DIAGNOSED |
| 07 | middlePage | 三页 PDF 中间一页丢失，前后页保留 | 是 | REINDEX | VERIFIED |
| 08 | tailBatch | 分批写入中断，四页只写入开头，目标在尾页 | 是 | REINDEX | VERIFIED |
| 09 | staleValue | 保留相同块编号和检索短语，旧金额仍可搜到，缺新金额 | 是 | REINDEX | VERIFIED |
| 10 | duplicateId | 两页中用第一页的另一个副本覆盖第二页，总数不变且块编号冲突 | 是 | REINDEX | VERIFIED |
| 11 | retiredRows | 目标页缺失、多条应已撤销的旧块残留，索引比原文块数更多 | 是 | REINDEX | VERIFIED |
| 12 | orgViewer | 非上传者有组织权限，数据库与 Redis 标签一致，需按该用户回放 | 是 | REINDEX | VERIFIED |
| 13 | publicViewer | 跨组织用户仅凭文档公开标记可见，修复后仍须可见 | 是 | REINDEX | VERIFIED |
| 14 | blankPage | 历史 PDF 解析失败，中间空页不应改变目标原始页码 | 是 | REPARSE | VERIFIED |
| 15 | htmlEntity | 历史 HTML 解析失败，恢复时需还原实体和去除标记 | 是 | REPARSE | VERIFIED |
| 16 | bulk101 | 101 页历史 PDF 重解析，目标在跨过 ES 每批 100 条边界的下一批 | 是 | REPARSE | VERIFIED |
| 17 | truncatedPdf | 对象长度与元数据一致但 PDF 已损坏，在准备阶段终止 | 否 | REPARSE | FAILED |
| 18 | changedObject | 提案后同路径等长覆盖合并文件，审批复核时对象版本改变 | 是 | REINDEX | FAILED |
| 19 | revokedViewer | 提案后撤销非上传者的数据库授权，Redis 仍保留标签 | 是 | REINDEX | FAILED |
| 20 | shortEmbedding | 两个可信分块只返回一个向量，切换前终止 | 是 | REINDEX | FAILED |
| 21 | splitQuery | 查询短语横跨两个 PDF 页面，任一分块都无法单独命中 | 否 | REINDEX | ROLLED_BACK |
| 22 | splitEvidence | 重解析后短语和目标原文分属不同页，回切并验证没有提交分块 | 否 | REPARSE | ROLLED_BACK |
| 23 | duplicateSql | MySQL 中同一编号有冲突正文，不得作为重建依据 | 否 | NONE | DIAGNOSED |
| 24 | aclDrift | ES 文档的公开范围比上传记录宽 | 否 | NONE | DIAGNOSED |
| 25 | unaffectedHit | 非目标页丢失，但当前查询仍命中目标 | 否 | NONE | DIAGNOSED |
| 26 | staleRedis | 数据库授权有效，Redis 权限缓存已过期或错位，同时存在索引缺失 | 否 | NONE | DIAGNOSED |
| 27 | repeatDelivery | 已完成消费的同一 trace 再次登记接收，同时存在索引缺失 | 否 | NONE | DIAGNOSED |
| 28 | oldEdition | 同一归属和文件名有较早版本命中，最新文件缺失索引 | 否 | NONE | DIAGNOSED |
| 29 | missingObject | 合并对象丢失但 MySQL 仍有切片，不能据此直接重建 | 否 | NONE | DIAGNOSED |
| 30 | manualReject | 证据完整并生成提案，但模拟管理员显式拒绝 | 是 | REINDEX | REJECTED |

## 统计口径

预登记为 17 例首次诊断时可恢复，其中 13 例预期最终验证成功。全组预期 21 例有 APPROVED 审计事件，包含 5 例 FAILED、3 例 ROLLED_BACK 和 13 例 VERIFIED。另有 8 例预期不产生写提案、1 例预期人工拒绝。可恢复覆盖使用可恢复组中实际 VERIFIED 的数量除以 17，另报可恢复组中实际提出正确动作的数量。执行成功率按实际 APPROVED 后 VERIFIED 的数量除以实际 APPROVED 数量计算。每个 trace 只计一次，回切和失败均不从分母删除。证据完整时故意注入的失败用于检验保护机制，不能用这些比值推算线上修复率。

## 运行边界

仅使用本机 Docker 已有镜像，每组临时启动 MySQL、MinIO、Kafka、Redis、Elasticsearch。采用真实上传及消费或显式构造历史失败文件，调用真实解析器、短语回放、别名切换和回切。模拟管理员批准，向量由本地二维替身提供。重复投递仅向接收日志登记第二次接收，不复现 Kafka 网络重投。这里不比较付费模型、语义向量质量和端到端回答质量。

```powershell
foreach ($strategy in 'FIXED', 'BRANCH', 'ADAPTIVE') {
    mvn -o '-Dtest=DoctorLabIT' '-Dkbdoctor.expanded=true' "-Dkbdoctor.labStrategy=$strategy" test
    if ($LASTEXITCODE -ne 0) { throw "实验中断 $strategy" }
}
```

报告按策略写入 `target/kbdoctor-expanded-<策略>.json`，各案例结束后更新。复跑前先保存需要留档的报告。检查 `complete`、逐例预期与实际状态和 Maven 退出码。若中断，已完成案例与异常记录仅作定位使用。
