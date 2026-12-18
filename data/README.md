# 数据目录说明

本目录是本地保留数据区，除本说明文件外全部不纳入 Git。目录由项目根整理而来，内容仅移动位置，未重建、未重新下载、未修改数据内容。

## 目录与规模（迁移后清点）

| 目录 | 文件数 | 字节数 | 内容与用途 |
|---|---:|---:|---|
| `knowledge_base/` | 33 | 26,330,204 | `raw_text/` 原文（如 `npm_artifacts.json`）、`chunks/` 文本块、`images/` 公开展品图（重建索引来源；不读取游客照片或 `glasses/pulled`） |
| `models/` | 57 | 7,514,264,644 | 原本地模型权重：`clip-vit-base`、`bge-m3`、`qwen3-1.7b`（含 Qwen3-1.7B-Q4_K_M.gguf） |
| `vector_db/` | 1,441 | 101,661,352 | 旧 Chroma 库 `images/`、`sculptures/`；独立网关索引 `gateway-qwen3-vl-embedding-2b/` |
| `test_output/` | 48 | 1,606,538 | 测试报告与历史输出（`gateway/` 下有 `live-results.json`、`formal-live-results.json`、`formal-health.json`、`recognition-results.json`、`original-assets-verification.json` 等） |
| **合计** | **1,579** | **7,643,862,738** | 不含 `server/` 运行缓存/证书、`glasses/platform-tools` 与 `glasses/pulled` |

## 网关向量库与正式批次

- 根目录：`vector_db/gateway-qwen3-vl-embedding-2b/`
- `active.json` 当前正式指针：批次 **`20261129T032653Z-37099ef6a812`**，模型 `qwen3-vl-embedding-2b`，维度 `2048`，pipeline `qwen-vl-rgb-jpeg-v1`，记录计数 `images: 28`、`texts: 672`，`manifest_sha256` 与批次内 manifest 校验一致。
- 批次内包含 `sources.json`、`checkpoints/`、`chroma.sqlite3`、`manifest.json`、`ready` 及 Chroma 索引目录；`ready` 标记后加载/激活会严格校验文档、元数据、向量摘要与 checkpoint，不自动修补坏库。
- 先前测试批次 `20261129T030159Z-310b15d38bad` 保留作来源追溯（正式批次复用其已校验的 700 条 checkpoint 完成持久化修复，未新增模型调用）。
- 旧库 `vector_db/images/`、`vector_db/sculptures/` 保留原状；重建工具仅通过 SQLite `mode=ro` 只读读取。原数据规模：672 文本块、469 个不同文本展品名、28 张图片；图像标签“竹雕獸面紋貫耳壺证明”在新索引映射到正文名“竹雕獸面紋貫耳壺”，原库不变。“銅貫耳瓶”只有图像无同名正文，查询返回明确缺资料，不借用其他展品。

## 路径解析

- 后端 `server/config.py` 默认数据根为 `<仓库根>/data`（因此 `BASE/models`、`BASE/vector_db` 等指向本目录），可用 `MUSEUM_DATA_ROOT` 覆盖；兼容既有测试/脚本的 `MUSEUM_BASE`。
- 网关重建脚本默认 `--base data`（参数应为包含 `knowledge_base/` 与 `vector_db/` 的数据根）；旧资料/测试脚本已改为从仓库根推导本目录，不再写死绝对路径。

## 保护规则与恢复

- 严禁删除或覆盖模型、知识库、向量库、测试数据；禁止重新下载模型、重新爬取知识库、擅自重建现有向量数据库。
- `.gitignore` 使用 `/data/*` + `!/data/README.md` 忽略其余内容，避免 7.5 GB 权重与受控测试数据进入 Git；`data/models/**/.gitattributes`（HuggingFace LFS 规则）随目录保留，不与 Git LFS 迁移混用。
- 备份/恢复：停后端后完整保留相对目录结构复制本目录；恢复后用后端 `/api/health` 验证索引计数与 active 批次，并核对文件校验值。不要清理 `server/gateway_runtime/` 中可能含游客数据的缓存；测试与正式输出分开处理。
- 不执行 `git lfs migrate`、重写 Git 历史、`git reset --hard`、`git clean -fd` 或删除 `.git/lfs`；Git 操作前先确认目标不在本数据目录。
