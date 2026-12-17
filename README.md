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

## 项目结构

```text
.
├── manifest.json         # rapp 应用元信息（包名、版本、图标等）
├── package.json          # 依赖与构建脚本
├── tsconfig.json         # TypeScript 编译配置
├── res/                  # 图标、图片与多语言字符串资源
└── src/                  # 应用入口与眼镜端场景代码
```

## License

本项目采用 [MIT License](./LICENSE) 开源。
