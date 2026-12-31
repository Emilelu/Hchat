# Hchat（微信 8.0.42 适配 fork）

本仓库基于 [Hchat-dev/Hchat](https://github.com/Hchat-dev/Hchat) 主分支源码，目标是让 Hchat 在 **微信 8.0.42（Google Play 版，versionCode 2429）** 上尽可能可用。

仓库简介：适配 8.0.42 Play 版部分功能。

## 已做的适配

### 1. 屏蔽消息（MessageBlock）
- `MessageBlockChatLocator`：`refresh` 目标不再要求类名以 `com.tencent.mm.ui.chatting.adapter.` 开头。8.0.42 的聊天适配器被混淆（如 `h24.b`），改为按 `[handleMsgChange] isLockNotify:` 锚点 + 无参、返回 void 的签名匹配。
- `MessageBlockConversation`：新增 8.0.42 专用 fallback。原 Binding 结构在 8.0.42 上解析失败（`handleNotify(List)` 里没有 `(存储, String, int)` 形态的取数方法），改为直接 hook `updateConversation talker[...]` 所在的 `handleNotify(List)`，按 `bindings(action=block)` 过滤 notify 元素（元素字段 `a` 即 talker），被屏蔽会话不再写入未读/摘要。
- 实测：`8.0.42 会话过滤通知` 日志持续命中，屏蔽群的新消息不再更新会话列表。

### 2. 链接解析（LinkParse）
- 8.0.42 的消息写入方法是 `com.tencent.mm.storage.g4.En0(MsgInfo, boolean) -> long`，而原实现只认 `(long, MsgInfo, boolean) -> int`。
- `isMessageWriteMethod` 增加 8.0.42 形态；`LinkParseWriteGate.observeInsert` 按“返回值=本地 msgId、参数 0=消息对象”的布局校验 `status/isSend/talker`；写入 hook 按方法形态分流。

### 3. 朋友圈关键词屏蔽（Moments）
- 8.0.42 的 SNS 存储类被混淆（`v73.w0 extends k04.f`），原谓词按 `com.tencent.mm.plugin.sns.storage.` 前缀过滤会永远 0 命中。
- `isSnsTimelineQueryMethod` 改为沿继承链识别 `k04.f`，同时保留原包名前缀判断。

### 4. 编译修复
- `RemoveSubscribeAdsFeature`：4 处可空 `Method?` 的智能转换问题（`intercept(...)`/`Modifier.isStatic(...)`），补 `!!` 以适配当前依赖版本编译。

## 构建

- compileSdk 37 / JDK 21 / Gradle 9.x
- 签名沿用上游：`keystore/。。.jks` + 环境变量 `HCAT_STORE_PASSWORD` / `HCAT_KEY_ALIAS` / `HCAT_KEY_PASSWORD`
- 在 arm64 Termux 上构建时可加：
  - `android.aapt2FromMavenOverride=<termux>/bin/aapt2`
  - `org.gradle.java.home=<termux jdk>`
  - `GRADLE_OPTS=-Dhttps.protocols=TLSv1.2`（部分网络环境需要）

## 已知限制（8.0.42 尚未适配）

- 聊天适配器系列（消息气泡、文字颜色、聊天时间样式、左滑引用）：8.0.42 是 ListView/`getView` 体系，需单独实现。
- 朋友圈缓存（`SnsCachedPostStorage` 存储入口/入库方法仍为 0）。
- 聊天分组：分组可显示，但 `original_parent_refs` 为空时会打印“缺少可信原始父级”告警。
- 群发助手通道、通话状态事件、收藏语音筛选、finder 媒体下载、低版本小程序兼容等。

## 说明

本 fork 仅用于个人设备上的兼容性研究；上游版权与许可证见 `LICENSE`。
