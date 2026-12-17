---
layout: home
title: Codebench - Android 本地编程工作台
titleTemplate: false
description: Codebench 是 Android 本地编程工作台，提供项目管理、AI 会话、编辑器、Git、终端与远程 SSH 入口。
head:
  - - meta
    - name: keywords
      content: Codebench, Android 本地编程工作台, 移动开发, Linux 终端, PRoot, Termux, AI Agent, MCP, 代码编辑器, Git, SSH

hero:
  name: Codebench
  text: 手机上的 AI 编程工具与移动工作站
  tagline: 无需电脑，在手机上即可完成从写代码、调试到提交的完整开发流程。内置 Linux 容器与终端，AI Agent 可自主读写文件、执行 Shell 命令与运行构建，还支持 Git、MCP、远程 SSH 与完整模型生态。
  image:
    src: /logo.png
    alt: Codebench
  actions:
    - theme: brand
      text: 快速上手
      link: /guide/quick-start
    - theme: alt
      text: 下载 APK
      link: https://github.com/dufuwuxin/Aharou/releases/latest
    - theme: alt
      text: GitHub
      link: https://github.com/dufuwuxin/Aharou

features:
  - title: AI Agent
    details: 支持 OpenAI / Anthropic / Gemini 兼容协议，多供应商随时切换；内置文件读写、Shell 执行、后台终端、搜索与图片识别等工具，流式输出，长对话自动压缩上下文。
  - title: 内置终端与 Linux 容器
    details: 基于 Termux 组件与 PRoot 的本地容器，内置 Alpine 镜像，可导入自定义 rootfs、挂载宿主目录，终端支持后台常驻。
  - title: 检查点与撤销
    details: AI 改代码前自动记录文件快照，对话中可一键回滚，支持只恢复代码、只恢复对话，或两者同时恢复。
  - title: MCP、技能与记忆
    details: 可连接本地 stdio 与远程 HTTP 的 MCP 服务器动态扩展工具；支持全局与项目级技能和长期记忆，让 AI 跨会话复用经验。
  - title: Git 与工作区同步
    details: 内置状态、分支、提交、差异与标签管理；支持 SFTP / FTP 同步，并自带 FTP 服务端方便电脑侧管理文件。
---
