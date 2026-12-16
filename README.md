# family-home · 家庭老人桌面

一台只给老人用的安卓手机桌面。没有应用抽屉、没有小组件、没有下拉可以翻出来的第二页：
屏幕上永远是 6 个大格子（4 个家人 + 抖音 + 相册），底下一条「回首页」的横条。
点家人格子 = 自动打开微信并拨出视频通话；点错也没关系，要连点两下才真的拨。

- 设计依据：`DESIGN.md`（产品需求、硬基线、交互时序、验收标准）
- 装机手顺：`INSTALL.md`（拿到新机照着做，6 步 + 抖音长辈模式 + 出事怎么救）
- 微信改版排查：`docs/FAILURE-MODES.md`
- 本次交付的交叉审查记录：`docs/REVIEW-t4.md`

## 1. 它做了什么

| 能力 | 实现 | 位置 |
| --- | --- | --- |
| 3×2 大格子桌面（永不滚动） | 自绘 `TileView`，大照片/图标 + 30sp 粗体称呼，最多两行；按色块亮度选择黑白文字 | `ui/TileView.kt`、`layout/activity_home.xml` |
| 防误触：第一次点持续高亮并读名称，3 秒内再点同一格才执行 | 高亮保留到选中其它格；返回首页保留高亮，但重新确认才执行 | `HomeActivity.kt` |
| 微信自动拨视频 | 无障碍服务按「通讯录 → 备注名 → 音视频通话 → 视频通话」逐步点 | `access/CallBridge.kt`、`access/WeChatCallService.kt` |
| 全程护栏 | 通知栏/最近任务自动返回；微信来电整屏绿块，点哪儿都接听 | `access/GuardService.kt` |
| 常驻悬浮回家条 | `TYPE_APPLICATION_OVERLAY` 前台服务，整条点一下回首页，长按 5 秒进设置；输入法显示时退到键盘后面 | `float/HomeBarService.kt`、`layout/bar_home.xml` |
| 家属设置页 | 家人四分区设置、应用包名、维护模式、导入导出、诊断 | `SettingsActivity.kt`、`layout/activity_settings.xml` |
| 相册 | `MediaStore` 最近 200 张全屏翻页，点一下退出 | `GalleryActivity.kt`、`layout/activity_gallery.xml` |
| 4 位 PIN | 首次进入设定，只存 SHA-256 | `PinActivity.kt` |
| 播报 | 选中时读名称；有家人录音则先播录音再读名称；检测中文语音可用性，诊断页可测试 | `voice/Speaker.kt`、`voice/VoiceRecorder.kt` |

## 2. 目标机与兼容范围

- **目标机**：Redmi Note 10 Pro（MIUI 14 / Android 13），这是 `DESIGN.md` 里写死的基线，装机步骤按 MIUI 写。
- **系统范围**：`minSdk 29`（Android 10）～ `targetSdk 34`（Android 14）。Android 13 以下读相册用 `READ_EXTERNAL_STORAGE`（manifest 里已带 `maxSdkVersion="32"`），13 及以上用 `READ_MEDIA_IMAGES`。
- **包名**：release `com.family.home`；debug 带后缀 `com.family.home.debug`（gradle 里 `applicationIdSuffix`，两个包可以同机共存，方便对照）。
- **技术栈**：Kotlin 1.9.24 + AGP 8.5.2 + Gradle 8.7，传统 View/XML。没有 Compose，没有任何第三方 SDK（依赖只有 androidx core/appcompat/constraintlayout/recyclerview/documentfile）。
- **不做**：远程协助、云同步、iOS、普通电话与短信、后台联网。

## 3. 目录结构

```
family-home/
├── .github/workflows/build.yml     CI：push main 或手动触发 → release APK
├── DESIGN.md                       需求与硬基线（唯一权威）
├── README.md                       本文件
├── INSTALL.md                      装机手顺
├── docs/
│   ├── FAILURE-MODES.md            故障与微信改版排查
│   └── REVIEW-t4.md                交付前交叉审查记录
├── tools/
│   ├── tools_check_refs.py         交叉引用审查（资源/布局/manifest/占位符/中文字面量/!!）
│   ├── tools_check_ui.py           UI 资源清单与引用核对
│   └── tools_check_kt.py           Kotlin 括号配平、废弃 API 等
├── app/
│   ├── build.gradle.kts            minSdk 29 / targetSdk 34 / 签名读环境变量
│   ├── proguard-rules.pro
│   └── src/main/
│       ├── AndroidManifest.xml     四个 Activity、两个无障碍服务、一个悬浮窗服务、FileProvider
│       ├── java/com/family/home/
│       │   ├── HomeActivity.kt     首页：格子绑定、双确认、长按进设置
│       │   ├── SettingsActivity.kt 家属设置（四分区）
│       │   ├── GalleryActivity.kt  相册
│       │   ├── PinActivity.kt      4 位 PIN
│       │   ├── access/             微信自动拨号 + 护栏（无障碍）
│       │   ├── float/              悬浮回家条（前台服务）
│       │   ├── data/               ConfigRepository（SharedPreferences）、Tile
│       │   ├── ui/                 TileView 自绘格子
│       │   └── voice/              Speaker（TTS/录音播放）、VoiceRecorder
│       └── res/
│           ├── layout/             activity_home/settings/gallery/pin、bar_home、item_person、item_app
│           ├── values/             strings.xml（全部中文文案）、colors.xml、themes.xml
│           ├── drawable/           bar_bg、ic_home、ic_launcher
│           └── xml/                file_paths、wechat_service_config、guard_service_config
├── build.gradle.kts / settings.gradle.kts / gradle.properties
```

运行期数据（不在仓库里）：

- `SharedPreferences("family_home")`：`tiles`（6 格 JSON）、`pin`（SHA-256）、`wx_on`、`bar_h`、`maintain`、`bar_hide`、`last_call`。
- 家人照片 `filesDir/photos/<id>.jpg`（最长边 720px），录音 `filesDir/voices/<id>.m4a`（3 秒 AAC）。
- 待拨任务 `SharedPreferences("family_home_access")`：`pending_remark` / `pending_at`（`elapsedRealtime`，90 秒过期）。

## 4. 构建

### 4.1 云编译（推荐，也是唯一验证过的方式）

仓库**没有** gradle wrapper，CI 用 `gradle/actions/setup-gradle` 提供 Gradle 8.7，所以不需要提交 `gradlew`。

1. 在 GitHub 仓库 → Settings → Secrets and variables → Actions 建 4 个 secret：

   | Secret | 内容 |
   | --- | --- |
   | `KEYSTORE_BASE64` | 固定 keystore 的 base64：`base64 -w0 familyhome.jks`（macOS 用 `base64 -i familyhome.jks`） |
   | `KEYSTORE_PASSWORD` | keystore 口令 |
   | `KEY_ALIAS` | key 别名 |
   | `KEY_PASSWORD` | key 口令 |

   keystore 一定要留档：换了签名，老人手机上装新包就必须先卸载（会丢配置和照片）。

   **手上没有 JDK、也没有现成 keystore 时**：push 上去后，先在 Actions 里手动跑一次
   `Make keystore`（`.github/workflows/make-keystore.yml`，`workflow_dispatch`，填 alias 和口令），
   跑完从该次运行的 Summary 里复制 `KEYSTORE_BASE64` 整行，同时下载 artifact `familyhome-keystore`
   并把 `familyhome.jks` 离线存一份。之后再回来填上面 4 个 secret。

2. `push` 到 `main`，或 Actions 页面手动 `Run workflow`（`workflow_dispatch`）。
3. 跑完在 Actions → 该次运行 → Artifacts 下载 `family-home-apk`（`app/build/outputs/apk/release/*.apk`，保留 30 天）。日志尾部会打印 `BUILD SUCCESSFUL`。

CI 的实质命令是：

```bash
echo "$KEYSTORE_BASE64" | base64 -d > familyhome.jks
gradle assembleRelease --no-daemon --stacktrace
```

`app/build.gradle.kts` 读 `KEYSTORE_PATH`（缺省 `familyhome.jks`）、`KEYSTORE_PASSWORD`、`KEY_ALIAS`、`KEY_PASSWORD`，四个环境变量由 workflow 从 secret 注入。

### 4.2 本地构建（需要自备 JDK/SDK）

交付机没有 JDK/SDK/Gradle，本地编译从未在这台机器上跑过。真要本地编：

```bash
# JDK 17 + Android SDK Platform 34 + Build-Tools 34.x，ANDROID_HOME 指过去
gradle wrapper --gradle-version 8.7   # 仓库没有 wrapper，先生成一次（生成的 gradlew 可提交）
./gradlew assembleRelease
```

改完代码先跑静态自检（见 4.3），再交给 CI，比来回改 CI 快。

### 4.3 静态自检（本机唯一可用的验证手段）

```bash
export PYTHONIOENCODING=utf-8          # PowerShell：$env:PYTHONIOENCODING="utf-8"
python tools/tools_check_refs.py       # 资源引用/布局归属/占位符/manifest/中文字面量/!!
python tools/tools_check_ui.py         # 资源清单与引用核对
python tools/tools_check_kt.py         # Kotlin 括号配平、废弃 API
```

`tools_check_refs.py` 的结论行出现 `硬错误 0 项` 且退出码 0 才算过。它检查的是：

- Kotlin/XML 里每个 `R.id.*`、`R.layout.*`、`R.string.*`、`R.drawable.*`、`R.color.*`、`R.style.*`、`R.xml.*` 都有定义；
- 每个 `findViewById(R.id.X)` 落在本文件 `setContentView`/`inflate` 过的 layout 里（防串布局）；
- `getString(R.string.x, ...)` 的参数个数与字符串里的 `%1$s` 对得上；
- manifest 里声明的 activity/service/provider 都有对应 Kotlin 文件；
- 列出注释之外的中文字面量与 `!!`（当前只剩 5 个「必须与微信 UI 原样匹配」的选择器常量 + `ConfigRepository` 的种子数据，见 `docs/REVIEW-t4.md`）。

## 5. 怎么改配色

颜色不要满地找，全工程只有四处：

1. **页面底色与回家条底色**：`res/values/colors.xml`
   - `bg`（首页底色，默认 `#0B0B0B` 近黑，老人看得清白字）
   - `bar_bg`（回家条 `#F21F1F1F`）、`white`
   - 注意 `drawable/bar_bg.xml` 里也有一个同名 `bar_bg`：一个是颜色资源、一个是 drawable，**不同类型同名是合法且刻意的**，不要改名。
2. **六格的默认色**：`data/ConfigRepository.kt` → `defaultTiles()`（`p1 #FF6D00 / p2 #1565C0 / p3 #6A1B9A / p4 #2E7D32 / a1 #E91E63 / g1 #00838F`）。
   - 这是**首次启动的种子数据**，改完只对新装/清数据的机器生效。已装好的机器用设置页「导出配置 → 改 color 字段 → 导入配置」。
3. **新增家人时的取色轮换**：`SettingsActivity.kt` 的 `PERSON_COLORS`（四色）。想跟 `defaultTiles()` 一致就同步改一处。
4. **维护模式的淡化**：`HomeBarService.applyState()` 里 `alpha = 0.4f`。

改完跑 4.3 的自检，`R.color.*` 缺失会被直接报出来。

## 6. 怎么改家人

### 6.1 在手机上改（正常路径）

1. 底部悬浮条任意位置长按 5 秒 → 输 4 位 PIN（首次进入是设定）。
2. 「家人」分区：改称呼、改微信备注名（**必须和微信里完全一致，一个字都不能差**，包括空格和表情）、选照片/拍照、录 3 秒声音、删除。
3. 每一键改动立即落盘，没有「保存」按钮；保存成功只看 Toast，不打断播报。
4. 「应用」分区：改格子名称与包名（抖音默认 `com.ss.android.ugc.aweme`）。
5. 「维护」分区：维护模式（10 分钟内锁与护栏全失效，家属调手机用）、恢复系统桌面、导出/导入配置。
6. 「诊断」分区：无障碍是否开启、微信版本、最后一次拨号结果、自动拨号总开关、回家条高度（40/56/72dp）。

### 6.2 用配置文件改（批量/远程指导）

`导出配置` 生成：

```json
{
  "tiles": [
    { "id": "p1", "kind": "PERSON", "label": "大儿子", "color": -37888,
      "photoPath": "/data/user/0/com.family.home/files/photos/p1.jpg",
      "wechatRemark": "大儿子", "voicePath": "…/voices/p1.m4a" },
    { "id": "a1", "kind": "APP", "label": "抖音", "color": -1507997,
      "pkg": "com.ss.android.ugc.aweme" }
  ],
  "wechatEnabled": true,
  "barHeightDp": 56
}
```

`kind` 只有 `PERSON` / `APP` / `GALLERY`；`color` 是 ARGB 整数（`0xFFFF6D00` 写成 `-37888`）；`photoPath`/`voicePath` 是绝对路径，跨机器导入后要重新选照片、重录声音。导入只要求 `tiles` 数组存在，其它字段缺了按默认值（`wechatEnabled=true`、`barHeightDp=56`）。

## 7. 交互时序（给家属看的说明）

- **打电话/开应用**：第一次点 → 格子持续亮白边、呼吸光晕，并读名称，如「抖音」。**3 秒内**再点同一格 → 短震一下，执行打开或拨号。超过 3 秒只取消执行确认，高亮一直保留到选中另一格；返回首页后也保留高亮，下一次点击重新开始确认。
- **回首页**：点唯一的底部悬浮条任意位置。首页只预留空间，不再绘制另一条按钮。
- **进设置**：悬浮条任意位置长按 5 秒 → PIN，按住 2.5 秒时显示继续按住的提示。
- **输入文字**：输入法显示时盖住悬浮条，避免误触和遮挡键盘；收起输入法后悬浮条重新露出。
- **辨认入口**：底部使用不透明亮黄色配黑色房子和大字。卡片沿用六种鲜艳色块，无照片时显示人物或相册图形。系统字体放大后文字与头像分别布局。
- **顶部状态栏**：首页保留时间、电量和信号，不再因设置为默认桌面而自动全屏。底部三键由系统和配套模块管理。
- **壁纸和图标**：壁纸铺到屏幕最顶端、延伸至透明状态栏后方，卡片仍避开状态栏和刘海；状态栏后加半透明暗底以便看清时间、电量。应用图标绕过系统自适应图标的圆角方形遮罩，统一裁圆；旧式透明圆角图标补圆形底色。
- **悬浮窗权限**：家属设置顶部可点「打开悬浮窗权限设置」；优先进入本应用授权页，不支持时退到权限列表或应用详情。返回设置页且已获权限时重新启动回家条。
- **调回家条高度**：设置滚动区始终避开至少 72dp 的最大档悬浮条，并额外留 16dp 间距。40/56/72dp 互相切换时不改变预留高度，底部选项能完整滚到悬浮条上方。
- **看照片**：相册格子 → 左右滑翻页 → 点一下退出。
- **出错时**：备注名未配置、拨号开关关闭、拨号服务未开启或未连接、微信未安装等都会显示文字并写入诊断。流程中失败也会显示原因。家属设置可测试名称播报，查看中文语音与媒体音量状态。

## 8. 已知限制

- 微信的界面文案（`通讯录`/`音视频通话`/`视频通话`/`接听`/`挂断`）是**硬编码选择器**，故意不进 `strings.xml`：它们必须和微信 UI 原样匹配，进资源反而会被翻译/改写。微信改版时按 `docs/FAILURE-MODES.md` 处理。
- 首页和其他应用统一使用 `HomeBarService` 的悬浮条。必须授予悬浮窗权限并保证服务运行，首页已没有独立的回家条和长按设置入口。首页底部按设置的悬浮条高度预留空间，返回首页时重新对齐。
- 护栏在「维护模式」10 分钟内整体失效（`GuardService` 首行 return），这是设计如此。
- 自动拨号成功率依赖微信版本与网络，验收线是 8/10。
- 本轮目标微信版本为 8.0.80，尚未真机验证。“已点击发起视频”只说明点击动作已提交，不能证明微信已拨出或对方已接通。联系人备注必须唯一，通讯录只按完全相同的名称匹配；最多翻找 40 次，联系人步骤 25 秒、全流程 40 秒超时后停止。
- 已研究 [相见](https://github.com/ssss-yao/xiangjian)（Apache-2.0，最后推送 2024-09-17）。其固定微信控件编号、下标和阻塞等待不直接移植；本项目独立实现有限返回首页、按可点击祖先操作、翻页至列表末尾的流程，无新增依赖或复制其源码。参考记录见 `docs/WECHAT-REFERENCE.md`。
- 签名一旦更换必须卸载重装，配置、照片、录音会丢。

## 9. Android 13 / MIUI 14 导航键模块

配套 `familyhome-nonav-v2.zip` 采用开机阶段的 `qemu.hw.mainkeys`，不删除系统文件。安装后第一次启动保留三键，检测到家庭桌面是默认且本版悬浮条正常后，再重启才隐藏。更换默认桌面或禁用模块后需要重启恢复，不能只靠重启 SystemUI。

用户选择保留彻底撤掉三键的方案。取消默认桌面后、尚未重启时导航键仍然隐藏是当前方案的生效边界；必须重启恢复，不能同时承诺即时恢复。APP 的顶部状态栏始终显示，与该开机开关无关。

本版悬浮窗口标题为 `FamilyHomeReturnBar`，服务诊断仅输出 `familyhome_nav_safe=true/false`，不开放配置修改或敏感数据。维护、临时隐藏、服务或悬浮窗失效时，模块不准备下一次隐藏。当前启动中失去悬浮条仍须重启恢复系统三键。模块和键盘行为都需在 Redmi Note 10 Pro / Android 13 / MIUI 14 真机验收。
