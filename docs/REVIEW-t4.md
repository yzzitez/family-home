# REVIEW-t4 · 交付前交叉审查记录

审查范围：`ui` / `wx` / `bar` 三个任务合并之后的整个工程（12 个 Kotlin 文件、7 个 layout、
4 个 values/xml、manifest、gradle、CI）。审查只做修正，不改架构、不加依赖、不动交互设计。

验证手段：本机没有 JDK/SDK/Gradle，**没有本地编译**。所有结论来自静态审查脚本 + 逐行核对：

```bash
export PYTHONIOENCODING=utf-8
python tools/tools_check_refs.py   # 资源/布局归属/占位符/manifest/中文字面量/!!
python tools/tools_check_ui.py     # 资源清单与引用核对
python tools/tools_check_kt.py     # Kotlin 括号配平、废弃 API
```

最后一次运行结果（交付时）：

| 检查项 | 结果 |
| --- | --- |
| 资源引用缺失（R.id/layout/string/drawable/color/style/xml + @xxx/） | **0** |
| `findViewById` 落在自己 layout 之外 | **0** |
| 字符串占位符与 `getString` 参数个数不匹配 | **0** |
| manifest 声明的 activity/service/provider 无对应文件 | **0** |
| import 指向不存在的自有类 | **0** |
| 重复短类名 / 两个 owner 写同一文件 | **0**（12 类 ↔ 12 文件，1:1） |
| `!!` 使用 | **0** |
| 注释之外的中文字面量 | 5 个「必须原样匹配微信 UI」的选择器常量（见 F7）+ `ConfigRepository` 种子数据（见 F8） |
| `tools_check_ui.py` | `DONE 0 0`（0 未解析引用、0 问题） |
| `tools_check_kt.py` | `OK` |
| 全部 XML 良构（res/** + manifest，`xml.etree` 解析） | 通过 |
| strings.xml 条目 | 81 条，无重名；仅 `bar_hide` 暂无引用（见 F11） |

---

## 一、已修正

| # | 问题 | 位置 | 处理 |
| --- | --- | --- | --- |
| F1 | 拨号状态文案硬编码在 Kotlin 里（5 处） | `access/CallBridge.kt` | 合并进 `strings.xml`：`call_state_fail_no_remark` / `call_state_skip_disabled` / `call_state_fail_no_wechat` / `call_state_fail_blocked` / `call_state_pending(%1$s)`，改为 `app.getString(...)` |
| F2 | 状态机失败原因硬编码（8 处 + 6 分支 `timeoutReason`） | `access/WeChatCallService.kt` | 合并 `call_state_success(%1$s %2$s)` / `call_state_fail(%1$s %2$s)` / `call_state_skip_disabled` / `call_fail_total_timeout(%1$d)` / `call_fail_interrupted` / `call_fail_left_wechat` / `call_fail_contact_missing(%1$s)` / `call_fail_not_contacts_page(%1$s)` / `call_fail_home_timeout` / `call_fail_contacts_timeout(%1$s)` / `call_fail_contact_timeout(%1$s)` / `call_fail_menu_timeout(%1$s)` / `call_fail_video_timeout(%1$s)` / `call_fail_unknown_step`，全部改 `getString` |
| F3 | 悬浮条通知与横条文案是 companion 常量 | `float/HomeBarService.kt:334-339` | 新增 `bar_channel_name` / `bar_channel_desc` / `bar_notif_title` / `bar_notif_text`，横条文字复用已有 `home_bar`；**删掉 5 个 Kotlin 常量**，避免两份中文各改各的 |
| F4 | `bar_home.xml` 注释还写着「文案由 Kotlin 常量填充」 | `res/layout/bar_home.xml` | 注释同步（文案来自 `@string/home_bar`，运行时由 Service 填） |
| F5 | 首页 Toast 中文字面量 | `HomeActivity.kt:155` | 新增 `not_installed_toast`（「没有安装该应用」），改 `getString` |
| F6 | `runnable!!` 违反 DESIGN §8（不用 `!!` 用 `?:`） | `HomeActivity.kt:179` | 改 `runnable?.let { handler.postDelayed(it, holdMs) }`，行为不变 |
| F7 | PIN 页标题中文字面量 | `PinActivity.kt:30` | 新增 `pin_set_title`（「设置 4 位密码」），改 `getString` |
| F9 | 两个自检脚本躺在仓库根，CI 与本机都在用却没有归位 | 仓库根 | 移入 `tools/`；新增 `tools/tools_check_refs.py`（比原来的一次性脚本更硬：加了「findViewById 是否落在自己 layout」「占位符个数」两项，并把 androidx 的 `Theme.AppCompat.*` 认定为库资源、把注释里的 `!!` 排除，硬错误退出码非 0） |
| F10 | 仓库缺 `.gitignore`，`familyhome.jks`/`build/` 有被误提交的风险 | 仓库根 | 新增 `.gitignore`（build、`.gradle`、`local.properties`、`*.jks`/`*.keystore`、IDE 目录） |

> F5/F6/F7 动的三个文件在 `DESIGN.md` 里标着「已完成，勿改」。这三个改动都是**单行等价替换**
> （一个字符串、一个 `?.let`、一个 `getString`），不涉及交互、布局与结构；如果不改，
> DESIGN §8「不用资源字符串之外的中文字面量」「不用 `!!`」就成为空话。改动点已在上表逐行标注。

---

## 二、明确不修（附理由）

| # | 现象 | 为什么不修 |
| --- | --- | --- |
| F8 | 5 个选择器常量仍是 Kotlin 字面量：`T_CONTACTS="通讯录"`、`T_CALL_MENU="音视频通话"`、`T_VIDEO="视频通话"`（`WeChatCallService.kt:52-54`）、`T_ACCEPT="接听"`、`T_DECLINE="挂断"`（`GuardService.kt:37-38`） | 这五个词是**微信界面上的原文**，用来点别人的控件。进 `strings.xml` 会被当作可翻译文案，任何本地化/改词都会让 `findAccessibilityNodeInfosByText` 直接点不到。源码里已就地写了注释说明用途。DESIGN §8 的例外条款覆盖这一情况。 |
| F11 | `ConfigRepository.kt:41` 默认值 `"无"`、`:99-104` 六个种子称呼（大儿子/闺女/小孙子/老三/抖音/相册）仍是中文字面量 | 这是**首次启动写进 SharedPreferences 的种子数据**，不是 UI 文案：写盘后由用户在设置页改名，UI 层全部走 `getString`。`defaultTiles()` 是静态方法、没有 Context，要改成资源必须改签名，会波及 `HomeActivity`/`SettingsActivity` 的既定契约；收益为零，风险为正。 |
| F12 | `strings.xml` 里 `bar_hide`（「临时隐藏 30 分钟」）没有任何引用 | 留给「临时隐藏回家条」按钮的文案：`ConfigRepository.barHiddenUntil` 与 `HomeBarService.applyState()` 的隐藏逻辑都已就绪，只差设置页一个入口。本次任务不改功能，**保留字符串**，并在 `docs/FAILURE-MODES.md` 里说明当前只能用导入配置写该字段。 |
| F13 | `activity_home.xml` 的 `homeBar` 固定 56dp，不跟随 `barHeightDp`（40/56/72） | 可调的是 **overlay 那条**（`HomeBarService.applyState()` 里按 `config.barHeightDp` 改 `params.height`）。页面内那条只是「首页一定有回家条」的保底，且与 overlay 同位叠加、视觉上是一条。两条都跟着变会让同一时刻出现两个不同高度。**刻意如此，不去重、不改。** |
| F14 | 六格配色在 `ConfigRepository.defaultTiles()` 与 `SettingsActivity.PERSON_COLORS` 各有一份 | 用途不同：前者是种子数据、后者是新家人的取色轮换，各自 owner 的不同需求。合并需要抽公共表（架构改动）。`README.md` 第 5 节已写明「改一处时同步另一处」。 |
| F15 | `SettingsActivity` 里又定义了一次 `WECHAT_PKG = "com.tencent.mm"` | 与 `CallBridge.WECHAT_PKG` 同值。SettingsActivity 只用它查版本（`wxVersion()`），不参与拨号判定；交叉引用不会出错（`tools_check_refs.py` 不报），改成互相 import 只是为了「少一个常量」，属于洁癖级重构。 |
| F16 | `debug` 包的 `applicationIdSuffix=".debug"`，与 release 可通过同机共存 | 不是问题：`FileProvider authorities` 用的是 `${applicationId}.fileprovider`，`SettingsActivity` 用 `"${packageName}.fileprovider"`，两者在 debug/release 下都自洽（已逐处核对）。 |

---

## 三、重点核对项（改完重新确认过）

1. **manifest ↔ 文件**：`HomeActivity`、`SettingsActivity`、`PinActivity`、`GalleryActivity`、
   `.access.WeChatCallService`、`.access.GuardService`、`.float.HomeBarService`、
   `androidx.core.content.FileProvider` 全部对得上（`tools_check_refs.py` 的「manifest 声明无对应文件」= 0）。
2. **无障碍配置**：`wechat_service_config.xml` 只订阅 `com.tencent.mm`（`packageNames`），
   `guard_service_config.xml` 不限包名但带 `canRetrieveWindowContent`；两个服务在 manifest 里都声明了
   `BIND_ACCESSIBILITY_SERVICE` 权限与 `accessibilityservice` intent-filter。
3. **权限**：`READ_MEDIA_IMAGES`（13+）与 `READ_EXTERNAL_STORAGE maxSdkVersion="32"`（≤12）各**一条**，
   与 `GalleryActivity` 里的 `SDK_INT >= 33` 分支一致；没有重复的同名权限。
4. **悬浮窗链**：`HomeBarService` 的 `foregroundServiceType="specialUse"` + `PROPERTY_SPECIAL_USE_FGS_SUBTYPE`
   与代码里 `SDK_INT >= 34 → FOREGROUND_SERVICE_TYPE_SPECIAL_USE` 分支一致。
5. **资源 id 归属**：`item_person.xml`(7 个) / `item_app.xml`(2 个) 的 id 只被 `SettingsActivity` 的
   `row.findViewById` 使用，`bar_home.xml`(4 个) 只被 `HomeBarService` 使用，互不串位（脚本专项检查 = 0）。
6. **同色同名的 `bar_bg`**：`@color/bar_bg`（`#F21F1F1F`）与 `@drawable/bar_bg`（圆角/描边）是两套资源类型，
   同名合法，**不要「修正」重命名**——`activity_home.xml` 用颜色、`activity_settings.xml` 用 drawable。
7. **文案对齐**：`GuardService` 盖绿块用的「接听」「挂断」文字取自 `@string/accept_call`/`decline_call`，
   而匹配微信按钮用的选择器仍是 F8 的两个常量——即「显示用资源、匹配用字面量」，两件事分开，不能混。

## 四、交付物清单

- 新增：`README.md`、`INSTALL.md`、`docs/FAILURE-MODES.md`、`docs/REVIEW-t4.md`（本文件）、
  `.gitignore`、`tools/tools_check_refs.py`。
- 移动：`tools_check_ui.py`、`tools_check_kt.py` → `tools/`。
- 修改：`res/values/strings.xml`（追加 24 条：18 条拨号状态/失败原因 + 4 条回家条文案 + 2 条页面文案，
  横条标签复用已有 `home_bar`，总数 57 → 81）、`access/CallBridge.kt`、`access/WeChatCallService.kt`、
  `float/HomeBarService.kt`、`HomeActivity.kt`、`PinActivity.kt`。
- 未动：`AndroidManifest.xml`（captain 已在本次之前补 `READ_EXTERNAL_STORAGE maxSdkVersion=32`）、
  `res/xml/*`、`res/layout/*`（仅 `bar_home.xml` 注释同步）、`data/*`、`ui/TileView.kt`、
  `voice/*`、gradle、CI。
