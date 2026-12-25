# HyperPods-X

[简体中文](README.md) | [English](README_EN.md)

HyperPods-X 是面向小米 HyperOS 的 AirPods 系统级集成模块（Android 应用 + LSPosed 模块）。项目通过对接系统蓝牙、SystemUI 与设备互联接口并实现 Apple AACP 协议，在澎湃 OS 上提供原生开盖弹窗、超级岛实时电量、融合设备中心控制、动态头部追踪空间音频与双风格控制面板。

[下载 Releases](https://github.com/YeFeng233/HyperPods-X/releases) · [CI 构建记录](https://github.com/YeFeng233/HyperPods-X/actions/workflows/build-release.yml) · [真机联调记录](docs/TEST-REPORT.md)

## 来源说明

本仓库是 [YeFeng233/HyperPods-X](https://github.com/YeFeng233/HyperPods-X) 的第三方修改版（fork），遵循 **GNU GPL-3.0-or-later**，原始版权归 YeFeng233 及上游贡献者所有；完整上游提交历史已保留，分叉基线为上游 `638da99`。

本修改版针对 **Xiaomi 17 Ultra（HyperOS 4 / Android 17）** 做了以下改动：

- 空间音频控制迁入常驻宿主 `com.xiaomi.bluetooth`（`SpatialLink`、`SpatialHost.hubBridge`、`HubHost.standaloneControl`）：App 退出后仍可切换固定/关闭声场
- 系统蓝牙详情页“空间音频”开关与融合设备中心卡片状态同步（`NativeAirPodsSpatialAdapter`、`BluetoothSettingsSpatialAdapter`、`HubReader`）
- 修正动态头部追踪左右声像镜像（`Motion.kt` 对 yaw 取反）：左转头右耳更响、右转头左耳更响
- **头部追踪下沉到常驻宿主**（`MotionHost`、`NativeAacpHost` 订阅状态机）：姿态解码、校准矩阵应用与 RTBuddy 订阅全部在 `com.xiaomi.bluetooth` 内完成，App 进程被杀后头追持续运行；App 仅负责校准与配置，经 HELLO 握手把矩阵与意愿下发给宿主
- **断连自动恢复头追**：偏好持久化，重连/冷启动后自动恢复；宿主监听 ACL 连接并主动 `setActiveDevice` 抢占活动设备，断连到恢复约 2.7 秒（上游约 63 秒且需手动重开）
- `CodecInjector` 增加 Xiaomi 17 Pro Max / 17 Ultra build id 白名单

除上述改动外，其余代码与上游一致。

## 运行基线

- 当前源码构建的 APK 最低要求 **Android 16（API 36）**。
- **支持型号**：AirPods 5、AirPods Pro 3
- **注入架构**：libxposed API 102，基于小米蓝牙宿主状态中心（Hub）持久化架构
- **当前版本**：[1.0.0](docs/releases/v1.0.0.md)（包名 `com.hyper.podsrx`）

> **0.5.0 架构说明**：0.5.0 起将 BLE 扫描、开合盖检测与原生弹窗调度迁入小米蓝牙宿主状态中心（Hub），以提升开盖响应速度并降低后台功耗。维护 fork 分支请参考 [0.5.0 发布说明](docs/releases/v0.5.0.md) 与 [状态中心迁移记录](https://github.com/YeFeng233/HyperPods-X/blob/v0.5.1/docs/archive/HOST-HUB-MIGRATION-PLAN.md)。

---

## 核心特性

- **原生开盖弹窗与超级岛**
  - 开盖弹出 HyperOS 原生底部耳机卡片，合盖即时收回。
  - 其他应用处于前台时，通过 SystemUI 超级岛显示左右耳独立电量。
  - 状态中心（Hub）常驻系统蓝牙进程，主应用退出后仍可响应开合盖与原生弹窗。
- **系统级入口集成**
  - **系统蓝牙设置直达**：点击系统蓝牙列表中 AirPods 右侧箭头，直接跳转至 HyperPods-X 配置页。
  - **系统空间音频控制**：兼容设备的原生蓝牙详情页可切换固定声场与动态头部追踪，状态与 HyperPods-X 同步。
  - **融合设备中心卡片**：控制中心耳机大卡片支持电量查看、四档降噪模式切换与空间音频开关。
- **双风格控制面板**
  - 内置 **miuix**（HyperOS 4 风格）与 **iOS**（Glasmio 玻璃拟态）两套界面，可在「更多设置 → 外观」中切换，配置与校准数据完全互通。
- **降噪与手势定制**
  - **降噪模式**：支持关闭、通透、降噪，以及自适应降噪幅度 0–100 连续微调。
  - **手势与提示音**：支持连按速度、长按时长、柄部滑动音量、提示音音量、单耳降噪与入睡自动暂停。
  - **智能入耳检测**：摘下单耳自动暂停、戴回继续播放；仅自动恢复由本应用暂停的媒体，不干扰手动暂停状态。
- **对话感知**
  - 检测到开口说话时自动压低媒体音量，对话结束后平滑恢复，保留 HyperOS 多应用独立音轨能力。

---

## 空间音频与动态头追

在 HyperOS 4 的 arm64 蓝牙宿主中，HyperPods-X 为已绑定且支持 AAC-ELD 的 AirPods 协商 48 kHz 立体声。空间音频在编码前调用系统 Dolby Audio Effect HAL。

HyperPods-X v0.6.0 的动态头部追踪已通过真机验证。

| 模式 | 行为说明 | 校准要求 |
| --- | --- | --- |
| **关闭** | AAC-ELD 直接编码，释放姿态订阅 | 无 |
| **固定** | 对双声道 PCM 执行固定 Dolby 双耳渲染 | 无 |
| **头部追踪** | 将校准后的实时耳机姿态提交给 Dolby 渲染器 | 需先完成三轴校准 |

首次使用头部追踪时，请在「头部追踪与校准」中按引导完成三轴校准（右转、抬头、侧倾）。日常使用若设备或身体方位改变，点击「正视手机并回中」即可重新归中。

**声场对准手机**：开启后，声场中心钉在手机所在的方向。手机只当作空间中的一个点，自身转动或倾斜不影响声场；转头（左右、抬头低头均透传）时声源保持原位。

| 触发 | 行为 |
| --- | --- |
| 开启开关 | 以此刻头部朝向作为手机方向，立即生效 |
| 「回中」 | 以此刻头部朝向重新钉住，立即生效 |
| 挪动手机后，转头看它一眼并停稳 | 平滑重钉：旧偏移按 Apple 专利 US20220103965A1 的 bleed-to-zero 逐渐归零（≤10° 按 10°/s，≥60° 按 60°/s，中间线性） |
| 挪动手机后，头没有转开 | 不重钉（没有"看向手机"的证据） |

耳内陀螺仪没有磁力计，也没有测距无线电，无法直接测出手机的新方位；业界（Apple、Samsung）同样采用"检测到放置 → 重新定中心"。这里在放置检测之上再要求**头部先转过 ≥10° 再静止**，避免把"头碰巧停在某个方向"误当成"正在看手机"。

当前 Dolby 渲染器接收蓝牙链路的双声道 PCM。兼容性与真机验证范围见 [空间音频说明](docs/SPATIAL-AUDIO-TEST.md)。

---

## 安装与配置

1. **配对与安装**：在系统蓝牙中完成耳机配对，从 [Releases](https://github.com/YeFeng233/HyperPods-X/releases) 下载并安装最新 APK。
2. **启用模块作用域**：在支持 libxposed API 102 的 LSPosed 中激活 HyperPods-X，并勾选以下作用域：
   - **系统设置** (`com.android.settings`)
   - **系统界面** (`com.android.systemui`)
   - **蓝牙** (`com.android.bluetooth`)，负责 AAC-ELD 和 Dolby 空间音频
   - **小米蓝牙** (`com.xiaomi.bluetooth`)
   - **设备互联** (`com.milink.service`)
   - **手机管家** (`com.miui.securitycenter`)
   - **音质音效** (`com.miui.misound`)
   > 首次启用蓝牙作用域或升级音频代码后，请关闭并重新打开系统蓝牙。其他作用域可在「更多设置」中点击「重启作用域」。
3. **授予权限**：打开 HyperPods-X，授予「附近设备」与「通知」权限，并允许后台运行，以维持 AACP 控制通道、入耳检测与空间音频服务。
4. **连接使用**：点击「连接耳机」即可开始使用；后续可从 App 首页或系统蓝牙列表直接进入设置。

如遇连接或开盖异常，可在任意界面的「更多设置 → 导出日志」生成排查日志包（ZIP），详见 [日志说明](docs/LOGS.md)。

---

## 已知限制

- **验证基线**：当前仅在 Xiaomi 17 Pro Max（HyperOS 4 / Android 17 / API 37）与 AirPods 5、AirPods Pro 3 上完成完整验证。
- **超级岛交互**：目前仅展示电量状态，点击暂不触发页面跳转。
- **Apple 生态功能**：不支持 Apple 查找网络（Find My）、固件升级及导入 Apple 个人空间音频轮廓。
- **空间音频细节**：头部追踪的长周期漂移补偿仍在持续优化中。

## 卸载

模块全部为内存级注入：不修改 `/system`、不刷分区、不装 Magisk 模块。卸载三步即可完全回到原生状态：

1. **关闭模块**：LSPosed 管理器 → 模块 → HyperPods-X → 关闭启用开关。
2. **卸载应用**：系统设置 → 应用 → HyperPods-X → 卸载（或 `adb uninstall com.hyper.podsrx`）。
3. **重启作用域进程**，让系统进程卸掉已注入的代码：最省事是重启手机；或关闭再打开蓝牙（覆盖 `com.android.bluetooth` 与 `com.xiaomi.bluetooth`），再在 LSPosed「重启作用域」里重启系统界面 / 设备互联 / 手机管家。

> 只做第 2 步不重启进程时，弹窗与头追会在下次进程重启前继续生效——这是 LSPosed 的注入机制，不是残留。

卸载后各组件的状态：

| 组件 | 卸载后 | 残留 |
|---|---|---|
| 全部 hook（弹窗 / 头追 / 空间音频 / 卡片） | 进程重启后消失 | 无 |
| AAC-ELD 编码器与 Dolby 渲染桥 | 随进程死亡消失（内存加载，不落盘） | 无 |
| 校准数据与配置 | 随 APK 卸载清除 | 无 |
| 系统原生空间音频开关 | 模块运行期间会把该开关迁移到模块内管理；卸载后在系统蓝牙详情页重新打开即可 | 一条迁移标记，无功能影响 |

---

## 从源码构建

### 环境要求

- Git、Python 3.11+、JDK 21
- Android SDK Platform 37.0、37.1 和 37.2、Build Tools 37.0.0
- NDK 27.1.12297006、CMake 3.22.1（Glasmio 原生渲染所需）

miuix 快照来自 GitHub Packages。在用户级 `~/.gradle/gradle.properties` 设置 `gpr.user` 和具有 `read:packages` 权限的个人访问令牌（classic）`gpr.key`。

### 构建步骤

1. 在 `local.properties` 中配置 `sdk.dir`。
2. 构建默认使用同级 `../Glasmio` 工作区。首次运行以下命令会在该目录缺失时克隆 Glasmio 默认分支，并准备 SF Pro 字体：
   ```bash
   python scripts/prepare-ui.py --fonts
   ```
3. 执行单测、静态检查与打包：
   ```bash
   ./gradlew :app:testDebugUnitTest :core:protocol:test :core:wire:testDebugUnitTest :app:lintDebug :app:assembleDeviceTest
   ```
   > Windows 环境请使用 `gradlew.bat`。生成的 APK 位于 `app/build/outputs/apk/deviceTest/`。

构建细节与字体回退方案见 [双界面构建说明](docs/UI-STYLES.md)，发布流水线与签名配置见 [发布说明](docs/RELEASING.md)。

---

## 项目架构

```text
HyperPods-X/
├── core/
│   ├── protocol/    # 纯 Kotlin 实现的协议编解码、广播解密、姿态解算与状态机（无 Android 依赖）
│   └── wire/        # App 与系统宿主之间的 Binder IPC 契约与 Parcelable 定义
├── hook/            # 各系统宿主（设置、小米蓝牙、设备互联等）的轻量注入胶水层
├── app/             # 应用主工程：双风格 UI、AACP 会话、入耳检测与空间音频管理
└── docs/            # 架构设计、测试记录与技术规范
```

- **隐私与本地存储**：应用不申请互联网权限；所有耳机身份材料与广播解密密钥均在本地通过 Android Keystore 加密存储。头部追踪的校准矩阵（仅三轴方向，不含任何个人数据）会同步一份到常驻蓝牙宿主的私有偏好，供 App 不在时维持头追。

---

## 致谢与开源许可

- 协议逆向与耳机控制参考了 [LibrePods](https://github.com/librepods-org/librepods)，HyperOS 适配思路参考了 [HyperPods](https://github.com/Mo-SeTian/HyperPods)；
- 界面组件基于 [Miuix](https://github.com/compose-miuix-ui/miuix) 与 [Glasmio](https://github.com/NEORUAA/Glasmio)；
- AAC-ELD 软件编码、A2DP 封包与 Dolby Audio Effect HAL 空间音频渲染移植自 [CodecInjector](https://github.com/wxxsfxyzm/CodecInjector)；
- 注入框架基于 [libxposed](https://github.com/libxposed)；
- 姿态服务发现与运动数据解析参考了公开的 RTBuddy 及相关研究，完整清单见 [第三方开源声明](THIRD_PARTY.md)。

项目源码采用 **GPL-3.0-or-later** 许可协议，详见 [LICENSE](LICENSE)。耳机外观素材版权归属见 [素材说明](docs/ARTWORK-SOURCES.md)。HyperPods-X 为独立开源项目，与 Apple Inc. 及小米集团无隶属关系。
