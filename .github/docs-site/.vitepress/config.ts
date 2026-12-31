import { createHash } from 'node:crypto'
import { existsSync, readFileSync, statSync } from 'node:fs'
import { dirname, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { safeMarkdownPath } from '../scripts/safe-markdown-path.mjs'
import { defineConfig } from 'vitepress'

const __dirname = dirname(fileURLToPath(import.meta.url))

/**
 * 站点地址与部署基路径。
 *
 * 当前部署在 GitHub Pages：项目页挂在 `/Aharou/` 子路径下，base 必须匹配，否则静态资源全 404；
 * workflow 通过 VITEPRESS_BASE / SITE_URL 注入。本地构建或换托管时分别回退到下边的默认值。
 * 凡需绝对地址处（sitemap / og 图 / 分享链接）都引用 SITE_URL，避免域名散落各处。
 */
const SITE_URL = process.env.SITE_URL
  || (process.env.VERCEL_PROJECT_PRODUCTION_URL
    ? `https://${process.env.VERCEL_PROJECT_PRODUCTION_URL}`
    : 'https://dufuwuxin.github.io/Aharou')
const BASE = process.env.VITEPRESS_BASE || '/'

export default defineConfig({
  srcDir: './docs',
  base: BASE,
  locales: {
    root: {
      label: '简体中文',
      lang: 'zh-Hans'
    },
    en: {
      label: 'English',
      lang: 'en',
      title: 'Aharou Fork',
      titleTemplate: ':title | Aharou Fork - AI Coding Tool & Terminal on Android',
      description: 'Aharou Fork is an open-source AI coding and mobile workstation tool for Android. It ships with a built-in Linux container and terminal, letting the AI Agent read and write files, run shell commands and builds on its own — with deep integration of the MCP protocol, Git version control and remote SSH development.',
      head: [
        ['meta', { name: 'keywords', content: 'Aharou Fork, Android AI coding, mobile development, Linux terminal, PRoot, Termux, AI Agent, MCP, code editor, Git client, mobile workstation, remote SSH' }],
        ['meta', { property: 'og:title', content: 'Aharou Fork - AI Coding Tool & Linux Terminal on Android' }],
        ['meta', { property: 'og:description', content: 'An open-source AI coding tool for Android with a built-in Linux container and terminal. AI Agent edits code, runs commands and builds; supports MCP tools, Git and remote SSH.' }],
        ['meta', { name: 'twitter:title', content: 'Aharou Fork - AI Coding Tool & Linux Terminal on Android' }],
        ['meta', { name: 'twitter:description', content: 'An open-source AI coding tool for Android with a built-in Linux container and terminal. AI Agent edits code, runs commands and builds; supports MCP tools, Git and remote SSH.' }]
      ],
      themeConfig: {
        nav: [
          { text: 'Guide', link: '/en/guide/quick-start', activeMatch: '/en/guide/' },
          { text: 'Download', link: 'https://github.com/dufuwuxin/Aharou/releases/latest' }
        ],
        sidebar: {
          '/en/guide/': [
            {
              text: 'Getting Started',
              items: [
                { text: 'Quick Start', link: '/en/guide/quick-start' },
                { text: 'Feature Overview', link: '/en/guide/overview' },
                { text: 'Free Vendors', link: '/en/guide/free-providers' }
              ]
            },
            {
              text: 'Models & Usage',
              items: [
                { text: 'AI Vendors & Models', link: '/en/guide/providers' }
              ]
            },
            {
              text: 'Core Workflows',
              items: [
                { text: 'Chat Interface', link: '/en/guide/chat' },
                { text: 'Home-screen Widget', link: '/en/guide/widget' }
              ]
            },
            {
              text: 'Runtime',
              items: [
                { text: 'Containers & Images', link: '/en/guide/container' }
              ]
            },
            {
              text: 'Tools & Permissions',
              items: [
                { text: 'Logs & Troubleshooting', link: '/en/guide/logs' }
              ]
            }
          ]
        },
        outline: { label: 'On this page', level: [2, 3] },
        docFooter: { prev: 'Previous', next: 'Next' },
        lastUpdatedText: 'Last updated',
        darkModeSwitchLabel: 'Theme',
        lightModeSwitchTitle: 'Switch to light mode',
        darkModeSwitchTitle: 'Switch to dark mode',
        sidebarMenuLabel: 'Menu',
        returnToTopLabel: 'Back to top',
        editLink: {
          pattern: 'https://github.com/dufuwuxin/Aharou/edit/main/.github/docs-site/docs/:path',
          text: 'Edit this page on GitHub'
        },
        footer: {
          message: 'Open source under GPL-3.0',
          copyright: 'Copyright © 2026-present Aharou'
        }
      }
    }
  },
  title: 'Aharou Fork',
  titleTemplate: ':title | Aharou Fork - 手机端 AI 编程工具与终端',
  description: 'Aharou Fork 是一款开源的 Android 端 AI 编程与移动工作站工具。内置 Linux 容器与终端环境，AI Agent 可自主读写文件、执行 Shell 命令与运行构建，深度集成 MCP 协议、Git 版本控制与远程 SSH 开发。',
  cleanUrls: true,
  lastUpdated: true,
  sitemap: {
    hostname: SITE_URL
  },
  head: [
    ['link', { rel: 'icon', href: '/logo.png', type: 'image/png' }],
    ['meta', { name: 'theme-color', content: '#3c8772' }],
    ['meta', { name: 'keywords', content: 'Aharou Fork, Android AI 编程, 手机编程, 移动端开发, Linux 终端, PRoot, Termux, AI Agent, MCP 协议, 手机代码编辑器, Git 客户端, 移动工作站, 手机跑终端, 远程 SSH 开发' }],
    ['meta', { name: 'author', content: 'Aharou Fork' }],
    ['meta', { property: 'og:type', content: 'website' }],
    ['meta', { property: 'og:site_name', content: 'Aharou Fork' }],
    ['meta', { property: 'og:title', content: 'Aharou Fork - 手机端 AI 编程工具与内置 Linux 终端' }],
    ['meta', { property: 'og:description', content: 'Android 端全功能 AI 编程工具：内置 Linux 容器与终端、AI Agent 自动修改代码与执行命令、MCP 工具扩展、Git 版本管理与远程 SSH 连接。' }],
    ['meta', { property: 'og:image', content: `${SITE_URL}/logo.png` }],
    ['meta', { property: 'og:url', content: `${SITE_URL}/` }],
    ['meta', { name: 'twitter:card', content: 'summary_large_image' }],
    ['meta', { name: 'twitter:title', content: 'Aharou Fork - 手机端 AI 编程工具与内置 Linux 终端' }],
    ['meta', { name: 'twitter:description', content: 'Android 端全功能 AI 编程工具：内置 Linux 容器与终端、AI Agent 自动修改代码与执行命令、MCP 工具扩展、Git 版本管理与远程 SSH 连接。' }],
    ['meta', { name: 'twitter:image', content: `${SITE_URL}/logo.png` }]
  ],
  themeConfig: {
    nav: [
      { text: '使用手册', link: '/guide/quick-start', activeMatch: '/guide/' },
      { text: '进阶教程', link: '/advanced/build-android-app', activeMatch: '/advanced/' },
      { text: '下载', link: 'https://github.com/dufuwuxin/Aharou/releases/latest' }
    ],
    sidebar: {
      '/guide/': [
        {
          text: '入门',
          items: [
            { text: '快速上手', link: '/guide/quick-start' },
            { text: '功能总览', link: '/guide/overview' },
            { text: '免费供应商', link: '/guide/free-providers' },
          ]
        },
        {
          text: '核心工作流',
          items: [
            { text: '聊天界面导览', link: '/guide/chat' },
            { text: '三种模式（Build / Plan / Auto）', link: '/guide/modes' },
            { text: '检查点与撤销', link: '/guide/checkpoint' },
            { text: '终端', link: '/guide/terminal' },
            { text: '内置浏览器', link: '/guide/browser' },
            { text: '文件浏览与代码编辑', link: '/guide/files' },
            { text: 'Git 版本管理', link: '/guide/git' },
            { text: '平板与大屏适配', link: '/guide/tablet' },
            { text: '桌面小组件', link: '/guide/widget' }
          ]
        },
        {
          text: '模型与用量',
          items: [
            { text: 'AI 供应商与模型', link: '/guide/providers' },
            { text: '离线双向翻译', link: '/guide/translation' },
            { text: '项目长期目标与过程树', link: '/guide/projects' },
            { text: '角色管理员与流程', link: '/guide/teams' },
            { text: '角色交付证据', link: '/guide/team-evidence' },
            { text: '特殊权限', link: '/guide/special-permissions' },
            { text: '默认与专用模型', link: '/guide/default-models' },
            { text: '端侧本地模型', link: '/guide/local-models' },
            { text: 'Token 统计与费用', link: '/guide/token-stats' }
          ]
        },
        {
          text: '执行环境',
          items: [
            { text: '容器与镜像', link: '/guide/container' },
            { text: '环境变量', link: '/guide/env-vars' },
            { text: '远程 SSH 历史兼容', link: '/guide/remote-ssh' },
            { text: '网络代理', link: '/guide/proxy' },
            { text: 'Shizuku 执行后端', link: '/guide/shizuku' },
            { text: '影子屏', link: '/guide/shadow-screen' }
          ]
        },
        {
          text: '扩展能力',
          items: [
            { text: 'MCP 服务器', link: '/guide/mcp' },
            { text: '连接器', link: '/guide/connectors' },
            { text: '凭据库', link: '/guide/vault' },
            { text: '扩展', link: '/guide/extensions' },
            { text: '技能', link: '/guide/skills' },
            { text: '角色', link: '/guide/subagent' },
            { text: '自动化任务', link: '/guide/scheduled-tasks' },
            { text: '设备能力', link: '/guide/device' },
            { text: '自定义提示词', link: '/guide/custom-prompts' },
            { text: '记忆与项目规则', link: '/guide/memory' },
            { text: '共享知识库', link: '/guide/knowledge-base' },
            { text: '依赖版本检查', link: '/guide/dependency-check' },
            { text: '人格（Soul）', link: '/guide/soul' }
          ]
        },
        {
          text: '设置与维护',
          items: [
            { text: '偏好设置', link: '/guide/general' },
            { text: '外观与语言', link: '/guide/appearance' },
            { text: '工具管理', link: '/guide/tools' },
            { text: '工具授权', link: '/guide/permissions' },
            { text: '软件权限', link: '/guide/app-permissions' },
            { text: '无障碍与小染', link: '/guide/accessibility' },
            { text: '小染', link: '/guide/pet' },
            { text: '配置审计', link: '/guide/config-audit' },
            { text: '后台运行', link: '/guide/background-run' },
            { text: '日志与故障排查', link: '/guide/logs' },
            { text: '常见错误提示', link: '/guide/error-codes' },
            { text: '存储空间', link: '/guide/storage' },
            { text: '备份与还原', link: '/guide/backup' },
          ]
        }
      ],
      '/advanced/': [
        {
          text: '环境搭建',
          items: [
            { text: '在容器中编译 Android 应用', link: '/advanced/build-android-app' },
            { text: '在容器中编译 Flutter 应用', link: '/advanced/build-flutter-app' },
            { text: '安装 Playwright 浏览器自动化', link: '/advanced/playwright-mcp' }
          ]
        },
        {
          text: '设备调试',
          items: [
            { text: '用 adb 无线调试其他设备', link: '/advanced/adb-wireless-debug' }
          ]
        },
        {
          text: '扩展开发',
          items: [
            { text: '自定义面板', link: '/advanced/dashboard-cards' }
          ]
        }
      ]
    },
    socialLinks: [
      { icon: 'github', link: 'https://github.com/dufuwuxin/Aharou' }
    ],
    search: {
      provider: 'local'
    },
    outline: { label: '页面导航', level: [2, 3] },
    docFooter: { prev: '上一页', next: '下一页' },
    lastUpdatedText: '最后更新于',
    darkModeSwitchLabel: '主题',
    lightModeSwitchTitle: '切换到浅色模式',
    darkModeSwitchTitle: '切换到深色模式',
    sidebarMenuLabel: '菜单',
    returnToTopLabel: '回到顶部',
    editLink: {
      pattern: 'https://github.com/dufuwuxin/Aharou/edit/main/.github/docs-site/docs/:path',
      text: '在 GitHub 上编辑此页'
    },
    footer: {
      message: '基于 GPL-3.0 协议开源',
      copyright: 'Copyright © 2026-至今 Aharou'
    }
  },
  vite: {
    plugins: [
      {
        name: 'externalize-local-search-index',
        apply: 'build',
        generateBundle(_, bundle) {
          const indexPrefix = '@localSearchIndex'
          for (const chunk of Object.values(bundle)) {
            if (chunk.type !== 'chunk' || !chunk.fileName.includes('/chunks/') || !chunk.name.startsWith(indexPrefix)) continue
            const ast = this.parse(chunk.code)
            const localName = ast.body
              .filter(node => node.type === 'ExportNamedDeclaration')
              .flatMap(node => node.specifiers)
              .find(specifier => specifier.exported.name === 'default')?.local.name
            const indexJson = ast.body
              .filter(node => node.type === 'VariableDeclaration')
              .flatMap(node => node.declarations)
              .find(declaration => declaration.id.name === localName)?.init?.value
            if (typeof indexJson !== 'string') throw new Error(`Unable to read ${chunk.name} JSON export`)

            const locale = chunk.name.slice(indexPrefix.length)
            const hash = createHash('sha256').update(indexJson).digest('hex').slice(0, 16)
            const indexFile = `assets/search-index-${locale}-${hash}.json`
            this.emitFile({ type: 'asset', fileName: indexFile, source: indexJson })
            const indexUrl = relative(dirname(chunk.fileName), indexFile).split(sep).join('/')
            chunk.code = `const response = await fetch(new URL(${JSON.stringify(indexUrl)}, import.meta.url));\nif (!response.ok) throw new Error(${JSON.stringify(`Failed to load ${locale} search index`)} + ': ' + response.status);\nexport default await response.text();\n`
          }
        }
      },
      {
        name: 'serve-raw-md',
        configureServer(server) {
          server.middlewares.use((req, res, next) => {
            if (req.url && req.url.startsWith('/md/')) {
              const rel = req.url.slice(4).split('?')[0].split('#')[0]
              const filePath = safeMarkdownPath(resolve(__dirname, '../docs'), rel)
              if (!filePath || !existsSync(filePath) || !statSync(filePath).isFile()) {
                res.statusCode = 404
                res.end()
                return
              }
              res.setHeader('Content-Type', 'text/plain; charset=utf-8')
              res.setHeader('Access-Control-Allow-Origin', '*')
              res.end(readFileSync(filePath, 'utf-8'))
              return
            }
            next()
          })
        },
        configurePreviewServer(server) {
          server.middlewares.use((req, res, next) => {
            if (req.url && req.url.startsWith('/md/')) {
              const rel = req.url.slice(4).split('?')[0].split('#')[0]
              const filePath = safeMarkdownPath(resolve(__dirname, 'dist/md'), rel)
              if (!filePath || !existsSync(filePath) || !statSync(filePath).isFile()) {
                res.statusCode = 404
                res.end()
                return
              }
              res.setHeader('Content-Type', 'text/plain; charset=utf-8')
              res.setHeader('Access-Control-Allow-Origin', '*')
              res.end(readFileSync(filePath, 'utf-8'))
              return
            }
            next()
          })
        }
      }
    ]
  }
})
