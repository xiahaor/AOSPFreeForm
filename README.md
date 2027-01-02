# FreeForm · 自由小窗（自用修改版）

本仓库基于上游 [wushidia/AOSPFreeForm](https://github.com/wushidia/AOSPFreeForm) 的 `v1.1.3`（`6c5f7e6`）维护，分支为 **`custom/v1.1.3`**，在保留上游全部功能的基础上汇集了多设备实测修复与优化（均已向[上游提交 PR #5–#14](https://github.com/wushidia/AOSPFreeForm/pulls)）。

[下载本仓库最新版本](https://github.com/xiahaor/AOSPFreeForm/releases/latest) · [查看更新日志](https://github.com/xiahaor/AOSPFreeForm/releases) · [上游仓库](https://github.com/wushidia/AOSPFreeForm)

> **签名提示**：本仓库 Release APK 使用本地自签密钥（debug keystore）构建，与上游官方发行包签名不同；从上游版本切换安装（或切回上游）时需先卸载原包。

## 本版额外修复与优化（相对上游 v1.1.3）

- **动态屏幕圆角适配**（[#9](https://github.com/wushidia/AOSPFreeForm/pull/9)）：读取物理屏幕 `RoundedCorner` 动态计算小窗、迷你窗、Flyme 样式、上划预览及全屏展开终态圆角；老机型/方屏（`displayRadius = 0`）自动回退到原有默认圆角。
- **清后台残留清理**（[#10](https://github.com/wushidia/AOSPFreeForm/pull/10)）：桥接 `TASK_REMOVED` 并监听 `onTaskRemoved` / `onTaskRemovalStarted`，一键清空后台或划掉卡片时立即移除小窗/气泡与装饰层，避免等待慢进程超时。
- **关闭防闪屏与装饰同步**（[#11](https://github.com/wushidia/AOSPFreeForm/pull/11)）：关闭小窗期间保持表面隐藏并在 `150ms` 后安全复位，消除退出瞬间的原始全屏底图闪烁；细化 `syncDecor` 同步策略，改善拖动/过渡延迟；优化贴边避让与焦点恢复。
- **迷你窗 ↔ 全屏转场稳定化**（[#14](https://github.com/wushidia/AOSPFreeForm/pull/14)）：修复退回全屏后再次从桌面启动时的 `CHANGE (mode=6)` 丢动画与上方留白；为 `requestFullscreen()` 与 `startVanishedFullscreen` 补充 `mergeAnimation` 抢占完成逻辑（快速展开后立刻上划不再卡顿 ~1s）；记录 `pendingOpenTransitions` 并在无转场 `vanish` 时立即同步复位圆角/缩放，消除超大黑圆角残留。
- **横竖屏旋转与 Quickstep 优化**（[#12](https://github.com/wushidia/AOSPFreeForm/pull/12)、[#13](https://github.com/wushidia/AOSPFreeForm/pull/13)）：优化全屏展开旋转矩阵与 `MINI` 旋转淡入；优化横屏上划小窗手势触发区、阻尼过渡与节流，预览窗对齐最高刷新率并增加透明帧重试。
- **细节与小屏适配**（[#5](https://github.com/wushidia/AOSPFreeForm/pull/5)、[#6](https://github.com/wushidia/AOSPFreeForm/pull/6)、[#7](https://github.com/wushidia/AOSPFreeForm/pull/7)、[#8](https://github.com/wushidia/AOSPFreeForm/pull/8)）：侧边栏统一使用 `TYPE_NAVIGATION_BAR_PANEL`；Flyme 竖屏缩放热区扩大为 `64×50dp` 并补底部角标弧线；贴边图标重叠改为圆角镂空并跳过拖动期 `relayout`；修复分享中转背景层裁剪与透明度。

### 已实测设备
- Redmi K90 Pro Max（Android 17，1200×2608 @ 480dpi，圆角 `174px`）
- Xiaomi Mi 6（Android 17 / PixelOS，1080×1920 @ 480dpi，方屏，60Hz）

---

## 主要功能（来自上游）

- **自由小窗**：支持多个应用同时悬浮运行。拖动窗口即可调整位置，还可以分别设置窗口大小和窗内内容的显示比例。
- **迷你小窗**：将应用缩小悬浮，单击恢复小窗，双击切换至全屏。暂时不用时，可将窗口拖至屏幕边缘收纳。
- **侧边栏**：从屏幕边缘向内滑动，快速打开常用应用。支持自定义应用排序，横屏和竖屏可分别设置侧边栏的位置。
- **手势轮盘**：从屏幕底角滑出轮盘，滑向应用图标后松手即可打开小窗。支持多层轮盘与独立振动反馈。
- **通知小窗**：下拉悬浮通知，或点击通知栏中的小窗按钮，即可在当前页面上方查看和回复消息。
- **轻量打开**：分享内容或调用其他应用登录时，可自动以小窗打开目标应用，完成操作后继续使用原来的应用。
- **多任务联动**：通过上滑手势或最近任务菜单打开小窗，也可使用快捷设置中的「迷你小窗」磁贴将当前应用缩小悬浮。
- **双主题交互**：HyperOS 与 Flyme 各有一套窗口布局、操作手势、收纳方式和过渡动画，可在设置中切换。

## 系统支持

- Android 16、Android 17
- AOSP Launcher3、Pixel Launcher
- 支持 libxposed API 102 的 LSPosed 框架
- 支持模块热重载

## 安装与启用

1. 从 [Releases](https://github.com/xiahaor/AOSPFreeForm/releases/latest) 下载并安装 APK。
2. 在 LSPosed 中启用模块，勾选系统框架、系统界面（SystemUI）和设备使用的系统桌面（Launcher3 或 Pixel Launcher）。
3. 首次启用后重启设备，打开模块确认激活状态，选择小窗主题并设置常用应用。
