# Agent2API Local：把 AI 网关装进手机

> **一个 APK，手机上跑起完整的 AI 路由网关。**
> 无需 Root、无需 Shizuku、无需 Magisk、无需 Termux 或其他终端 App。
>
> 内核来自 [aimod-cc/Agent2API](https://github.com/aimod-cc/Agent2API)（AGPL-3.0），
> 本仓库是它的 Android 外壳移植 + 静态 musl 内核构建。外壳代码源自
> [yetone/magpie](https://github.com/yetone/magpie)（MIT）。

---

## 它解决什么问题

Agent2API 是个 Rust 写的本地 AI 网关：统一接入多家模型提供商，对外提供 OpenAI
兼容接口，带账号管理、路由分流、插件扩展。

但它**没有能直接跑的 Android 服务端**：

- 官方发的 `Agent2API-x.x.x.apk` 只是 Capacitor 远程客户端，**里面没有服务端**，连不上就是白屏
- 官方 `linux-arm64` 二进制是**动态链接 glibc 的 PIE**，Android 用的是 bionic，跑不起来

这个项目把两件事都解决了：

1. 用 musl **交叉编译出完全静态的内核**
2. 做一个 Android 外壳，开机把内核拉起来，并提供原生界面

---

## 快速开始

1. 装 APK
2. 打开 App，等状态变成「运行中」
3. 主页点一下就能复制这三样：

   ```
   本机地址    http://127.0.0.1:3188
   接口前缀    http://127.0.0.1:3188/v1
   API 密钥    sk-a2a-xxxxxxxxxxxxxxxx
   ```

4. 填进你的客户端（任何 OpenAI 兼容的都行）
5. 配账号、装插件、看路由 → 点顶栏「插件」进网页面板

验证一下：

```bash
curl http://127.0.0.1:3188/v1/chat/completions \
  -H "x-api-key: sk-a2a-xxxxxxxxxxxxxxxx" \
  -H "Content-Type: application/json" \
  -d '{"model":"auto","messages":[{"role":"user","content":"你好"}]}'
```

---

## 关键技术点

### 内核为什么必须静态

官方二进制依赖 `/lib/ld-linux-aarch64.so.1`、`libc.so.6` 等，Android 上一个都没有。

更麻烦的是 **seccomp**：App 进程的过滤器会被子进程继承，glibc 某个 syscall 不在
白名单上 → 直接 `SIGSYS` 杀掉，`exit code = 159`，而且没有任何日志。

曾经试过 Termux 那套（自带 glibc + proot 用 ptrace 绕开），能跑但非常笨重：
要带 5 个库、写 rootfs、处理软链接重解析，任何一步出错都表现为「秒退无日志」。

最后改成自己编译 **静态 musl**：

```
$ file agent2api-server-aarch64-musl
ELF 64-bit LSB executable, ARM aarch64, statically linked, stripped

$ readelf -d agent2api-server-aarch64-musl
There is no dynamic section in this file.
```

没有 interpreter，没有 NEEDED，`execve` 就能跑。proot、glibc、Shizuku 全部不需要。

代价是 48 MB 体积，以及**要自己维护 DNS 配置**（见下面）。

### 静态化的一个副作用：DNS 得自己管

普通 App 解析域名是 `getaddrinfo` → bionic → **netd**，系统统一做缓存、并发调度、重试。

静态二进制把 musl 的 `getaddrinfo` 一起编进去了，**完全绕过 netd**，自己读
`/etc/resolv.conf` 发包。而 Android 上根本没有这个文件。

所以 App 启动时自己写一份，并且**固定四家公共 DNS**而不是用路由器的：

```
223.5.5.5          阿里
223.6.6.6          阿里备用
119.29.29.29       腾讯 DNSPod
114.114.114.114    114
```

**为什么不用路由器下发的 DNS**：家用路由器并发解析能力很差，批量装插件时几十个
域名同时解析会丢包，musl 只重试一次就报 `failed to lookup address information: Try again`
—— 表现就是「单个装能成功，批量装必挂」。换成公共 DNS 后这个问题消失。

> 副作用：内网域名（如 `nas.local`）现在解析不了。需要的话要加自定义 DNS 入口。

### 界面只有两页

原生界面刻意做得小：**主页 + 设置**。

- **主页**：网关开关、本机/局域网地址、API 密钥、接口前缀，全部点击复制
- **设置**：悬浮图标（开关 + 大小滑条）、后台保活四项、局域网、开机自启、重启

账号管理、插件安装、路由配置、请求日志这些复杂的东西全在网页面板里（点顶栏
「插件」或菜单「打开控制后台」）。

理由：Agent2API 的 `/api/usage`、`/api/config` 等接口需要面板登录态，纯本机模式下
拿不到，硬做原生页只会一堆占位符。不如把高频操作留在原生、复杂配置交给网页。

### 后台保活

安卓各家 ROM 都会主动杀后台，网关一被杀客户端就断了。设置页把能点的都摆在一屏：

| 项 | 作用 |
|---|---|
| 省电无限制 | 电池优化白名单，不做的话息屏几分钟就被冻 |
| 通知权限 | 前台服务通知要被允许 |
| 悬浮窗权限 | 悬浮图标所需 |
| 应用详情 / 自启动 | 国产 ROM 的自启动、后台运行开关 |

每项带状态点（绿=已就绪 / 橙=需处理），未就绪的整行可点直接跳系统设置。

---

## 文档

完整文档在 [`docs/`](docs/)：

| 文档 | 内容 |
|---|---|
| [01-架构与原理](docs/01-架构与原理.md) | 内核怎么跑起来、为什么静态、目录布局、启动流程 |
| [02-构建与打包](docs/02-构建与打包.md) | 环境、编译、签名、换内核、常见错误 |
| [03-界面说明](docs/03-界面说明.md) | 主页、设置页、菜单、顶栏 |
| [04-接口参考](docs/04-接口参考.md) | 用到的接口与返回结构、哪些拿不到 |
| [05-已知问题与坑](docs/05-已知问题与坑.md) | **12 条实战踩坑**，每条含现象/根因/修复 |
| [06-更新日志](docs/06-更新日志.md) | 改了什么、为什么改 |

建议先看 **05-已知问题与坑** —— 里面是「看起来能跑但实际上是错的」那些坑，
比如状态误判、切页被覆盖、滑条把悬浮球弄没、面板不认 URL 参数。

---

## 构建

环境要求：JDK 21、Gradle 9.8.1、Android SDK API 37、aarch64 Linux。

```bash
./gradlew assembleDebug --offline --console=plain
```

产物 `app/build/outputs/apk/debug/app-debug.apk`。

几个不能改的配置：

```gradle
packagingOptions { jniLibs { useLegacyPackaging true } }  // ★ 否则 lib 目录是空的
defaultConfig { targetSdk 37 }                            // 静态内核不受 W^X 限制
```

换内核就是替换 `app/src/main/jniLibs/arm64-v8a/liba2acore.so`，详见
[02-构建与打包](docs/02-构建与打包.md)。

内核本身的静态编译 workflow 在另一个仓库（`agent2api-build`），只做交叉编译，
产物是裸二进制。

---

## 技术栈

| 项 | 值 |
|---|---|
| 包名 | `com.agent2api.local` |
| 语言 | Java（原生 UI 手写，无 Compose） |
| compileSdk / targetSdk / minSdk | 37 / 37 / 24 |
| 内核 | `agent2api-server-aarch64-musl`，静态链接，48 MB |
| 默认端口 | 3188 |

> **targetSdk 37 为什么能跑**：Android 10 起对 targetSdk ≥ 29 的 App 实施 W^X 策略，
> 禁止 `exec()` 位于**可写目录**里的文件。我们的内核是完全静态的 musl ELF，直接躺在
> `nativeLibraryDir`（system 所有、只读），既不用复制到可写目录也不需要自带 loader，
> 所以不受这条限制。真机（Android 13）实测正常。
>
> 若是动态链接 glibc 的内核（magpie 时代那套），就必须先解压到 filesDir 再 exec，
> 那时才必须钉在 28 —— Termux 的 F-Droid 版也是这个原因钉 28。

---

## 已知限制

- **用量统计做不了**：`/api/usage`、`/api/config` 要面板登录态，纯本机 API 模式返回 401。
  token / 费用这类数据只能在网页面板里看。
- **内网域名解析不了**：DNS 固定用公共的，`nas.local` 这类名字会失败。
- **自动更新已关闭**：改过的包如果被自更新覆盖，静态内核和两页界面全会被打回。
- **仅 arm64**：没做 armv7 / x86 的交叉编译。

---

## 许可

本项目涉及三个来源：

| 部分 | 来源 | 许可 |
|---|---|---|
| 内核 `agent2api-server` | [aimod-cc/Agent2API](https://github.com/aimod-cc/Agent2API) | AGPL-3.0 |
| Android 外壳代码 | [yetone/magpie](https://github.com/yetone/magpie) | MIT |
| 静态构建配置 | 本项目 | 见 LICENSE |

APK 内保留上游许可证全文。

**注意 AGPL-3.0**：如果你分发这个 App，需要一并提供对应源码。
