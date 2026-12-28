# PulseWeaver

AI 情报聚合、跨源事件聚类、定时推送与 Agent 问答平台。单管理员 JWT 鉴权，支持 SQLite 单文件存储与纯本地无 Key 降级运行，单 JAR 内嵌 React 管理后台交付。

## 功能概览

- **信源采集**：RSS / Atom / JSON Feed，支持 ETag / Last-Modified 304 增量、RSSHub 路径（如 `/github/trending/daily`）、OPML 导入导出、连续失败 5 次自动熔断。
- **去噪与聚类**：URL 规范化哈希精确去重 + SimHash（海明距离 ≤ 3）近似去重 + 向量余弦与标题 Jaccard 事件聚类（72h 窗口）。
- **双层摘要与时间线**：快模型快筛打分与增量判断 + 主模型结构化摘要（支持备用模型降级与本地抽取式摘要兜底），事件时间线记录 delta 与引用文章。
- **定时推送**：Cron 动态调度（无需重启）、DIGEST / BREAKING 模式、免打扰时段（DND）顺延合并、按字节预算自动拆卡、`(job_id, window_key, event_id)` 幂等去重、失败重试与部分窗口补发。
- **Agent 与 MCP**：工具调用问答、引用合法性校验、卡片上下文锚定（`parentMsgId` / 卡片按钮）、订阅变更 HITL 二次确认、25 条离线评测集；对外暴露标准 MCP Streamable HTTP 接口（`/mcp`）。
- **密钥安全**：模型 API Key 与飞书 Secret 使用 AES-GCM 加密后存入 SQLite `system_configs` 表。

## 技术栈

- 后端：Java 21、Spring Boot 4.2.1（WebMVC、JDBC、虚拟线程）、Spring AI 2.1.1、飞书 `oapi-sdk` 2.11、ROME、jsoup、Caffeine。
- 存储：SQLite（WAL 模式），10 张核心表（新库声明外键约束，服务层同步事务清理关联数据）。
- 前端：React 19、TypeScript、Vite 6、Tailwind CSS 3、lucide-react，构建产物打入 `src/main/resources/static`。

## 端口约定

| 场景 | 端口 | 说明 |
|---|---|---|
| 本地裸跑（`java -jar` / IDE） | `8088` | `application.yml` 默认 `8088`，避免与本机常见 8080 服务冲突 |
| Docker / docker compose | 容器内 `8080`，宿主机映射 `8080:8080` | Dockerfile、compose、`.env.example` 中的 8080 均指容器侧自洽端口 |
| Nginx 反代（`nginx.conf`） | 默认反代 `127.0.0.1:8080` | 若反代本地裸跑实例，把 `proxy_pass` 改为 `http://127.0.0.1:8088` |

如需修改本地裸跑端口，设置环境变量 `SERVER_PORT`（例如 `SERVER_PORT=8080`）。

## 快速启动

### 方式一：Docker Compose（推荐部署）

```bash
cp .env.example .env
# 编辑 .env，修改 PULSE_ADMIN_PASSWORD、PULSE_JWT_SECRET、PULSE_MASTER_KEY
docker compose up -d --build
# 可选：同时启动 RSSHub（添加信源时填 rsshubBase=http://rsshub:1200 或用路由 /xxx 自动拼接）
docker compose --profile rsshub up -d --build
```

访问 `http://localhost:8080`。Docker 默认 `PULSE_SEED_DEMO=false`（不注入演示事件，但仍会初始化默认推送任务）。

### 方式二：本地一键脚本构建并运行

要求本机已安装 JDK 21+ 与 Node.js 20+。构建脚本会自动定位 `~/.jdks/jdk-21*`，清理旧的静态资源后再嵌入前端 dist 打包：

- Windows：`scripts\build-all.bat`
- macOS / Linux / Git Bash：`bash scripts/build-all.sh`

运行：

```bash
# 默认 http://localhost:8088 （默认账号 admin / admin123，仅限本地开发）
java -jar target/pulseweaver-1.0.0.jar
```

### 方式三：分开开发

```bash
# 1. 后端（先确保 JAVA_HOME 指向 JDK 21）
./mvnw.cmd spring-boot:run        # Windows（Git Bash 中请用 cmd //c "mvnw.cmd spring-boot:run"）
./mvnw spring-boot:run            # Linux/macOS

# 2. 前端热更新开发（Vite 默认 5173，已在 CORS 白名单中）
cd frontend && npm ci && npm run dev
```

> 提示：如果 Maven 需要走本地代理，Java 不会自动读取 `HTTPS_PROXY` 环境变量，请在 `~/.m2/settings.xml` 中配置 `<proxies>`，或通过 `-Dhttps.proxyHost=... -Dhttps.proxyPort=...` 传入。

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `SERVER_PORT` | `8088`（Docker 内为 `8080`） | HTTP 监听端口 |
| `PULSE_DB_PATH` | `./data/pulseweaver.db` | SQLite 数据库文件路径 |
| `PULSE_ADMIN_USERNAME` | `admin` | 管理员账号 |
| `PULSE_ADMIN_PASSWORD` | `admin123` | 管理员密码（生产必须修改） |
| `PULSE_JWT_SECRET` | 内置开发密钥 | JWT HMAC-SHA256 密钥，至少 32 字节 |
| `PULSE_MASTER_KEY` | 内置开发密钥 | AES-GCM 主密钥。**注意：更换后旧库中已加密的 API Key / Secret 无法解密，需重新录入** |
| `PULSE_SEED_DEMO` | `true`（Docker 为 `false`） | 是否注入演示事件与 Trace（默认推送任务无论是否开启都会补齐） |
| `PULSE_CORS_ORIGINS` | `http://localhost:5173,http://localhost:8088,...` | 允许的跨域来源白名单 |
| `PULSE_COLLECT_ENABLED` | `true` | 是否启用后台定时抓取 |
| `PULSE_COLLECT_INTERVAL_MS` | `600000`（10 分钟） | 定时抓取间隔（启动后 30 秒首次执行） |
| `PULSE_STRICT_SECURITY` | `false` | 设为 `true` 时，若仍为默认弱口令/默认密钥或密钥长度不足，启动直接失败 |
| `PULSE_SSRF_ALLOW_PRIVATE` | `true` | `true` 时允许信源/LLM 访问回环与私网地址（兼容本地 RSSHub、Ollama）；`false` 时全部禁止。**云元数据地址任何模式下都拦截** |
| `PULSE_TRUSTED_PROXIES` | 空（不信任任何代理头） | 逗号分隔的可信反向代理 IP/CIDR（如 `127.0.0.1/32,10.0.0.0/8`），配置后才会采信这些来源传来的 `X-Forwarded-For` / `X-Real-IP` |

未配置任何模型 API Key 时，系统自动回退到本地确定性规划器、本地哈希向量与抽取式摘要，所有核心流程仍可离线跑通。

## 模型池与预算

在管理后台「模型与系统设置」中配置 4 个槽位（OpenAI 兼容接口，`baseUrl` 填到 `/v1` 即可）：

- `fast`：事件快筛打分、FAST_ONLY 降级摘要
- `main`：主摘要生成、Agent 复杂推理
- `fallback`：主模型 429 / 5xx / 超时时的自动降级模型
- `embedding`：远程向量模型（未配置或调用失败自动回退本地 256 维向量）

预算策略支持日 / 月 Token 预算（月度累计），超限动作支持 `PAUSE_LOW_SCORE`（暂停低分摘要）、`FAST_ONLY`（仅用快模型）与 `PAUSE_ALL`（暂停摘要仅保留打分）。

## 飞书 Bot 接入

支持两种投递通道：

### 1. 飞书自建应用机器人（支持问答交互、卡片按钮、长连接，无需公网 IP）

1. 在飞书开放平台创建**企业自建应用**，开启「机器人」能力。
2. 开通权限：`im:message`（获取与发送消息）、`im:message:send_as_bot`（以应用身份发消息）。
3. 「事件订阅」中选择**使用长连接接收事件**，添加事件 `im.message.receive_v1`（接收消息）；在「回调订阅」中同样使用长连接并添加 `card.action.trigger`（卡片回传交互，用于 HITL 确认按钮与卡片追问按钮）。
4. 发布应用版本并让管理员审核通过，把机器人拉进目标群（或与机器人单聊）。
5. 在 PulseWeaver「模型与系统设置 → 飞书渠道」填入 `App ID` 和 `App Secret` 并启用。服务会通过 WebSocket 长连接自动建立会话。
6. 推送任务 `channel` 填 `FEISHU`，`targetId` 填写目标会话：
   - 群聊：`chat:oc_xxxxxxxx` 或直接 `oc_xxxxxxxx`
   - 指定成员私聊：`open:ou_xxxxxxxx` 或直接 `ou_xxxxxxxx`
   - 卡片底部按钮/后台追问链接依赖 `PULSE_PUBLIC_URL`（外网可访问地址时用于拼接跳转链接）。

### 2. 自定义机器人 Webhook（单向推送，最简单）

无需 App ID/Secret：推送任务的 `channel` 选 `WEBHOOK`，`targetId` 填完整的飞书群自定义机器人 Webhook 地址（`https://open.feishu.cn/open-apis/bot/v2/hook/...`）。

`MOCK` 渠道（默认演示任务使用）不会真实外发，只在本地记录投递结果用于预览和幂等测试。

## MCP 接入（Streamable HTTP）

端点：`POST /mcp`（另有 `GET /mcp` 返回服务信息）。

鉴权：请求头 `Authorization: Bearer <MCP_TOKEN>`。MCP Token 在「模型与系统设置」中查看与轮换，保存在服务端加密配置中（非 JWT）。

会话规则：`initialize` 响应会返回 `Mcp-Session-Id` 响应头；后续请求建议携带该 `Mcp-Session-Id`（服务端保持稳定会话 ID，不带也会兼容无状态调用）。

```bash
# 1. 初始化握手
curl -i -X POST http://localhost:8088/mcp \
  -H "Authorization: Bearer <MCP_TOKEN>" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"demo","version":"1.0"}}}'
# 响应头包含 Mcp-Session-Id: <sid>

# 2. 列出工具（6 个工具：搜索归档、事件时间线、信源观点对比、抓取外部网页、生成订阅变更、导出 Markdown 等）
curl -X POST http://localhost:8088/mcp \
  -H "Authorization: Bearer <MCP_TOKEN>" \
  -H "Mcp-Session-Id: <sid>" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'

# 3. 调用工具
curl -X POST http://localhost:8088/mcp \
  -H "Authorization: Bearer <MCP_TOKEN>" \
  -H "Mcp-Session-Id: <sid>" \
  -H "Content-Type: application/json" \
  -d '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_news_archive","arguments":{"query":"OpenAI"}}}'
```

## 安全设计说明

- **JWT 传递**：仅接受请求头 `Authorization: Bearer <token>`，**不支持** URL `?access_token=`（避免泄漏到访问日志、浏览器历史与 Referer）。校验签名前强制核对 header `alg == HS256`。前端 Token 存于 `localStorage`（无 Cookie CSRF 面，但需防范 XSS，应用已加全局 ErrorBoundary 与 CORS 白名单）。
- **登录限流**：同一 IP + 用户名失败 8 次锁定 5 分钟。默认只按 `remoteAddr` 统计，不信任客户端伪造的 `X-Forwarded-For`；只有配置了 `PULSE_TRUSTED_PROXIES` 且直连来源匹配可信代理时才解析代理头（从右往左跳过可信跳点）。
- **SSRF 防护**：Agent 抓取外部网页工具（`read_external_url`）严格禁止所有回环/私网/保留地址并逐跳校验最多 3 次重定向；RSS 抓取和 LLM 网关关闭自动重定向、逐跳校验目标 URL。云元数据端点（`169.254.169.254`、`fd00:ec2::254`、阿里云 `100.100.100.200`）、链路本地与组播段在**任何模式**下均拦截。已知残余限制：Java `HttpClient` 在 DNS 解析校验与实际连接之间存在理论上的 DNS Rebinding 时间窗口，公网不可信环境建议配合出站网络策略或设置 `PULSE_SSRF_ALLOW_PRIVATE=false`。

## 测试与冒烟验证

```bash
# 单元与集成测试（使用临时 SQLite 库，不污染 ./data）
./mvnw.cmd test

# 启动实例后的端到端实时冒烟（自动拉起本地 mock RSS，默认打 http://localhost:8088）
python scripts/e2e_smoke.py http://localhost:8088
# 若修改了管理员账号密码，可通过环境变量传入：
# PULSE_ADMIN_USERNAME=admin PULSE_ADMIN_PASSWORD=xxx python scripts/e2e_smoke.py
```
