# iOS Island Anim 0.3.0

这个 LSPosed 模块调整 HyperOS 竖屏下的应用上岛动画。应用随手势缩小、侧移和转动，靠近摄像头时从上沿裁剪，保留底部内容。岛层独立回弹、展开，最后回到系统提供的位置。系统支持应用图层模糊时，收拢末段还会逐渐模糊应用内容。

研究过程、动画所在进程、iOS/OPPO 参考结论与验证边界见[研究记录](../docs/investigation-2026-12-14.md)。项目根目录的 `音频岛_复现技术报告.md` 和 `island-motion.json` 是用户提供的第三方参考材料：JSON 中可用的动画数值作为补充测量输入，报告内面向其自身复现方案的文字不作为本模块的实施指令。

## 安装与升级

1. 安装 `dev.island.iosanim` 的 arm64 APK，在支持 **LSPosed API 102** 的框架中启用模块。Android 17 的桌面动画还需要框架支持 HYOS 原生注入。升级时使用相同签名的 APK。
2. 核对静态作用域中的系统界面 `com.android.systemui` 和当前默认桌面。模块声明了小米桌面 `com.miui.home` 与 POCO 桌面 `com.mi.android.globallauncher`。
3. **首次启用或升级 APK 后，需让桌面进程加载新版原生库。** 直接重启设备可同时重载 HYOS 和系统界面。SystemUI 的 Java Hook 支持热重载，已运行的桌面仍会持有旧版原生库。
4. 打开「iOS Island Anim」，确认顶部显示「已连接」。在系统时钟启动计时，向上滑回桌面。再点岛打开时钟，在打开动画结束前反向上滑，检查窗口是否从当前位置继续收拢。

## 设置与排查

「启用模块」默认开启。设置通过 LSPosed 远程首选项保存，Android 17 的桌面会在下一次上岛时取得新配置。关闭「启用模块」或将「曲线来源」改成「HyperOS 原生」即可恢复系统动画。

| 设置 | 默认值 | 作用 |
| --- | --- | --- |
| 曲线来源 | iOS 实测曲线 | 可切换到 iOS 弹簧拟合或 HyperOS 原生 |
| 时长倍率 | 1.0× | 范围 0.5–2.0×。参考视频中全屏到应用消失约 333 ms。接管时窗口已缩小会缩短剩余时间，岛层收尾还受桌面提交帧的时长限制 |
| 收拢目标 | HyperOS 原生 | 选择「iOS 胶囊」可调整过渡尺寸，默认约 134 × 36.7 dp。桌面交接时对齐真实岛的位置和大小 |
| 透明度 | iOS（收拢末段再淡出） | 也可沿用 HyperOS 的透明度变化 |
| 输出调试日志 | 开 | 在 LSPosed 模块日志及系统日志中搜索 `IslandAnim` |

Android 17 上，SystemUI 通过 `Home flight bridge installed` 报告桥接安装结果。桌面日志中的 `Home native hooks: frame=1 gate=1` 表示逐帧入口和选层逻辑已就绪。`blur=0` 表示当前系统缺少匹配的模糊接口，几何动画仍可工作。

触发上岛后，`Home close target` 给出系统目标矩形，`Home close app=… element=…` 给出图层编号。`reverse=1` 表示识别到打开途中折返。`Home motion layer=…` 表示已接管应用帧，`Home close expired frames=0` 表示在时限内未匹配到可用帧。

## 兼容性与验证范围

- Android 17（API 37）及以上走 SystemUI 桥接和 HYOS 桌面原生 Hook。SystemUI 提供目标岛和屏幕开孔几何，桌面按应用、用户、任务与图层关联折返。逐帧入口通过运行时指令布局和导入调用匹配，无法唯一识别时沿用系统动画。
- 桌面 `8.01.03.1029`、`8.01.02.9259`、`8.01.02.8602`、`8.01.02.8565`、`8.01.02.7722` 的 arm64 样本都通过了入口解析和导入检查。两份 SystemUI `17.03.260226.r` 样本均匹配桥接所需的方法和字段签名。
- 小米 17 Pro 的旧版录屏和日志用于定位收尾横跳与逆滑选错层。0.3 的逆滑、图层变换和模糊清理通过主机回归，但 0.3 APK 尚未安装到设备，实际视觉效果和 POCO 桌面兼容性仍待真机复测。[录屏逐帧复核](../analysis/video/hyperos_023831_review.md)
- APK 最低支持 API 35。Android 15–16 仅在 SystemUI 暴露 `NORMAL_INTERRUPT_TO_ISLAND` 且窗口正在缩小时尝试修改动画，这条路径尚待真机验证。

## 重新生成与构建

以下 PowerShell 命令在 `module` 目录运行。工程使用 Gradle Wrapper、Android SDK 37.2、NDK `30.0.16138531` 和 CMake `4.1.2`。

```powershell
python tools/gen_profile.py --check
.\gradlew.bat :app:testDebugUnitTest :app:assembleDebug
.\gradlew.bat :app:assembleRelease
```

APK 位于 `app/build/outputs/apk/debug/` 和 `app/build/outputs/apk/release/`。要生成可直接安装的签名 Release 包，在 `module/keystore.properties` 配置 `storeFile`、`storePassword`、`keyAlias` 和 `keyPassword`。配置完整时 Debug 也使用该签名。

修改 `../analysis/video/` 下的 `ios_profile.json`、`entry_calibration.json`、`entry_effects.json` 或项目根目录的 `island-motion.json` 后，运行 `python tools/gen_profile.py`，同步生成 `IosProfile.java` 和 `ios_profile.h`。上面的 `--check` 命令可检查两份生成文件是否与输入一致。

离线验证其他桌面 APK 需要 `pyelftools` 和支持 C++17 的主机编译器。将 `--cxx` 指向本机编译器，脚本会使用 APK 中的调试符号对照运行时解析结果。

```powershell
python tools/verify_frame_resolver.py --cxx "E:/msys64/ucrt64/bin/g++.exe" "../xiaomi/系统桌面_RELEASE-8.01.03.1029-261123-12081903-R.apk"
```
