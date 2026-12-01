# AGENTS.md

本地运行的 Spring Boot 3.2 / Java 17 应用，把乒乓球视频转换为带比分的 MP4。
单进程：Web UI + SQLite + 外部 FFmpeg。无鉴权、无云服务。

## 命令

- `mvn spring-boot:run` — 启动开发服务器（端口 **5574**）。可用 `$env:SCORESYNC_DATA_DIR = '...'`（PowerShell）覆盖数据目录。
- `mvn clean package` → `java -jar target/score-sync-0.0.1-SNAPSHOT.jar` — 打包后运行。
- `mvn test` — 唯一的验证步骤（无 CI、无 lint、无 formatter、无 checkstyle）。
- `mvn -Dtest=RenderJobServiceTest test` — 仅运行单个测试类。
- 不带 Maven wrapper — 使用系统 `mvn`。

## Schema 与迁移 — 重要

**没有 Flyway/Liquibase**。以下两套机制必须保持同步：

1. `src/main/resources/schema.sql` — 幂等的 `CREATE TABLE IF NOT EXISTS`。通过 `spring.sql.init.mode: always` 在**每次**启动时执行。
2. `src/main/java/com/scoresync/config/SchemaMigrationRunner.java` — 通过 `PRAGMA table_info(...)` 检查守卫的 `ALTER TABLE ... ADD COLUMN`，并以存在性守卫创建新表。

新增列时：在 `schema.sql` 中更新以适配全新安装，**同时**在 `SchemaMigrationRunner` 中添加受守卫的 ALTER 以适配既有数据库。

## 测试不使用 Spring 上下文 — 最大陷阱

`src/test/` 下几乎所有测试都是**纯 JUnit**，手动构造 `JdbcTemplate` 连接到一个临时文件 SQLite 数据库，并使用**内联的 `CREATE TABLE` 语句**。它们**不会**加载 `application.yml`、**不会**读取 `schema.sql`、也**不会**运行 `SchemaMigrationRunner`。

由此带来的后果：

- 修改 `schema.sql` **不会**自动更新测试。必须手动修改各测试的内联 DDL（如 `RepositoryIntegrationTest`、`RenderJobApiIntegrationTest`、`RenderJobServiceTest`），否则在插入数据时会失败。
- 测试**从不调用真实 FFmpeg**。渲染相关测试通过 stub 子类化 `FfmpegRenderService` / `FfmpegProbeService`（如 `BlockingFakeRenderService`、`FixedProbeService`、`FakeRenderJobService`）。不要引入直接 shell 调用 `ffmpeg`/`ffprobe` 的测试。
- 没有充分理由不要迁移到 `@SpringBootTest` — 这种手工装配是有意为之且速度很快。

## 文件名不明显体现的架构事实

- **包结构与 `需求.txt` 不一致**（后者部分已过时 — 以代码为准）。使用 `web`（控制器）、`repository`（JDBC 仓储，无 ORM）、`domain`（不可变 Java records）、`support`（自定义异常）、`service.render`（FFmpeg 层）。`需求.txt` 中的 `controller`/`mapper`/`entity` 命名是错的。
- **比分是派生出来的，从不持久化。** 只存储 `score_event` 行（`match_id`、`video_time_ms`、`player_side`、`sequence_no`）。局比分、是否完成本局、当前发球方等都由 `ScoreReplayService.replay(targetWins, events)` 推导。该方法同时是校验器 — 向已结束的比赛添加比分会抛出 `DomainValidationException`。**不要**新增 `score_a`/`score_b` 列。
- **全进程同一时刻仅允许一个渲染任务。** 由 `RenderJobService` 互斥锁 + `render_job` 数据库查询共同保证。第二次 `POST /api/projects/{id}/render-jobs` → 409，返回 `{ "code": "RENDER_JOB_ACTIVE" }`。启动时 `RenderJobService.failInterruptedJobs()`（一个 `CommandLineRunner`，`@Order(20)`）会把崩溃遗留的 QUEUED/RUNNING 任务标记为 FAILED。
- **剪辑导出与记分导出共用同一把占用锁。** `ExportOccupancyService` 持有全进程互斥锁并同时查询 `render_job` 与 `clip_render_job` 两张表；两类导出互相冲突（409）。记分导出用 `RENDER_JOB_ACTIVE`，剪辑导出用 `CLIP_RENDER_JOB_ACTIVE`。
- **媒体按已登记的 asset ID 流式返回**（`GET /api/media/{assetId}`，支持 `Range` 的 HTTP 206）。文件**从不**复制，只存储绝对路径。不要新增可读取任意本地路径的接口。
- **删除被剪辑项目引用的视频资产同样被拒绝**（"视频正在使用"规则）。
- **备份/恢复使用 JSON**（`BackupController`）：从编辑器导出，导入到视频库。导入时若视频库中存在与原视频元信息（displayName + size + mtime）匹配的视频则自动关联；否则项目仍会导入，`video_asset_id = 0`（`BackupService.NO_VIDEO_ASSET_ID`），列表返回 `videoMissing = true` 并显示"(原视频不存在)"。
- **项目视频可替换**（`PUT /api/projects/{id}/video`，body `{ "videoAssetId": n }`）：用于原视频丢失或导入后未匹配视频的情况，从视频库重新选择；项目存在活动渲染任务时返回 409 `RENDER_JOB_ACTIVE`。`duration_ms` 不随替换改变。

## FFmpeg

- 外部二进制，**启动时不强制要求**。若不在 `PATH` 中，可设置 `$env:SCORESYNC_FFMPEG_PATH` / `$env:SCORESYNC_FFPROBE_PATH`（PowerShell）。
- 默认值：`crf 18`、`preset medium`、音频 `192k`。输出分辨率/帧率通过 `ffprobe` 与源视频对齐。
- **比分牌从首个真实得分前 1 秒开始显示**（`RenderPlanService.FIRST_SCORE_LEAD_MS`，不早于视频开头），引导秒内显示 0:0；没有任何得分事件时全程不叠加比分牌。改动时同步 `RenderPlanServiceTest` 与 `FfmpegCommandFactoryTest` 中的时间轴期望。
- **记分导出的比分牌只允许单路输入 + 单层 overlay**：`FfmpegCommandFactory` 把各分段 PNG 写成 concat 时间轴（`scoreboard-timeline.txt`，空隙用同尺寸透明图填充），再与主视频做一次 overlay。不要改回“每个分段一个 `-loop 1` 图片输入 + 多层 overlay”——那样内存随分段数线性增长，几十个得分事件就会把 FFmpeg 撑到被系统 SIGKILL（退出码 137）。
- **记分时间轴要求两条不变量**：① `RenderPlanService` 会把所有分段 PNG 补到同一画布宽度（可见局数变化会导致 460/522/584 等不同宽度，宽度变化会让 overlay 重建滤镜图并丢帧）；② 叠加前必须用 `fps=<源帧率>:start_time=0` 把 concat 时间轴补成恒定帧率（图片帧只有 image2 默认 1/25 秒时长，不补齐会出现整段没有比分牌）。改动这两处前先确认导出视频全程都有比分牌。
- 输出目录：`${SCORESYNC_DATA_DIR}/exports`；工作目录：`${SCORESYNC_DATA_DIR}/render-work`。被取消/失败的任务会删除其工作目录。

## 数据目录

`SCORESYNC_DATA_DIR`（默认 `${user.home}/.scoresync`）存放 `score-sync.db`、`exports/`、`render-work/`。由 `DataSourceConfig.@PostConstruct` 按需创建。不同操作系统默认位置不同 — 手动测试时若要使用已知数据库，请显式设置该环境变量。

## 前端

`src/main/resources/static/` 下的纯 HTML + ES 模块（`index.html` = 视频库，`editor.html` = 记分，`clip-editor.html` = 剪辑）。**无构建步骤、无框架、无 bundler。** `static/js/api.js` 是唯一的 HTTP 辅助文件。键盘快捷键：`A`/`L`（左右两侧选手得分）、`Space`（播放/暂停）、`←/→`（按 `scoresync.editor.seek-seconds` 跳转，默认 1 秒）。

## 视频剪辑（clip）

- **剪辑项目（`clip_project`）** 绑定一个 `video_asset`，保存项目名、两个步长（大步长默认 10、小步长默认 5）以及建立项目时的源文件大小与修改时间。源文件变化后该指纹不匹配，`ClipSourceValidator` 会拒绝继续编辑与导出（409 `CLIP_SOURCE_CHANGED`），项目本身保留。
- **片段（`clip_segment`）** 是不重叠的 KEEP/DROP 半开区间 `[startFrame, endFrame)`。**未标记帧由区间之间的空隙派生**，不逐帧存库；未标记状态在界面上有独立底色，不会被误显示为舍弃。提交新片段时在一个事务内拆分旧区间、覆盖、合并相邻区间 — **类型与精选状态都相同**的相邻区间才合并，避免精选边界被合并抹去。
- **精选（`clip_segment.featured`）** 是保留片段的持久属性（`INTEGER NOT NULL DEFAULT 0`），舍弃片段不能设为精选，旧库迁移后已有片段默认非精选。`PATCH /api/clip-projects/{id}/segments/{segmentId}` 提交 `{ "featured": true|false }`；`PUT /api/clip-projects/{id}/segments/{segmentId}` 提交 `{ "startFrame", "endFrame" }` 调整边界并保留原类型与精选状态。两个入口都先移除原区间再按覆盖规则写回，因此**缩短后腾出的帧回到未标记状态**，邻段未被覆盖的残段保留各自的类型与精选状态。片段 ID 会因重写而变化，前端必须用服务端返回的完整列表刷新。
- **帧索引** 由 `ClipFrameIndexService` 用 ffprobe 逐帧读取显示时间戳建立，**不依赖平均帧率换算**（兼容可变帧率）。索引与缩略图缓存位于 `${SCORESYNC_DATA_DIR}/clip-cache`，按资产 ID + 文件大小 + 修改时间失效；索引在后台线程建立，不阻塞启动。剪辑页已取消当前帧缩略图条，缩略图接口（`/api/clip-projects/{id}/frames/{n}/thumbnail`）与缓存仍在，但页面不再调用。
- **导出** 由 `ClipFfmpegCommandFactory` 用 `select` 滤镜按**解码帧序号**精确选帧，再用分段 `setpts` 把各段时间轴接成连续序列；音频按帧索引给出的时间戳切取对应区间后同样重排。**全程重新编码**，不用关键帧 `-c copy`，也不按 `frameRate × seconds` 近似选帧。无音轨的源视频走单独的 `-an` 分支。
- 导出成功后先校验文件，再通过 `VideoLibraryService.registerExported` 以 `SCANNED` 类型登记回视频库；失败或取消不登记并清理半成品。重复导出按任务 ID 生成不同文件名与新资产，不覆盖既有结果。
- **导出范围** 由 `POST /api/clip-projects/{id}/render-jobs` 的可选请求体 `{ "mode": "ALL"|"FEATURED" }` 决定，省略请求体等价于 `ALL`。区间集合由**服务端**判定：ALL 取全部保留片段，FEATURED 只取精选的保留片段；集合为空或模式非法时拒绝创建任务（`DOMAIN_VALIDATION`）。任务启动时冻结过滤后的区间，任务中途的编辑不影响本次导出。

## 约定

- 所有面向用户的错误信息为**中文**；机器可读的错误码（`RENDER_JOB_ACTIVE`、`DOMAIN_VALIDATION`、`MEDIA_UNAVAILABLE`、`NOT_FOUND`、`RENDER_JOB_NOT_CANCELLABLE`）为英文。请保持这种区分。
- 错误响应通过 `ApiError(code, message, details)` 由 `ApiExceptionHandler`（`@RestControllerAdvice`）统一返回。新增异常类型时在这里登记。
- `需求.txt` 与 `docs/superpowers/specs|plans/*.md` 是背景设计文档（中文）— 用于理解意图，但与代码冲突时以代码为准（如端口、包名、数据库列名）。

## Phase 1 限制（有意为之，非 bug）

视频格式仅限 `.mp4` / `.webm` / `.mov`。不做转码 — 实际能否播放取决于浏览器编解码器。无自定义快捷键、无云端同步。
