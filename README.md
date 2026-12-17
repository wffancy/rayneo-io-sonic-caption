# RayNeo iO Sonic Caption

面向 **雷鸟 iO（RayNeo iO）** 智能眼镜的轻量级 `rapp` 应用与 Android 按需伴侣桥接：通过眼镜旋钮或语音控制手机第三方音乐/播客 App（QQ 音乐 / 网易云 / Spotify / 小宇宙等），在超宽 AR 视场上实时展示同步双行歌词、曲目元信息与专辑封面。

## 当前已实现功能

- **超宽屏电影字幕布局（`540 × 220`）**：
  - 上方通栏双行大歌词区：当前句高亮 + 下一句预告，无歌词时平滑回退显示曲目信息；
  - 下方通栏迷你底条：左侧迷你专辑封面 + 歌名/歌手，右侧 5 个纯图标旋钮按钮（上一首 / 播放暂停 / 下一首 / 语音控制 / 一键配对重连）。
- **Android 按需伴侣桥接（`android-bridge/`）**：
  - 基于 `NotificationListenerService` + `MediaSessionManager` 实时读取任意第三方播放器的歌名、歌手、播放状态与专辑封面（压缩为 `128×128` JPEG Base64 通过 WSS 推送）；
  - **按需唤醒 + 60 秒空闲自动休眠**：仅在开始播放音频或手动配对时唤醒 WSS 服务，停止播放且断开眼镜 60 秒后自动停止服务并清除通知栏，不常驻耗电；
  - **双源实时同步歌词引擎**：优先监听播放器状态栏实时歌词通知，同时自动对接 LRCLIB 拉取带毫秒时间戳的 LRC 歌词并按 `PlaybackState` 精准跟进（切句仅推 ~80B 轻量消息）。
- **剪贴板一键配对**：在手机 `Sonic Bridge` 点「复制配对码」后，眼镜端选中连接图标按下确认即可自动保存 WSS 地址与 TLS 证书指纹。
- **语音指令控制**：接入官方 `speechRecognition`，支持中英文播控口令（播放 / 暂停 / 下一首 / 上一首）。

## 开发环境要求

- **眼镜端（`rapp`）**：
  - Node.js `>= 24.11`（项目内置 `.nvmrc`，推荐使用 `nvm use`）
  - `@rayneo/rapp-pack`（`1.0.0`）
  - Android 10+ 手机安装 **雷鸟 AI 眼镜 App** 并开启 **DevTool**
  - 雷鸟 iO 眼镜（固件 `>= 1.0.7.11`）或官方 **RayNeo iO PC 模拟器**
- **手机伴侣端（`android-bridge/`，可选自编译）**：
  - JDK 17、Android SDK（API 34）、Gradle 8.6+

更多官方开发指南请参考 [RayNeo Park 开放平台](https://open.rayneo.com/portal/guide/index.html)。

## 快速开始

### 1. 构建与调试眼镜端 `rapp`

```bash
nvm use
npm install
npm run check
npm run build

# 启动局域网热重载（如已手动打开模拟器，建议加 --no-simulator）
npm run dev -- --no-simulator
```

### 2. 编译安装手机端 `Sonic Bridge` 伴侣 APK

```bash
cd android-bridge
# 需确保存在指向本机 Android SDK 的 local.properties（已加入 .gitignore）
./gradlew assembleDebug   # 或使用本机 gradle 8.6: gradle assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

安装后在手机打开 **Sonic Bridge**：
1. 点击「开启通知使用权」并勾选 **Sonic Bridge**；
2. 播放任意音乐/播客 App 后，点击「复制局域网配对码」；
3. 切回雷鸟应用，在眼镜底栏选中最右侧连接图标按确认，并允许剪贴板与 WSS 证书信任即可实时同步。

### 3. 无手机桥接时的本地 Mock 联调

```bash
# 启动本地 WSS Mock 服务（端口 8765，自动检测网卡 IP，含 4 首演示曲目与封面）
npm run mock:bridge
```

## 媒体桥接协议（WSS 实时双向推送）

本应用通过 `WebSocketClient` + 自签名 TLS 证书 SHA-256 指纹授权直连 `wss://<host>:8765/media`：

- **眼镜 → 桥接端**：
  - `{"type": "action", "action": "play" | "pause" | "toggle" | "next" | "previous"}`
  - `{"type": "status"}`
- **桥接端 → 眼镜**：
  - 完整状态：`{"type": "status", "title": "歌名", "artist": "歌手", "playing": true, "lyric": "当前句", "nextLyric": "下一句", "coverBase64"?: "..."}`
  - 轻量歌词帧：`{"type": "lyric", "lyric": "当前句", "nextLyric": "下一句"}`

## 项目结构

```text
.
├── manifest.json                 # rapp 应用元信息、权限与 networkHosts 白名单
├── package.json                  # 依赖与构建/联调脚本
├── tsconfig.json                 # TypeScript 编译配置
├── res/
│   ├── icons/                    # 极简 AR 矢量 SVG 图标与默认封面
│   └── strings/                  # 多语言文案
├── scripts/
│   └── mock-media-bridge.mjs     # 本地 WSS 媒体桥接 Mock 服务
├── src/
│   ├── main.ts                   # 眼镜应用入口
│   ├── AudioControlScene.ts      # 超宽屏双行歌词 + 底部迷你控音条场景
│   ├── mediaBridge.ts            # WSS 媒体桥接客户端与配对码解析
│   ├── voiceCommand.ts           # 语音识别控制器与中英文指令解析
│   └── types.ts                  # 公共类型定义
└── android-bridge/               # Android 原生按需伴侣桥接工程（MediaSession + LRC + WSS）
```

## License

本项目采用 [MIT License](./LICENSE) 开源。
