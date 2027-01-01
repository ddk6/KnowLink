# KBDoctor · 知识库故障诊断与恢复

本轮后端改动见 [入库追踪、原件核验、检索回放和恢复检查](docs/kb4-operations.md)。部署前请关注追踪表、消费幂等和权限过滤变化。既有模型评测数据保留原口径。

基于 KnowLink 的企业知识库系统。用户反馈「文件上传成功，同事却搜不到新版条款」时，管理员可以从用户权限、消息消费、原件、解析切片、索引和查询回放六个环节排查。每条诊断保留证据和工具顺序，只有通过安全校验的单文件重解析或索引重建才能进入审批。

[离线实验](#离线实验) · [应用启动](#应用启动) · [诊断 API](docs/kbdoctor-field.md) · [回滚手册](docs/kbdoctor.md) · [实验数据](docs/kbdoctor-results.md)

## 从一次搜索失败开始

一份差旅制度刚更新，搜索仍显示旧额度。数据库和 Elasticsearch 都有 14 个切片。仅比较数量会错过等量替换。KBDoctor 按切片序号比较正文指纹，确认目标条款是否写入，再用当前读者的权限回放异常查询和另一份文档的正常查询。

- 两边内容不一致且满足修复条件时，系统可以提出按数据库切片重建指定文件索引的建议。
- 如果更早的同名文件排在前面，先确认制度的生效范围。上传时间无法单独决定版本有效性。
- 如果用户已经失去权限、证据互相冲突或没有独立对照，系统禁止写入。管理员可按 `traceId` 复查。

## 系统架构

```mermaid
flowchart LR
    UI["KnowLink 前端"] --> API["Spring Boot API"]
    API -->|分片上传与合并| OBJ["MinIO"]
    API -->|文件记录| SQL["MySQL"]
    API -->|异步任务| MQ["Kafka"]
    MQ --> PARSE["Tika / PDFBox / MinerU"]
    OBJ --> PARSE
    PARSE -->|正文切片| SQL
    PARSE --> EMB["Embedding"]
    EMB --> ES["Elasticsearch"]
    API --> SEARCH["混合检索与重排"]
    SEARCH --> ES
    SEARCH --> CACHE["Redis 权限缓存"]
    API -->|管理员请求| DOC["KBDoctor 诊断"]
    DOC --> TOOLS["Spring AI 只读工具"]
    TOOLS --> SQL
    TOOLS --> CACHE
    TOOLS --> OBJ
    TOOLS --> ES
    DOC -->|诊断与审批审计| SQL
```

后台在 MySQL 保存上传任务的发送和接收记录，诊断工具据此判断投递进度。故障回放使用受权限约束的 ES 短语搜索。完整问答链路和原项目设计见 [KnowLink 架构说明](docs/knowlink-architecture.md)。

## 诊断与恢复

```mermaid
flowchart TD
    A["管理员提交工单"] --> B{"权限与归属可确认？"}
    B -->|否| X["停止并保留证据"]
    B -->|是| C["检查已知故障、可用工具和剩余预算"]
    C -->|需要更多证据| D["调用只读工具或有限复核"]
    D --> C
    C -->|无法确认| X
    C -->|提交结论| E["校验每个根因与证据"]
    E --> F{"六项检查完整且允许写入？"}
    F -->|否| X
    F -->|是| G{"管理员批准？"}
    G -->|拒绝| X
    G -->|批准| H["重查版本与权限，准备候选索引"]
    H --> I["切换别名并回放目标与对照"]
    I -->|通过| J["发布并记录 VERIFIED"]
    I -->|失败| K["检查是否有新写入，安全时回切，否则转人工"]
```

| 策略 | 工具选择方式 |
|---|---|
| `FIXED` | 按固定顺序取证，预算耗尽时按已获得的证据判断 |
| `BRANCH` | 按任务状态和报障现象选择预设路径 |
| `ADAPTIVE` | 每一步结合已知状态与剩余预算选择下一项，本地运行 |
| `MODEL` | 可选的 DeepSeek 策略，返回工具请求、带证据的结论或放弃诊断 |

诊断可以提前结束。写入需完整快照、单一且可处理的故障、独立正常对照和管理员批准。模型没有写工具。**重建期间会短暂阻塞整个索引写入**，请安排维护窗口。已有同名物理索引仅支持诊断。详见 [别名切换、拒绝条件与人工恢复](docs/kbdoctor.md)。

## 离线实验

后端使用 Java 17、Spring Boot 3.4.2 和 Maven。以下命令可在仓库根目录直接运行，使用 JDK 21 和 Maven 3.9 验证。首次下载依赖需要联网。测试使用独立配置，无需业务数据库密码或模型密钥。

```sh
mvn -B "-Dtest=DoctorAgentTest,DoctorV2Test,DoctorFlowTest" test
mvn -B "-Dtest=DoctorFieldIT" "-Dkbdoctor.field=holdout" test
mvn -B package
```

第二条命令会在 `target/kbdoctor-field/` 保存预测。用 Python 3.10+ [独立评分](docs/kbdoctor-results.md)。另可通过 [Docker 实验](docs/kbdoctor-repair-lab.md) 验证真实存储、消息消费和回滚。常规构建默认不运行这些集成测试。

### 受限预算下的结果

78 份合成工单中有 54 个故障，其中 18 个含多个根因。每单最多调用四次业务工具，必须正确返回全部根因。下表的两次模型复测使用相同工单。模型在线调用，工具响应使用冻结的观测数据。

| 策略 | 根因完全匹配 | 组合故障完全匹配 | 工具调用总数 |
|---|---:|---:|---:|
| 固定顺序 | 22/54 | 5/18 | 300 |
| 条件分支 | 31/54 | 8/18 | 296 |
| 本地自适应 | 34/54 | 10/18 | 296 |
| Flash 低思考，降低并发后复测 1 | 33/54 | 9/18 | 299 |
| Flash 低思考，降低并发后复测 2 | 30/54 | 8/18 | 299 |

在这两个批次中，模型比固定顺序多识别了故障，表现接近条件分支。其余批次出现过输出截断和网络中断。四次预算不足以提交任何写入申请。[完整口径、失败批次及逐题记录](docs/kbdoctor-results.md) 说明这些限制。

## 应用启动

### 后端

1. 复制 [环境变量模板](.env.example) 为根目录的 `.env` 并填写本地凭据。Spring 从启动工作目录读取该文件。使用独立的数据库、缓存和存储密码。JWT 使用 32 字节随机值的 Base64 编码。已有数据库请先核对模型配置加密密钥，避免失去对已保存凭据的访问。
2. 准备 MySQL 8、Redis、MinIO、Kafka、Elasticsearch 8.10.4 和 IK 分词插件。[开发环境 Compose](docs/docker-compose.yaml) 含 Linux 挂载目录和固定端口，启动前请核对目录、端口和现有容器。ES 插件安装需要联网。MinIO 的上传桶名为 `uploads`。
3. 按需配置 LLM、Embedding 与重排服务。默认向量维度为 2048。首次创建管理员时临时开启 `ADMIN_BOOTSTRAP_ENABLED` 并设置强密码，创建后关闭。
4. 需要诊断时设置 `KBDOCTOR_ENABLED=true`。默认不启用付费模型或修复。使用配置模板启动应用前可先检查 Compose 参数。

```sh
docker compose --env-file .env -f docs/docker-compose.yaml config --quiet
docker compose --env-file .env -f docs/docker-compose.yaml up -d
mvn spring-boot:run
```

后端默认监听 8081。启用诊断会创建任务、工单和审计表。模型规划需要单独开启 `KBDOCTOR_MODEL_ENABLED` 并配置活动提供方。恢复需要 `KBDOCTOR_REPAIR_ENABLED`，执行时可能调用外部向量服务产生费用。

### 前端

在 `frontend` 目录运行。验证环境为 Node.js 24、pnpm 10。前端保留 KnowLink 的知识库界面，诊断与审批通过管理员 API 操作。

```sh
pnpm install --frozen-lockfile
pnpm run dev
```

### 管理员 API

下列路径相对于 `/api/v1/admin/kbdoctor`。需使用有管理员权限的登录身份。

| 请求 | 用途 |
|---|---|
| `POST /v2?strategy=ADAPTIVE&profile=TRIAGE` | 用有限预算诊断，查看[请求样例](docs/kbdoctor-field.md) |
| `POST /v2?strategy=BRANCH&profile=AMPLE` | 允许完成六项取证与有限复核 |
| `GET /{id}` | 查询诊断、版本和审计事件 |
| `POST /{id}/approve` | 提交原工单、版本和动作，复核后执行 |
| `POST /{id}/reject` | 拒绝待审批提案 |

## 代码与文档导航

- [诊断循环](src/main/java/com/yizhaoqi/smartpai/doctor/DoctorV2.java) · [故障假设与证据](src/main/java/com/yizhaoqi/smartpai/doctor/DoctorHypotheses.java) · [模型规划器](src/main/java/com/yizhaoqi/smartpai/doctor/DoctorV2Planner.java)
- [审批与修复](src/main/java/com/yizhaoqi/smartpai/doctor/DoctorService.java) · [索引切换](src/main/java/com/yizhaoqi/smartpai/doctor/DoctorIndex.java) · [集成测试](src/test/java/com/yizhaoqi/smartpai/doctor/DoctorLabIT.java)
- [72 例固定回归](docs/kbdoctor-evaluation.md) · [历史模型实验](docs/kbdoctor-deepseek.md) · [多因诊断](docs/kbdoctor-v2.md) · [工单分组与标注](docs/kbdoctor-v3-data.md)

项目在 KnowLink 的文档处理、检索和问答服务上扩展 KBDoctor。原有作者与组件声明保留在源码和前端包信息中。仓库许可见 [Apache License 2.0](LICENSE)。
