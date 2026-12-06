# wx-friend-check

微信单向好友（僵尸粉）检测 —— 基于无障碍服务 + 假转账法。

不 root、不连网、不真实转账、不打扰对方。

## 更新节奏

本项目**每年 12 月集中更新一次，其余时间不更新**。微信大改版导致不可用时，
也统一等到 12 月适配。

## ⚠️ 风险提示（务必先读）

本工具通过无障碍服务**模拟点击操作微信**。任何自动化操作微信的行为都可能触发微信风控，
包括但不限于：

- 账号收到微信警告，被限制部分功能（转账、加好友、登录验证等）
- 严重时账号被短期或永久封禁

作者在真机测试中已实际收到过微信的账号警告。使用本项目即表示你理解并自担全部风险：

- 控制频率：不要长时间连续跑，批量操作间隔建议 ≥ 1 秒，检测完不要反复重跑
- 不要用于营销、养号、批量加好友等违规场景
- 主号 / 工作号等重要账号建议不要使用，尽量用小号测试
- 一旦收到微信警告，**立即停止使用**，等风控解除后再考虑

本项目仅供个人学习、研究安卓无障碍技术使用。

## 由来

原来用得顺手的「李跳跳·真实好友」自 2023 年 8 月停更，5.0 内测版支持的最低微信版本
早已被微信判定"版本过低无法登录"，在现行微信上点不动。WechatRealFriends / WeFriends
两个开源项目也分别在 2025 年失效、封存，且都要求把微信登录态交给第三方引擎。

这个项目自己写一份，原理沿用最安全的**假转账法**：不进协议、不改微信、不起登录态，
只用无障碍服务模拟人手点转账页，看微信自己弹什么。

## 原理

微信转账前会对好友关系做一次校验。进入转账页后：

1. **昵称后面带星号真名**（如 `转账给 张三(*三)`）→ 正常好友，直接跳过，连金额都不用输。
2. 昵称后面没有真名，就输入 `0.01` 点转账，看微信弹什么：

| 微信提示 | 判定 |
|---|---|
| `你不是收款方好友，对方添加你为好友后才能发起转账` | 已被删除 |
| `请确认你和他（她）的好友关系是否正常` | 已被拉黑 |
| `对方微信号已被限制登录，为保障你的资金安全，暂时无法完成交易` | 对方账号异常 |
| 弹出转账确认面板（`使用密码` / `付款方式`）或输入支付密码页 | 正常好友 |

正常好友走到确认面板 / 密码页时**立刻按返回退出，绝不输入密码、不点支付**。

## 安全边界

- 不输入、不索取支付密码；检测到转账确认面板 / 密码页就 `BACK` 退出。
- 不发送任何消息，调用方（对方）完全无感。
- 不联网。全部数据只存本机 `filesDir`，App 不提供导出功能。
- 不使用任何微信私有协议、不注入进程、不需要 root / Xposed / LSPosed。
- 检测时在屏幕右侧显示窄悬浮条（暂停 / 继续 / 停止），使用无障碍悬浮层，
  不需要额外的「悬浮窗」权限；扫码/转账等页面上也能随时中止。
- 扫描期间持有屏幕常亮锁（结束/停止/异常都会释放），避免自动锁屏中断检测。
- 运行日志是本机明文，包含好友昵称和微信号；分享日志前请自行确认内容。

## 已知限制

- 微信每次发版都可能改 resource-id 与页面结构，本项目**靠页面文案做特征识别**，
  尽量降低改版冲击；但大改版仍需适配。适配点集中在 `WxCore.kt` 的
  `WxTexts` / `NodeIds` 和 `WxFlow.kt` 的页面判断函数。
- 单个好友约 5~15 秒（无真名回显、需要走到转账确认面板的会慢一些），
  几千好友要跑很久，建议插电、别锁屏。
- 通讯录遍历用"逐屏滚动 + 昵称去重"，好友极多时需要多轮滚动。
- 同名好友同屏出现时可以分别检测；两个同名正好卡在两屏边界时可能漏掉第二个
  （不会重复记录，也不会点到别人）。
- 检测结果是模拟推断，**仅供参考**，批量删好友前请自己再确认一遍。

## 测试环境

以下组合为 2026-12-01 实机实测通过的版本：

| 项目 | 版本 |
|---|---|
| 构建系统 | Windows 11 Pro（10.0.26300） |
| JDK | Temurin 25.0.5.1 LTS |
| Gradle | 9.9.3 |
| Android Gradle Plugin | 9.5.3（内置 Kotlin） |
| Kotlin (KGP) | 2.4.21 |
| compileSdk / targetSdk | 37（Android 17） |
| minSdk | 36（Android 16） |
| SDK Platform | `platforms;android-37.0` |
| Build-Tools | 37.0.0 |
| platform-tools | 37.0.3（adb 1.0.41） |
| 测试机 | Redmi K80 |
| 系统 | Android 17 / HyperOS 4.0（V816） |
| 微信 | 8.0.80 |

## 构建

请先准备本机环境：

| 依赖 | 要求 |
|---|---|
| JDK | 17+（实测 JDK 25） |
| Android SDK | Platform 37（compileSdk / targetSdk 37） |
| Build-Tools | 37.0.0 |
| Gradle | 无需单独安装，仓库自带 Gradle Wrapper（首次会下载 9.9.3） |
| Android Studio | 可选；用它打开项目会自动生成 `local.properties` |

### 安装依赖（命令行示例）

**JDK 25**（17+ 即可）：

- Windows：`winget install EclipseAdoptium.Temurin.25.JDK`
- macOS：`brew install --cask temurin@25`
- Linux：用发行版包管理器装 OpenJDK 17+，或 SDKMAN：`sdk install java 25-tem`

**Android SDK**（用 commandline-tools 里的 `sdkmanager`）：

```bash
sdkmanager --licenses
sdkmanager "platform-tools" "platforms;android-37.0" "build-tools;37.0.0"
```

没有 `sdkmanager` 就装 Android Studio（自带 SDK Manager），或在它的 SDK Manager 里勾选
Android 37 / Build-Tools 37.0.0。

设置环境变量（`JAVA_HOME`、`ANDROID_HOME` 指向上面装的 JDK 和 SDK 目录）：

- Windows：`setx JAVA_HOME "<JDK 路径>"`、`setx ANDROID_HOME "<SDK 路径>"`
- macOS / Linux：`export JAVA_HOME=...`、`export ANDROID_HOME=...`

Gradle 不用单独装，`gradlew` 会自动下载 9.9.3。

然后任选一种：

- **Android Studio**：打开项目，同步完成后 Build APK；
- **命令行**：把 `JAVA_HOME` / `ANDROID_HOME` 指向本机 JDK 与 Android SDK，运行
  `gradlew.bat assembleDebug`（macOS / Linux 用 `./gradlew assembleDebug`）。

仓库不包含 `local.properties`，SDK 路径由使用者本机提供。

产物：`app/build/outputs/apk/debug/app-debug.apk`

> 注 1：AGP 9 起 Kotlin 为内置支持，`app/build.gradle.kts` 不再应用
> `org.jetbrains.kotlin.android` 插件；如需指定 KGP 版本，在根
> `build.gradle.kts` 的 `buildscript` classpath 中声明。
>
> 注 2：minSdk ≥ 28 时 AGP 默认不压缩 APK 内的 dex，APK 体积约 9.6MB 属正常
> （设备上的安装体积更小、启动更快）。
>
> 注 3：本项目放在中文路径下，`gradle.properties` 里已加
> `android.overridePathCheck=true`，否则 AGP 会拒绝非 ASCII 路径。

## 使用

1. 安装 APK → 打开 → 点"去开启无障碍权限" → 找到「微信单向好友检测」打开。
2. 回到 App，展开「高级设置」，设置**试跑条数**（建议先填 20）和单步间隔。
3. 点"开始检测"。微信切到前台后，屏幕右侧会出现一条窄悬浮条，
   可以直接点「暂停 / 继续 / 停止」，不用切回 App。
   扫描期间会持有屏幕常亮锁，不会被自动锁屏打断（比较耗电，建议插电）。
4. 跑完点「查看结果」，按「已删除 / 正常 / 已拉黑 / 账号异常 / 无法判定」筛选。
5. 「打标签」可以给已删除 / 已拉黑的好友自动打上 `@被删除` / `@被拉黑` 标签。
   结果只保存在本机 App 内，不提供导出。

支持断点续跑：中途停了重开，会跳过已检测过的好友，失败/无法判定的会自动重查。
运行中最多每 30 秒落盘一次，正常停止/结束会兜底保存；强杀或断电可能丢失
最近约 30 秒的结果。

## 结构

| 文件 | 作用 |
|---|---|
| `WxCore.kt` | 状态枚举、微信文案/节点 ID 常量、节点操作（含手势点击） |
| `CheckService.kt` | 无障碍服务主体 |
| `WxFlow.kt` | 页面导航 + 假转账判定 |
| `Scanner.kt` | 批量遍历、去重、断点续跑、逐条落盘 |
| `Store.kt` | 结果存储 + 本地 JSON 落盘 |
| `Tagger.kt` | 给异常好友自动打标签 |
| `MainActivity.kt` | 界面 |

## 为什么必须用手势点击

微信对「转账」按钮禁用了 `AccessibilityNodeInfo.ACTION_CLICK`（涉及资金，做了防护），
`performAction(ACTION_CLICK)` 调用返回成功但页面不跳转。必须用
`dispatchGesture` 派发真实触摸事件。见 `WxCore.kt` 的 `NodeOps.gestureClick()`。

## 许可

[PolyForm Noncommercial 1.0.0](LICENSE)

- 允许个人学习、研究、业余项目等**非商业用途**使用、修改和分发
- **禁止任何商业用途**；商业使用需另行获得作者授权
- 分发时需附带许可文本和 `Required Notice` 版权声明

本工具仅供清理自己的好友列表使用，请自行评估账号风险。