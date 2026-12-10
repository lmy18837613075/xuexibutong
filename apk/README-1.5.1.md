# 学习不通 1.5.1：应用内跳转先落学习通网页入口

APK：`release/xuexibutong-1.5.1.apk`（200.9 KB，minSdk 23 / Android 6.0+，targetSdk 34，应用名「学习不通」）
versionCode 10501 / versionName 1.5.1，签名沿用 `apk/keystore/debug.keystore`，可直接覆盖安装 1.5.0。

## 修的是什么

长按作业卡片走应用内 WebView 打开作业页（`browseLayer`），页面直接显示超星的
「您长时间没有操作，或没有此页面访问权限，请尝试重新进入课程[3004]」。

原因是 WebView 里没有经过学习通的网页入口页，直接 `loadUrl` 目标页（`mooc1.chaoxing.com/mooc-ans/work/doHomeWorkNew?...`）时会话不成立。
学习通网页端的入口是：

```
https://i.chaoxing.com/base?ws=1&t=<毫秒时间戳>
```

`ws=1` 走网页端，`t` 每次进都刷新；旧代码里写死的 `https://i.chaoxing.com/base` 少了这两个参数。

## 改法

`MainActivity.java`：

1. 新增 `baseUrl()`，返回 `https://i.chaoxing.com/base?ws=1&t=` + `System.currentTimeMillis()`。
2. 登录层 `showLogin()` 改用 `baseUrl()`。
3. 浏览层 `showBrowse()`：目标是 `chaoxing.com` 时先载入口页，把真实地址存进 `browseNext`；
   `onPageFinished` 里检测到入口页载完就接着 `loadUrl(browseNext)` 并清空；
   另有 1500ms 兜底，入口页没回调也照样进目标页，不会白屏卡住。非超星链接维持直接加载。

未改动代签到相关代码（`SignActivity` / `CxSignClient` / `CxImClient`）。

## 版本号规范

三段式 `主.次.修订`（`major.minor.patch`），一处维护、三处一致：

| 位置 | 写法 |
| --- | --- |
| `apk/app/AndroidManifest.xml` | `android:versionName="1.5.1"` + `android:versionCode="10501"` |
| 发版文件 | `release/xuexibutong-1.5.1.apk` |
| Releases tag | `1.5.1` |

- `versionCode = 主*10000 + 次*100 + 修订`，1.3.0→10300、1.4.0→10400、1.5.0→10500、1.5.1→10501。
- 次版本号 = 一个功能块（1.3.x 作业清单、1.4.x 代签到、1.5.x 消息通道扫签到）；
  修订号 = 同一功能内的修复（本次 1.5.1 只修跳转）。
- `apk/build.ps1` 构建时读取 Manifest 校验 `versionCode` 与 `versionName` 是否匹配，不匹配直接抛错；
  签名后自动把产物复制成 `release/xuexibutong-<版本>.apk`。
- 历史版本映射：v13→1.3.0、v14→1.4.0、v15→1.5.0，`release/` 里的文件已按新名重命名。

## 构建

```powershell
cd D:\dsh\zuoyene\apk
powershell -ExecutionPolicy Bypass -File build.ps1
```

输出 `apk/cx-todo.apk`（装机用）与 `release/xuexibutong-1.5.1.apk`（发版副本）。