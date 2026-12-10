# 学习不通 1.5.2：拦掉跳往管理端的那条路

APK：`release/xuexibutong-1.5.2.apk`（200.9 KB，minSdk 23 / Android 6.0+，targetSdk 34，应用名「学习不通」）
versionCode 10502 / versionName 1.5.2，签名沿用 `apk/keystore/debug.keystore`，可直接覆盖 1.5.1。

## 修的是什么

应用内 WebView 里仍会落到管理端页面：

```
https://v1.chaoxing.com/manage?ws=2
```

这个地址是**管理端 / 教师端**，实测未登录时 302 到 `https://v1.chaoxing.com/backSchool/toLogin?refer=%2Fmanage`，
学生账号进去必然是无权限（就是 1.5.1 那个 `3004` 的另一种落点）。

来源有两种，两种都拦：

1. `shouldOverrideUrlLoading`：页面里的 `<a href>` 直接指过去，或 302 后 WebView 交给应用处理；
2. `onPageStarted`：目标页加载完成后由 JS `location.href` 跳到管理端，这条不走 `shouldOverrideUrlLoading`。

## 改法

`MainActivity.java`：

- `isManagePage(url)`：命中 `v1.chaoxing.com/manage` 或 `/backSchool/toLogin` 即判定跑偏；
- `bounceBack(url)`：最多纠三次，返回 true 表示由调用方改载 `baseUrl()`；
- 登录层 `web` 与浏览层 `browseWeb` 两个 `WebViewClient` 都加了 `shouldOverrideUrlLoading` + `onPageStarted` 拦截；
  浏览层原有的 `browseNext` / `onPageFinished` 接力逻辑不变，被弹回 `base` 页后仍会继续进目标页；
- `showLogin()` 与 `showBrowse()` 入口先把 `bounceCount` 归零。

计数上限的意义：万一 base 页对某类账号本身就重定向到管理端，三次之后放行原页面，不会出现无限刷新的死循环。

## 验证

```bash
# 管理端确认是无权限入口，不是学生页
curl -sI "https://v1.chaoxing.com/manage?ws=2"
#   302 → https://v1.chaoxing.com/backSchool/toLogin?refer=%2Fmanage

# 学生入口未登录时去 passport2，登录后才是个人空间
curl -sI "https://i.chaoxing.com/base?ws=1&t=1796875794275"
#   302 → https://passport2.chaoxing.com/login?...&space=2
```

打包产物里已确认两条拦截字符串进了 dex：`v1.chaoxing.com/manage`、`/backSchool/toLogin`。

## 版本号

| 位置 | 值 |
| --- | --- |
| `AndroidManifest.xml` | `versionCode="10502"` / `versionName="1.5.2"` |
| 发版文件 | `release/xuexibutong-1.5.2.apk` |
| Releases tag | `1.5.2` |

## 构建

```powershell
cd D:\dsh\zuoyene\apk
powershell -ExecutionPolicy Bypass -File build.ps1
```