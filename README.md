# 学习不通

把散在几十门课里的学习通（超星）作业和考试，拉成一张能一眼看完的清单；点一条，直接进到学习通里那份作业的详情页。

> **免责声明**：本项目是**第三方个人学习项目**，与超星 / 学习通官方无任何关联、未获授权或认可，不含其任何代码与资源。仅限**本人账号、本人课程**自用，**禁止商业使用、代刷代签服务、批量账号操作**。软件按「现状」提供，不担保任何结果，账号风控、成绩与数据风险由使用者自负；Cookie 与坐标只存本机，无任何上报。完整条款见 [DISCLAIMER.md](DISCLAIMER.md)。

Android 6.0+ / 单 APK / 无第三方依赖 / 无 Gradle。

**[⬇ 下载 xuexibutong-1.5.2.apk](https://github.com/lmy18837613075/xuexibutong/releases/download/1.5.2/xuexibutong-1.5.2.apk)**（200.9 KB） · [Releases](https://github.com/lmy18837613075/xuexibutong/releases)

**备用下载**（同一份，签名一致可直接覆盖安装）：http://47.105.119.112/s/static/xuexibutong-1.5.2.apk

版本号统一三段式 `主.次.修订`（`major.minor.patch`），三处始终一致：`AndroidManifest.xml` 的 `versionName`、`release/xuexibutong-<版本>.apk` 文件名、Releases tag。`versionCode = 主*10000 + 次*100 + 修订`（1.5.2 → 10502），`build.ps1` 会校验两者匹配并在签名后自动复制发版副本。次版本号对应一个功能块，修订号只放同一功能内的修复。

```
release/xuexibutong-1.3.0.apk   132.9 KB   # 作业清单（原 v13）
release/xuexibutong-1.4.0.apk   188.9 KB   # + 代签到 + 分享代签（原 v14）
release/xuexibutong-1.5.0.apk   196.9 KB   # + 走班级群消息扫签到，不再逐门课拉 activelist（原 v15）
release/xuexibutong-1.5.1.apk   200.9 KB   # + 应用内跳转先落 i.chaoxing.com/base 入口，修 3004
release/xuexibutong-1.5.2.apk   200.9 KB   # + 拦掉 v1.chaoxing.com/manage?ws=2 管理端跑偏页
```
包名 `com.dsh.cxtodo`，minSdk 23，targetSdk 34。debug 签名（`CN=Android Debug`），**签名必须沿用同一份 keystore 才能覆盖升级**——换签会报 `INSTALL_FAILED_UPDATE_INCOMPATIBLE`，只能先卸载（会清本地登录态）。

---

## 它做什么

| 能力 | 说明 |
| --- | --- |
| 全量抓取 | 课程 → 班级 → 作业/考试，解析标题、开始时间、截止时间、作业状态 |
| 四分区折叠 | **待完成 / 已交待批阅 / 往期学期 / 已完成**，默认只露最近一项待完成 |
| 缓存优先 | 打开秒显上次结果，同时后台刷新，顶部标「缓存于 HH:mm」 |
| 自定义作业 | hero 里「＋ 手动」加一条：标题必填，课程/截止选填 |
| 一键进入 | 点卡片 → 拉起学习通 → 无障碍服务自动导航到那份作业（实测 **8.6 秒**） |
| **代签到** | 底部「签到」进协议签到页：扫描课程里进行中的签到，普通/拍照/手势/位置/二维码/签到码六种类型都能提交；可开自动值守，每 60 秒自查一轮 |
| **发给朋友代签** | 签到页「分享」生成一条 2 小时有效的链接，朋友在浏览器打开就能替你签；扫码签到让他拍一张投屏二维码的照片上传即可（自建服务，见 `server/`） |
| 应用内浏览 | 长按卡片在 app 内 WebView 打开，不想跳 app 时用 |
| 诊断 | 扫描细节全屏等宽字体展示，可一键复制 |

界面是浅饱和极光背景 + 半透明白玻璃卡片 + 深紫墨字，圆角 22–30dp，API 28+ 用紫色调投影（`setOutlineSpotShadowColor`）。

---

## 数据链路

学习通的作业接口要现场签名的 `enc`，直接拼 `courseId/classId` 拿不到数据。实际可用链路：

```
GET https://mooc1.chaoxing.com/visit/courses                       # 课程列表（含 courseid/clazzid/cpi）
GET .../mycourse/backclazzdata?view=json&rss=1                     # 开课时间，用于学期判定
GET .../visit/stucoursemiddle?courseid=&clazzid=&vc=1&cpi=         # 302 → 带 enc 签名的 /work/getAllWork
GET .../mooc-ans{path}&start=0&size=50                             # 作业/考试列表本体
```

解析要点：`titTxt` 分块、`inspectTask`（待做）、`selectWorkQuestionYiPiYue`（已批阅），配合 `开始时间：` / `截止时间：` / `作业状态：` 三个标签定状态；没有任何时间标签也没有 `titTxt` 的空块直接跳过。

状态机四种：`finished`、`submitted`（先判定）、`todo`、`unknown`。

---

## 自动跳转是怎么做的（以及为什么只能这么做）

点击一条作业要落到学习通里那份作业，试过并**排除**的三条路：

1. **深链 `cxstudy://`** — `web / webview / h5 / browser / open / url / jump / link / page / html / site / internal`，加 `type=` / `newtype=` 变体，全部落到 `.main.ui.MainTabActivity`（首页），data 被静默丢弃。日志能看到 `START dat=cxstudy://... cmp=.activity.JumpActivity` → 700ms 后 `START cmp=.main.ui.MainTabActivity with LAUNCH_SINGLE_TASK`。也没有 http/https 的 VIEW 过滤器，`intent://` 无法解析。
2. **直连原生页面** — 从 APK manifest 里拉出 **868 个 Activity**，`StudentCourseActivity`（学生课程页）、`HomeworkListActivity`、`ClassTaskActivity`、`MyCourseActivity` 等全部非导出：`am start` 直接 `SecurityException: Permission Denial: not exported from uid 10385`。学习通对外只暴露 `JumpActivity`。
3. **静态逆向协议** — 本体是梆梆加固，`classes.dex` 114.8 MB 只是壳（`dexdump` 只出 3761 行就断在 `com/secneo/apkwrapper/a`），路由表拿不到。

于是走 **无障碍服务 + UI 导航**，链路：

```
拉起学习通
└ 首页 → 命中课程名（快捷卡片 / 最近使用）
       └ 没命中 → 点「我的课程」→ 课程列表命中 → 点课程
课程页 → 点「作业/考试」入口行          ← 它不是顶部 Tab，是内容流里的一行
作业列表 → 命中作业标题 → 点击
落点 com.chaoxing.mobile.webapp.ui.WebAppCommonViewer
```

实现上踩平过的坑，都写在 [apk/README-1.3.0.md](apk/README-1.3.0.md)（1.4.0 的代签到实现细节在 [apk/README-1.4.0.md](apk/README-1.4.0.md)，1.5.0 的消息通道在 [apk/README-1.5.0.md](apk/README-1.5.0.md)，1.5.1 的入口页修复与版本号规范在 [apk/README-1.5.1.md](apk/README-1.5.1.md)，1.5.2 的管理端拦截在 [apk/README-1.5.2.md](apk/README-1.5.2.md)）：

- `getRootInActiveWindow()` 在学习通身上只返回 **1 个空壳子节点** → 改用 `getWindows()` 遍历所有窗口，取节点最多的那个学习通窗口
- 「作业」用精确匹配永远匹配不到，实际文本是 **「作业/考试」** → 包含匹配 + 「更多」兜底
- `getLaunchIntentForPackage()` 因 Android 11+ 包可见性返回 null（跳转根本没发生）→ 改显式 `ComponentName` 启 `SplashActivity`，并补 `<queries>`
- 节点大多不可点，可点的是父容器 → 向上爬最多 8 层找 `clickable`，仍不行用手势 `dispatchGesture` 点中心
- MIUI 把 `am start` 到已有任务当成「从最近任务启动」，不投递新 Intent → 调试改用广播

---

## 代签到是怎么做的（1.5.0）

签到不经过 App、不点无障碍，直接走学习通的 PPT 签到协议（链路与
[cxOrz/chaoxing-signin](https://github.com/cxOrz/chaoxing-signin) 的服务端、
[aquamarine5/ChaoxingSignFaker](https://github.com/aquamarine5/ChaoxingSignFaker) 的 signer 对齐）：

扫描走两条路，**默认先走消息通道**：

```
# 通道 A：班级群消息（首选，1.5.0 起）
GET  sso.chaoxing.com/apis/login/userLogin4Uname.do            → msg.accountInfo.imAccount{username,password}
POST a1-vip6.easemob.com/cx-dev/cxstudy/token                  → access_token（环信 Easemob）
GET  .../users/<username>/joined_chatgroups?detail=true        → 班级群列表（群名=课程名）
POST .../users/<username>/messageroaming
     {"queue":"<chatId>@conference.easemob.com","start":"-1","end":"-1"}
     → 消息 msg 字段 Base64 → protobuf；直接正则取附件里的
       newsign/preSign?courseId=&classId=&activePrimaryId=&... 三元组
       + "title":"位置签到" + "subTitle":"11-27 08:18" + "atype":2

# 通道 B：逐门课程（消息通道失败时回退）
GET  /visit/courses                                            → 课程四元组
GET  mobilelearn/v2/apis/active/student/activelist             → 课程活动列表
     ?courseId=&classId=&fid=0&showNotStartedActive=0
     过滤 type∈{2,74} + status=1 + 开始 3 小时内
GET  mobilelearn/v2/apis/active/getPPTActiveInfo?activeId=     → 类型/拍照/位置点/验证码/结束时间
GET  mobilelearn/newsign/preSign?courseId=&classId=&activePrimaryId=&...&uid=
GET  mobilelearn/pptSign/analysis?aid=  →  code='+'(hex)'
GET  mobilelearn/pptSign/analysis2?code=
POST mobilelearn/pptSign/stuSignajax                          → 正式签到（form）
```

为什么要换：老师发起签到后，学习通会在班级 IM 群里推一条 `attachmentType=15` 的附件消息，
附件里直接写着签到入口 `activePrimaryId`、课程、开始时间和类型名。所以**不必再逐门课程
请求 activelist**（36 门课 36 个大 JSON），只要拉群消息就能列出现场签到；拿到 id 后再用
`getPPTActiveInfo` 补一次 `otherId`（窗口内通常 0~3 条，历史调试可用
`adb shell am start -n com.dsh.cxtodo/.SignActivity --es window 604800000`）。

实测（39 个班级群、16 条历史签到消息）：token → 群列表 → 39 条漫游消息并发 6 路共 3 秒，
历史窗口下 12 条消息全部还原出正确类型（二维码 2 / 位置 4 / 签到码 5）。

类型（`otherId`）与提交参数：

| otherId | 类型 | 额外参数 |
| --- | --- | --- |
| 0 | 普通签到（`ifphoto=1` 时拍照） | `objectId` 可选，不带即无图直签 |
| 2 | 二维码签到 | `enc`（二维码里的参数） |
| 3 | 手势签到 | `signCode` = 九点阵连线顺序，如 `12369` |
| 4 | 位置签到 | `address` + `latitude/longitude` + `locationResult` JSON + `ifTiJiao=1` |
| 5 | 签到码签到 | `signCode` = 老师给的 4 位码 |

返回体是裸文本，按语义归类提示：`success` / `success2`（已结束或迟到）/`您已签到过了` /
`fail-need-qrcode`（要 enc）/`errorLocation_米数`（超范围）/`validate_*`（滑块）/
`[face]`（人脸）/`同一设备不允许重复签到`。

界面上能做的：

- **扫描签到**：读班级群消息拿现场签到（失败回退逐门课程），列表按类型给色点与徽章，卡片带「开始时间 / 剩余时间」
- **自动签到**：开关打开后页面存活期间每 60 秒轮询（走消息通道，不再逐门课拉 activelist），普通/拍照/已设位置的位置签到自动提交；手势、签到码、二维码留给人填码
- **手动签到**：粘贴二维码链接 / `SIGNIN:` 内容 / 纯 activeId，自动判类型后预签 + 正式签
- **位置**：手填经纬度或点「取当前定位」（要定位权限），存本地复用；超范围时提示距签到点多少米
- 签到结果落到卡片（成功/失败原因）+ 状态行，长按状态行复制日志

约束：整个过程不需要无障碍服务，也不需要学习通 App 在前台。

### 扫码签到：发链接让朋友代扫

二维码签到的 `enc` 只能从老师投屏的二维码里拿。不在教室就没法扫，所以做了一条「分享代签」链路：

```
App 签到页「分享」
  → POST http://47.105.119.112/s/api/session   （cookie 混淆后托管，换 128 位 token）
  → 拿到 http://47.105.119.112/s/t/<token>     （2 小时有效）
  → 微信/QQ 发给朋友
朋友打开链接 → 页面列出你所有进行中的签到
  → 二维码签到：「拍二维码 / 上传图片」→ 手机相机拍投屏 → 页面用 jsQR 解出 enc
  → 服务器用你的会话 preSign + stuSignajax → 页面显示「签到成功」
```

服务端在 `server/`（Python 标准库单文件 + jsQR），部署与安全边界见 [server/README.md](server/README.md)。

- 链接里只有 token，不含 cookie；2 小时过期，`/api/revoke` 可立刻撤销
- 页面只转交签到结果，不显示账号信息（姓名打码）
- 全链路 HTTP，介意旁路就自己挂 HTTPS 再改 `CxShare.BASE`

## 构建

不用 Gradle，`aapt2` + `javac` + `d8` + `zipalign` + `apksigner` 手搓（见 `apk/build.ps1`）：

```powershell
$env:JAVA_HOME='D:\tools\jdk17\jdk17.0.21_0'; $env:ANDROID_HOME='D:\android-sdk'
powershell -ExecutionPolicy Bypass -File apk\build.ps1
# 构建完成：apk\cx-todo.apk
```

约束：Java 8 源码级、**不用 lambda**（匿名内部类）、不用 androidx、不引任何第三方库。`aapt2 compile --dir` 是递归的，`res/xml/` 会被自动带上。

---

## 安装与开启跳转

1. 装 `release/xuexibutong-1.5.1.apk`
2. **设置 → 无障碍 → 已下载的应用 → 学习不通 → 作业跳转 → 开启**
3. app 内首次点卡片若服务没开，会弹三选一：`去开启` / `应用内打开` / `取消`

HyperOS / MIUI 上要注意：

- 系统不给 shell `pm grant WRITE_SECURE_SETTINGS`（`Neither user 2000 nor current process has GRANT_RUNTIME_PERMISSIONS`），`settings put secure` 同样被拒 —— 所以包里的「一键自开」在这些机型上不可用，**必须手动开一次**
- **重装 APK 或强停进程后，系统约 30 秒才重绑无障碍服务**，这段时间点卡片会提示「服务未就绪」
- 建议把 app 的**省电策略设为「无限制」**并允许**自启动**，否则后台一清跳转就失效

### 调试通道（留在包里，不影响日常使用）

```bash
adb shell am broadcast -a com.dsh.cxtodo.AUTOTEST -p com.dsh.cxtodo --ei idx 0
adb shell am broadcast -a com.dsh.cxtodo.AUTOTEST -p com.dsh.cxtodo --es title "期末课程设计"
adb shell am broadcast -a com.dsh.cxtodo.AUTOTEST -p com.dsh.cxtodo --es addcustom "马原课程论文" --es coursename "马克思主义基本原理" --es deadline 11-25
adb logcat -s CxJump     # 每步 tick step=N + 当前页面文本快照
```

`--es` 的值带空格会被 am 当成 URI 解析（`dat=23:`），时间用 `11-25` 这种无空格写法。

---

## 已知限制

- 学习通 App 改了页面结构就要跟着调选择器；UI 导航本质上是脆的
- 只有 Android 端，没有 iOS
- 只验证过本机 HyperOS（25019PNF3C）与 Android 14 模拟器，其它 ROM 未测
- 抓取依赖登录 Cookie，登录态过期需要重新输账号
- 签到只做协议层：手势码/签到码/二维码要人工输入（包内没有二维码解码），滑块验证码与人脸核验过不了，这两类只能去 App 里签
- 位置签到提交的是坐标，服务端仍按老师设的点算距离，超范围会以 `errorLocation_米数` 拒绝
- 「自动签到」只在签到页存活时轮询，App 被清后台就停；同设备重复签到会被服务端拦

---

## 致谢：很多硅基朋友

这个项目从头到尾是在**许多硅基朋友的帮助下完成的** —— 从需求拆解、UI 重做、协议勘察、真机调试到逐条修 bug，整个协作过程本身就是这件事的一部分，值得写在这里：

- **架构与迭代**：从早期 v1 到 1.3.0 的每一轮，折叠分区、缓存优先渲染、下拉刷新、玻璃拟态视觉重做，都是在对话里反复推翻重来的结果
- **协议勘察**：从 868 个 Activity 的 manifest 里筛候选、穷举 `cxstudy://` 的十几种变体、判定梆梆加固（`dexdump` 断在 `com/secneo/apkwrapper/a`）—— 每一步都是先取证再下结论，不是猜的
- **无障碍状态机**：`getRootInActiveWindow()` 空壳、精确匹配失配、「作业/考试」实测、「包可见性」返回 null、MIUI 吞掉 `onNewIntent` —— 四个关键 bug 都是靠 `adb logcat -s CxJump` 的逐步日志定位的
- **真机调试**：`uiautomator dump` 看节点树、`dumpsys window` 看落点 Activity、广播注入绕开 MIUI 的 am 限制

## License

[MIT](LICENSE) —— 按「现状」提供，含完整免责条款。

使用范围与责任划分见 [DISCLAIMER.md](DISCLAIMER.md)：第三方个人项目、与超星/学习通无关联、仅限本人账号自用、禁止商业使用与代刷代签服务、数据只存本地。

签到的协议链路参考了两个开源项目的公开实现（[chaoxing-signin](https://github.com/cxOrz/chaoxing-signin) MIT、[ChaoxingSignFaker](https://github.com/aquamarine5/ChaoxingSignFaker) AGPL-3.0），本项目为独立 Java 实现，未包含其源代码。