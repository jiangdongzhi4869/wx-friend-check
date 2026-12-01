# wx-friend-check

微信单向好友（僵尸粉）检测 —— 基于无障碍服务 + 假转账法。

不 root、不连网、不真实转账、不打扰对方。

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
| 弹到输入支付密码页 | 正常好友 |

正常好友走到输入密码页时**立刻按返回退出，绝不输入密码**。

## 安全边界

- 不输入、不索取支付密码；检测到密码页就 `BACK` 退出。
- 不发送任何消息，调用方（对方）完全无感。
- 不联网。全部数据存本机 `filesDir`，导出由用户手动分享。
- 不使用任何微信私有协议、不注入进程、不需要 root / Xposed / LSPosed。

## 已知限制

- 微信每次发版都可能改 resource-id 与页面结构，本项目**靠页面文案做特征识别**，
  尽量降低改版冲击；但大改版仍需适配。适配点集中在 `WxCore.kt` 的
  `WxTexts` / `NodeIds` 和 `WxFlow.kt` 的页面判断函数。
- 单个好友约 5~15 秒，几千好友要跑很久，建议插电、别锁屏。
- 通讯录遍历用"逐屏滚动 + 昵称去重"，好友极多时需要多轮滚动。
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

需要 JDK 17+（实测 JDK 25）与 Android SDK platform 37。

```bat
set JAVA_HOME=E:\AndroidBuild\jdk-25
set ANDROID_HOME=E:\AndroidBuild\android-sdk
gradle assembleDebug
```

Windows 下可直接运行项目根目录的 `build.bat`（自动设置 JDK/SDK 并把 APK 拷贝到桌面）。
仓库已附带 Gradle Wrapper，其他平台可先用 `./gradlew assembleDebug`（首次会自行下载 Gradle 9.9.3）。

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
2. 回到 App，设置**试跑条数**（建议先填 20）。
3. 点"开始检测"，期间别动手机。
4. 跑完导出 CSV 看结果。

支持断点续跑：中途停了重开，会跳过已检测过的好友。

## 结构

| 文件 | 作用 |
|---|---|
| `WxCore.kt` | 状态枚举、微信文案/节点 ID 常量、节点操作（含手势点击） |
| `CheckService.kt` | 无障碍服务主体 |
| `WxFlow.kt` | 页面导航 + 假转账判定 |
| `Scanner.kt` | 批量遍历、去重、断点续跑、逐条落盘 |
| `Store.kt` | 结果存储 + CSV / 异常名单导出 |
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