# QQ 轻旅（qqtabi）

面向 **QQ（QQNT 架构）** 的 LSPosed / Xposed 省流辅助模块，定位为 **「旅行模式 / 省流模式」**，适合出差、高铁、飞机弱网或流量受限场景。

- 包名：`io.github.luorily.qqtabi`
- 双风味构建：`legacy`（Xposed API 82，Android 6.0+）与 `modern`（libxposed API 101，Android 8.0+）
- UI 风格：与姊妹模块 `qqkuchiguse` 一致的仿 QQ 原生 QUI 设计，入口位于 QQ「设置 → 功能 → 通用 / 口癖设置」正下方

## 核心功能
1. **旅行模式（总开关）**：一键启用省流策略，并在设置页实时展示本次压缩省流量与拦截次数。
2. **低清压缩发送图片**：
   - 在 QQ 选图/预览栏「原图」旁注入风格一致的 **`○ 低清`** 按钮，与「原图」双向互斥；
   - **长按「低清」**可弹出快捷调参弹窗，临时切换 KB 上限或预设档位；
   - 自动矫正 EXIF 拍摄旋转、跳过 GIF / 动图 WebP / APNG 及表情包，同步改写 `PicElement` 元数据（路径、宽高、大小、MD5、扩展名）并支持延迟回收临时缓存。
3. **群聊图片按需下载 + 真机探针**：
   - 拦截 QQNT 富媒体自动拉取，放行用户手动触发、点击票据、白名单群与表情包；
   - 内置**富媒体下载探针**，可在手机端设置页直接查看/复制抓到的字段日志，便于适配不同 QQNT 版本。

## 构建命令
```bash
./gradlew :app:testLegacyDebugUnitTest :app:testModernDebugUnitTest :app:assembleLegacyRelease :app:assembleModernRelease
```

## 开源协议与致谢
- 本项目基于 [Mozilla Public License 2.0 (MPL-2.0)](LICENSE) 开源。
- 宿主设置注入（QUI 风格）、`ActProxy` 与双风味构建基础设施参考并适配自姊妹项目 `qqkuchiguse`（MPL-2.0）。

