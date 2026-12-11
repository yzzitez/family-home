# 家庭桌面（FamilyHome）设计与实现基准 v1.0

给不识字老人用的 Android 极简桌面。3 行 × 2 列色块，电视式"选中→再按一次"交互，微信视频一键拨号。

## 0. 硬基线

| 项 | 值 |
|---|---|
| 目标机 | Redmi Note 10 Pro（MIUI，Android 13/14） |
| 语言/框架 | Kotlin + 传统 View/XML，**不引入 Compose、不引入第三方 SDK** |
| gradle | AGP 8.5.2 / Kotlin 1.9.24 / Gradle 8.7 |
| minSdk / targetSdk / compileSdk | 29 / 34 / 34 |
| 包名 | `com.family.home` |
| 签名 | 固定 keystore（CI 用 secrets 注入），保证覆盖升级 |
| 构建 | GitHub Actions `.github/workflows/build.yml` 出 release APK |
| 本机现状 | **没有 JDK/SDK/Gradle，无法本地编译**，只能静态审查 + 云端构建 |
| 不做 | 远程协助、云同步、iOS、接打普通电话、短信 |

## 1. 首页（唯一界面，老人只看这一屏）

3 行 × 2 列，永不滚动，无文字标题，无时间显示。

| 位置 | 内容 | 底色 | 说明 |
|---|---|---|---|
| 行1左 | 大儿子（真人圆脸） | `#FF6D00` | 微信视频 |
| 行1右 | 闺女（真人圆脸） | `#1565C0` | 微信视频 |
| 行2左 | 小孙子（真人圆脸） | `#6A1B9A` | 微信视频 |
| 行2右 | 老三（真人圆脸） | `#2E7D32` | 微信视频 |
| 行3左 | 抖音（应用图标） | `#E91E63` | 打开 `com.ss.android.ugc.aweme` |
| 行3右 | 相册 | `#00838F` | 全屏大图，左右滑，点一下回首页 |

- 每格 ≥180dp 宽 × ≥200dp 高；圆形图片直径 = 较窄边的 46%；称呼 20sp 白字置于图下（给家属看，老人靠脸认）。
- 底部常驻**全宽回家条**：高 56dp（可调 40/56/72），底色 `#F21F1F1F`，白房子图标 28dp + "回首页" 24sp 白字，整条可点回首页。
- 回家条右端 72dp 为**设置热区**（几乎不可见的暗纹），长按 3 秒进 PIN 页。

## 2. 交互规则（钉死）

1. **第一次点**某格：该格描 6dp 白边 + 白色呼吸光晕（不缩放），并播报。
2. **3 秒内再点同一格**：执行。超过 3 秒或点别格：焦点转移/熄灭，重新计时。
3. 播报文案：家人 = "{称呼}，再按一下就打电话"；应用 = "{名称}，再按一下就打开"。若该家人录了提示音，**先播录音再播 TTS**。
4. 执行时短震 60ms。
5. **没有底部确认条**（已明确取消）。
6. 双击（3 秒内两次）等价于上面第 2 条，即家属快速操作天然可用。

## 3. 微信视频自动拨号

路径：打开微信 → 点"通讯录" → 找"微信备注名" → 点"音视频通话" → 点"视频通话"。

- 每步**校验当前界面**；任一环节找不到预期控件 → **降级为"只打开微信"** 并播报"请找家人帮忙"。
- 通讯录找不到人时自动下滑最多 3 屏。
- 设置页有**总开关** `wechatEnabled`；关闭时只播报"请找家人帮忙"。
- 记录"上次自动拨号结果"到 `ConfigRepository.lastCallResult`，设置页诊断区展示。

## 4. 护栏（GuardService）

- 检测到通知栏下拉 / 最近任务界面 → `GLOBAL_ACTION_BACK` 回首页（维护模式下不拦）。
- 检测到微信来电界面 → 整屏盖**大绿块"接听"**（点哪都接），角落保留小字"挂断"。
- 维护模式：`ConfigRepository.isMaintainMode()` 为真时以上拦截全部失效。

## 5. 权限与系统设置（装机 6 步，写进 INSTALL.md）

1. 权限 → 显示悬浮窗（回家条）
2. 省电策略 → 无限制
3. 自启动 → 开
4. 最近任务 → 加锁
5. 无障碍 → 开启"家庭桌面服务"（两个 service 合并展示）
6. 默认应用 → 桌面 → 家庭桌面；抖音开长辈模式

## 6. 文件归属（避免写冲突）

| 归属 | 文件 |
|---|---|
| 已完成（勿改） | `HomeActivity.kt`、`PinActivity.kt`、`TileView.kt`、`Speaker.kt`、`VoiceRecorder.kt`、`Tile.kt`、`ConfigRepository.kt`、`AndroidManifest.xml`、`res/xml/*`、`activity_home.xml`、`activity_pin.xml`、gradle 文件、CI |
| settings-ui | `SettingsActivity.kt`、`GalleryActivity.kt`、`res/layout/activity_settings.xml`、`activity_gallery.xml`、`layout/item_person.xml`、`res/values/strings.xml`（唯一 owner） |
| wechat-access | `access/CallBridge.kt`、`access/WeChatCallService.kt`、`access/GuardService.kt` |
| float-bar | `float/HomeBarService.kt`、`res/layout/bar_home.xml`、`res/drawable/bar_bg.xml`、`drawable/ic_home.xml` |
| integrator | `README.md`、`INSTALL.md`、`docs/*`、交叉引用修正 |

## 7. 已有契约（调用方已写死，实现方必须匹配）

```kotlin
// HomeActivity 已调用：
com.family.home.access.CallBridge.request(context: Context, remark: String)

// HomeActivity 已启动：
com.family.home.float.HomeBarService   // 用 ContextCompat.startForegroundService 启动

// HomeActivity 已跳转：
com.family.home.GalleryActivity        // 无 extra

// 已存在的仓库 API：
ConfigRepository.get(ctx).tiles / pinHash / wechatEnabled / barHeightDp /
  maintainUntil / isMaintainMode() / lastCallResult / exportJson() / importJson()
ConfigRepository.defaultTiles()
```

## 8. 编码约定

- 全中文注释，注释解释"为什么"而不是"是什么"。
- 不新增第三方依赖；需要图标一律用 `@android:drawable/*` 或自绘 vector。
- 不用资源字符串之外的中文字面量（`float-bar`/`wechat-access` 若与 strings.xml 冲突，**改用 Kotlin 字符串常量并在 integrator 阶段合并**）。
- 全部 UI 走 XML，不自绘整页。
- 空安全：不用 `!!`，用 `?:`。
- 文件写完自检：import 齐全、无未定义符号、无引用不存在资源。

## 9. 验收标准

1. 老人不看字、30 秒内独立完成一次"给大儿子打视频"；
2. 连用 7 天，"找不到/退不出去"求助 ≤2 次；
3. 一天内误入错误页面 ≤1 次；
4. 微信自动拨号成功率 ≥8/10；
5. 重启后桌面仍是本 App，播报正常。
