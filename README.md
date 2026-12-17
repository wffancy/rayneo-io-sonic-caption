# RayNeo iO Sonic Caption

面向 **雷鸟 iO（RayNeo iO）** 智能眼镜的轻量级 `rapp` 应用：通过眼镜旋钮控制手机端音频播放（开始 / 暂停 / 上一首 / 下一首），并在眼镜屏幕上实时显示音频识别文本（字幕）。

## 目标功能

- **旋钮控音**：通过眼镜旋钮/按键快速控制音频播放状态（播放、暂停、切下一首、切上一首）。
- **实时字幕**：在眼镜双目视场中实时展示音频语音识别文本内容。

## 开发环境要求

- **Node.js**：`>= 24.11`（项目内置 `.nvmrc`，推荐使用 `nvm use`）
- **CLI 工具**：`@rayneo/rapp-pack`（`1.0.0`）
- **手机端**：Android 10+，安装 **雷鸟 AI 眼镜 App** 并开启 **开发者模式（DevTool）**
- **显示端**：雷鸟 iO 眼镜（固件 `>= 1.0.7.11`）或官方 **RayNeo iO PC 模拟器**（macOS Apple Silicon / Windows x64）

更多官方开发指南请参考 [RayNeo Park 开放平台](https://open.rayneo.com/portal/guide/index.html)。

## 快速开始

```bash
# 1. 切换 Node 版本（如使用 nvm）
nvm use

# 2. 安装项目依赖
npm install

# 3. 类型与资源检查
npm run check

# 4. 构建开发签名包（输出至 build/）
npm run build
```

## 真机 / 模拟器热重载联调

确保 PC 与手机处于同一局域网，且手机已在 **雷鸟 AI 眼镜 App → DevTool → 眼镜或模拟器管理** 中连接目标显示设备：

```bash
# 如果已单独启动官方模拟器，建议加 --no-simulator 避免重复拉起
npm run dev -- --no-simulator
```

随后在手机 **DevTool → 工程热更新** 中扫描终端/配对页面的二维码（或粘贴配对文本）即可开启保存自动热更新。

## 媒体桥接协议（WSS 实时双向推送）

由于雷鸟 iO `rapp` SDK 生产 Host 仅放行 `https:443`，而 `WebSocketClient` 支持通过 **自签名 TLS 证书 SHA-256 指纹** 授权直连局域网 / 本机 `wss://` 端点，本应用采用 WSS 长连接与手机/PC 媒体桥接端双向同步状态与专辑封面：

- **眼镜 → 桥接端（控制指令）**：
  - `{"type": "action", "action": "play" | "pause" | "toggle" | "next" | "previous"}`
  - `{"type": "status"}`
- **桥接端 → 眼镜（实时推送）**：
  - `{"type": "status", "title": "歌名", "artist": "歌手", "playing": true, "coverBase64"?: "...", "coverSvg"?: "...", "caption"?: "..."}`

### 本地 WSS Mock 桥接快速联调

```bash
# 启动带自签名证书与 4 首演示曲目/封面的本地 WSS Mock 服务（端口 8765）
npm run mock:bridge
```

## 项目结构

```text
.
├── manifest.json             # rapp 应用元信息、权限与 networkHosts 白名单
├── package.json              # 依赖与构建/联调脚本
├── tsconfig.json             # TypeScript 编译配置
├── res/
│   ├── icons/                # 极简 AR 矢量 SVG 图标（控音、语音、歌名/歌手、默认封面）
│   └── strings/              # 多语言文案
├── scripts/
│   └── mock-media-bridge.mjs # 本地 WSS 媒体桥接 Mock 服务（含演示封面）
└── src/
    ├── main.ts               # 应用入口（运行眼镜端 AudioControlScene）
    ├── AudioControlScene.ts  # 眼镜端纯图标控音 + 曲目/封面卡片 + 语音控制界面
    ├── mediaBridge.ts        # WSS 媒体桥接客户端（支持证书指纹授权与实时推送）
    ├── voiceCommand.ts       # 语音识别控制器与中英文指令解析
    └── types.ts              # 公共类型定义
```

## License

本项目采用 [MIT License](./LICENSE) 开源。
