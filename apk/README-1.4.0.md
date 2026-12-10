# 学习不通 1.4.0 · 代签到

APK：`release/xuexibutong-1.4.0.apk`（184.9 KB，minSdk 23 / Android 6.0+，targetSdk 34，应用名「学习不通」）

v14 只加了一件事：**代签到**。作业清单的抓取、四分区、无损跳转全部沿用 v13，没有改动。

## 1. 入口

主界面底部 dock 从「刷新」一个整宽按钮变成两个：

```
[        刷新        ] [ 签到 ]
```

点「签到」进 `SignActivity`（标题「代签到」）。**不需要无障碍服务，也不需要学习通 App 在前台**，纯协议签到。

## 2. 签到页长什么样

```
← 返回   代签到                                    扫描
┌ 4                                     ┐
│ 项可签                                 │
│ 上次扫描 10:35 · 共 5 条 · 已签 1       │
│ [自动签到 关] [位置 34.7912,113.6581] [手势/签到码……] │
└────────────────────────────────────────┘
状态行（长按复制日志）

● 形势与政策（3）                         [签到]
  签到
  签到码签到 · 开始 10:35 · 剩 7 分钟
● 数据结构                                [签到]
  ...
[          扫描签到          ] [ 手动签到 ]
```

- 卡片色点按类型区分：普通紫、拍照紫蓝、手势靛、位置青、二维码琥珀、签到码紫红
- 按钮三态：`签到` / `签到中` / `已签`，失败变 `重试` 并把服务端原因写在卡片里
- 长按卡片复制一行（课程/标题/类型/activeId），长按状态行复制完整日志

## 3. 协议链路

与 [cxOrz/chaoxing-signin](https://github.com/cxOrz/chaoxing-signin)（服务端 `apps/server`）和
[aquamarine5/ChaoxingSignFaker](https://github.com/aquamarine5/ChaoxingSignFaker)（`api/` + `signer/`）一致：

```
GET  mooc1.chaoxing.com/visit/courses
        → <a class="courseName" href="...courseid=&clazzid=&cpi=">
GET  mobilelearn.chaoxing.com/v2/apis/active/student/activelist
        ?fid=0&showNotStartedActive=0&courseId=&classId=&_=ts
        → data.activeList[]：id / nameOne / otherId / type / status / startTime / endTime
        过滤：type ∈ {2, 74}、status == 1、now - startTime < 3h、otherId ∈ [0,5]
GET  mobilelearn.chaoxing.com/v2/apis/active/getPPTActiveInfo?activeId=
        → otherId / ifphoto / ifopenAddress / ifNeedVCode / endtime /
          locationLatitude / locationLongitude / locationRange
GET  mobilelearn.chaoxing.com/newsign/preSign
        ?courseId=&classId=&activePrimaryId=&general=1&sys=1&ls=1&appType=15&tid=&uid=&ut=s
        （失败时退化为 POST data-xxt.aichaoxing.com/newsign/preSign，form ext=<活动 ext>）
GET  mobilelearn.chaoxing.com/pptSign/analysis?vs=1&DB_STRATEGY=RANDOM&aid=
        → 正则取 code='+'(hex)'
GET  mobilelearn.chaoxing.com/pptSign/analysis2?DB_STRATEGY=RANDOM&code=
POST mobilelearn.chaoxing.com/pptSign/stuSignajax   (application/x-www-form-urlencoded)
```

`stuSignajax` 的公共字段：

```
name / activeId / courseId / classId / uid / clientip="" / appType=15 / fid / deviceCode
latitude, longitude   （非位置签到固定 -1）
```

按类型的差异：

| otherId | 类型 | 额外字段 | 备注 |
| --- | --- | --- | --- |
| 0 | 普通签到 | — | 直接 POST |
| 0 + ifphoto=1 | 拍照签到 | `objectId`（可省） | 不带 objectId 也常能成功（Faker 的 `signByClick`） |
| 2 | 二维码签到 | `enc` | 也从 `fail-need-qrcode` 反推需要 enc |
| 3 | 手势签到 | `signCode` | 九点阵连线顺序串，如 `12369` |
| 4 | 位置签到 | `address` / `latitude` / `longitude` / `ifTiJiao=1` / `locationResult` | `locationResult={"result":1,"address":..,"latitude":..,"longitude":..}` |
| 5 | 签到码签到 | `signCode` | 老师给的 4 位码 |

`deviceCode` 首次生成后写进 SharedPreferences `sign_device`，保持稳定（服务端有「同一设备不允许重复签到」的限制，乱换更容易被拦）。

## 4. 返回体归类

签到接口返回裸文本，`CxSignClient.parseSignResult` 按语义归类，界面据此给中文原因：

| 返回 | 归类 | 界面文案 |
| --- | --- | --- |
| `success` | success | 签到成功 |
| `您已签到过了` | already | 之前已经签过（服务端确认） |
| `success2` | ended | 签到已结束（或迟到） |
| `fail-need-qrcode` | needqr | 这条要二维码里的 enc，用「手动签到」 |
| `errorLocation_123.5` | location | 位置超范围（距签到点约 124 米） |
| `validate_*` | captcha | 服务端要滑块验证码，去 App 里签一次 |
| `[face]...` | face | 这条要人脸核验，协议签不了 |
| 同一设备不允许重复签到 | device | 换设备或去 App 里签 |
| 请先登录… | login | 登录态失效，回作业页重新登录 |
| 其他 | other | 原文直出 |

## 5. 自动值守

签到页 hero 里有「自动签到 关/开」胶囊（存 `sign_auto`）。打开后：

1. `onResume` 起一个 60 秒的 Handler 循环，`onPause` 停
2. 每轮：课程列表复用（第二次起不再请求 `/visit/courses`），只请求各课 `activelist`
3. 扫到 `state=todo` 的：普通/拍照签到直接提交；位置签到在已设坐标时提交
4. 手势/签到码/二维码不自动（没码），只在列表里等人填；失败的条目也不自动重试（避免刷接口）

App 被系统清后台后循环就停——这一点和 v13 的无障碍跳转一样，要靠系统把省电策略设成「无限制」。

## 6. 位置

「位置」胶囊点开：手填纬度/经度/地址，或点「取当前定位」（首次会要 `ACCESS_FINE_LOCATION`）。
坐标存 `sign_lat` / `sign_lon` / `sign_addr`，下次直接用。

- 纬度或经度只填一个时不给保存（提示两个一起填）
- 定位优先用 10 分钟内的 `getLastKnownLocation`，否则 `requestLocationUpdates` 单次等待，9 秒拿不到就退回手填
- 服务端仍按老师设的点算距离，超范围以 `errorLocation_米数` 拒绝；界面会把米数写出来，改坐标重试

## 7. 手动签到

底部「手动签到」弹窗接受三种输入：

```
https://mobilelearn.chaoxing.com/newsign/preSign?activeId=123456&enc=abcd...
SIGNIN:aid=123456&enc=abcd...
123456
```

解析顺序：`activeId` → `activePrimaryId` → `aid` → `id`，`enc` 单独取。拿到 activeId 后请求
`getPPTActiveInfo` 补 courseId/classId/类型，再按类型签；只有 enc 没有 activeId 时会提示补 id。

## 8. 调试

```bash
# 演示数据（五种类型各一条，不联网）
adb shell am start -n com.dsh.cxtodo/.SignActivity --ez demo true

# 直接用手动签到签一条（二维码内容或 activeId）
adb shell am start -n com.dsh.cxtodo/.SignActivity --es qr "https://...activeId=123456&enc=abcd"

# 日志：失败都在状态行（长按复制），协议细节不落 logcat
```

`demo` 模式下自动值守被禁用，避免演示数据被真实请求冲掉。

## 9. 源码

```
app/src/com/dsh/cxtodo/
  CxSignClient.java   签到协议层：scan / preSign / sign / checkCode / parseSignResult
  SignActivity.java   签到页：hero / 卡片 / 自动值守 / 码输入 / 位置 / 手动签到
  CxJson.java         极简 JSON 读取（递归下降，只读，解析失败返回 null）
  CxClient.java       新增 fetchCourses(cookie, debug)，只取课程四元组
  MainActivity.java   dock 加「签到」按钮 → startActivity(SignActivity)
```

Manifest 新增：`.SignActivity`、`ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`，versionCode 10400 / versionName 1.4.0（旧 v14 写作 14 / 1.4）。

## 10. 边界

- 二维码不做解码：包内没有 zxing，二维码内容靠粘贴（真要扫码可以先用系统相机识别再复制）
- 滑块验证码、人脸核验过不了
- 手势码要按九点阵编号手输（左上 1 → 右下 9），输错会被 `checkSignCode` 判否，界面提示重填
- 只有在 `type ∈ {2,74}` 的活动里找签到；老师用别的活动类型发起的签到不会出现
- 复制会话（同一账号多端）会触发「同一设备不允许重复签到」，这是服务端策略，不是客户端 bug