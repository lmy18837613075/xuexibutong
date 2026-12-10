# 学习不通 1.5.0：签到扫描改走班级群消息（环信 IM）

v14 的扫描是「课程 → 活动」：`/visit/courses` 拿 36 门课，再对每门课请求一次
`v2/apis/active/student/activelist`，每条候选活动再补一次 `getPPTActiveInfo`。
一轮就是 36+ 个大 JSON 请求，既慢又容易触发风控。

v15 换成学习通的**消息通道**。老师发起签到后，学习通会往班级 IM 群推一条
`attachmentType=15` 的附件消息，附件里直接写着签到入口：

```
{"url":"https://mobilelearn.chaoxing.com/newsign/preSign?courseId=265946659
        &classId=151561867&activePrimaryId=4000182989529&general=1&sys=1&ls=1&appType=15&",
 "subTitle":"11-27 08:18","title":"位置签到","toolbarType":2,"type":1,"attachmentType":15}
```

也就是说：**activeId / courseId / classId / 开始时间 / 类型名，全在消息里**，
不需要 activelist。

## 协议链（学习通的 IM 是环信 Easemob）

```
GET  https://sso.chaoxing.com/apis/login/userLogin4Uname.do        （带 cookie）
     → msg.accountInfo.imAccount{uid, username, password}

POST https://a1-vip6.easemob.com/cx-dev/cxstudy/token
     body: {"grant_type":"password","username":"<username>","password":"<password>"}
     UA:   Easemob-SDK(Android) 4.9.0.1
     → access_token（有效期极长，约 30 年）

GET  https://a1-vip6.easemob.com/cx-dev/cxstudy/users/<username>/joined_chatgroups
     ?detail=true&version=v3&pagenum=1&pagesize=200
     Authorization: Bearer <access_token>
     → data[]：群 id、name、description（JSON，courseInfo.coursename=课程名）

POST https://a1-vip6.easecdn.com/cx-dev/cxstudy/users/<username>/messageroaming
     Authorization: Bearer <access_token>
     body: {"end":"-1","queue":"<chatId>@conference.easemob.com","start":"-1"}
     → data.msgs[].msg（Base64 → protobuf）
```

## 消息解析：不引 protobuf 运行时

`msgs[].msg` Base64 解码后是环信的 protobuf（`Meta` 里嵌 `MessageBody`）。本项目单 APK、
无第三方依赖，不引入 protobuf-java，而是把字节流按 UTF-8 解成字符串后直接用正则取：

```
newsign/preSign\?courseId=(\d+)&classId=(\d+)&activePrimaryId=(\d+)   → 三元组
"title":"([^"]{0,80})"                                                → 类型名（位置签到/签到码签到/二维码签到…）
"atype":(\d+)                                                         → 2 签到 / 74 签退
"subTitle":"([^"]{0,40})"                                             → 开始时间 "11-27 08:18"
```

protobuf 的长度前缀只是噪声字节，不影响这些 ASCII 片段匹配；JSON 里的中文按 UTF-8 解码正常。

**坑**：`subTitle` 只有月日时分、没有年份。`new SimpleDateFormat("MM-dd HH:mm")` 单独解析会
落到 **1970** 年（v15 第一版就踩了，日志里 age 是 56 年）。正确做法是补当前年份再解析，
若算出来比现在还晚一天，说明是去年的同一时刻。

## 扫描流程（CxImClient.scanInto）

1. `login()` → imAccount → token，拿到就说明通道可用
2. `groups()` → 班级群列表（群名即课程名）
3. `collect()` → 固定 6 线程并发拉每个群的漫游消息；单群失败不影响其它群
4. `parseHit()` → 每条消息出一个 Hit（activeId/courseId/classId/title/subTitle/type）
5. 按 activeId 去重 + 按时间窗过滤（默认 3 小时）
6. 对窗口内的活动逐条 `getPPTActiveInfo` 补 `otherId`（二维码/手势/位置/签到码）——
   窗口内通常 0~3 条
7. `guessOtherId(title)` 兜底：详情接口失败时按标题里的「二维码/手势/位置/签到码」猜类型

拿不到 IM 凭据（未登录、sso 401、token 失败）时，`scanInto` 返回 false，
`CxSignClient.scan()` 自动回退到原来的逐门课程扫描，功能不丢。

## 实测数据

| 项 | 结果 |
| --- | --- |
| 班级群 | 39 个 |
| 历史签到消息 | 16 条（`attachmentType=15`） |
| 拉完耗时 | 约 3 秒（并发 6） |
| 7 天窗口还原 | 12 条，类型全部正确：二维码 `otherId=2`、位置 `4`、签到码 `5` |
| 3 小时窗口 | 0 条（当时确实没有进行中的签到） |

调试：

```bash
adb shell am start -n com.dsh.cxtodo/.SignActivity
adb logcat -s CxIm:D
# 放宽时间窗，把历史签到也列出来看：
adb shell am start -n com.dsh.cxtodo/.SignActivity --es window 604800000
```

日志样例：

```
D CxIm    : im token ok user=355121833
D CxIm    : im window=10800000ms
D CxIm    : im groups=39 hits=16
D CxIm    : im fresh=0
```

## 与参考项目的对照

- [cxOrz/chaoxing-signin](https://github.com/cxOrz/chaoxing-signin)：服务端同样逐门课程请求
  `activelist`（`apps/server/src/functions/activity.ts`），没走消息通道 —— 所以这版没抄它。
- [aquamarine5/ChaoxingSignFaker](https://github.com/aquamarine5/ChaoxingSignFaker)：
  `ChaoxingIMHelper.kt` / `ChaoxingIMListener.kt` 走的就是环信 IM（同一套 token/群/漫游），
  用 protobuf 运行时解 `Meta`；v15 的协议顺序与它一致，解析换成正则以省掉依赖。
  它早期用的 `im.chaoxing.com/webim/*` 已废弃，现在必须用 `a1-vip6.easemob.com`。

## 已知边界

- 漫游接口忽略 `start`/`end` 时间参数（实测传 -1 和传毫秒时间戳返回相同结果），
  所以每轮仍要按群拉一次，只是数据很小（单群 6 KB 左右）
- 群列表按课程名匹配，同一门课多个班会有多个群，导入去重后不影响
- 消息里的 `title` 是老师端的类型名，偶尔带自定义尾巴（如「11.26签退」），
  `otherId` 仍以 `getPPTActiveInfo` 为准