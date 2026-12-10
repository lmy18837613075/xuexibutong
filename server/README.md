# 代签分享服务（server/）

把手机上的学习通会话托管到一台有公网的机器，生成一条临时链接发给朋友。
朋友（在教室、能看到投屏二维码的人）打开链接，就能**用你的账号完成签到**——包括扫码签到：
他拍一张二维码照片上传，页面用 jsQR 解出 `enc`，服务器再替你 `preSign + stuSignajax`。

单文件、零第三方依赖（Python 3.6+ 标准库），只有 `static/jsQR.js` 一个前端库（MIT）。

## 组成

```
server/
  sign-share.py     服务端（HTTP + 学习通协议 + 内嵌页面）
  static/jsQR.js    二维码解码（jsQR 1.4.0）
```

接口：

| 方法 | 路径 | 用途 |
| --- | --- | --- |
| POST | `/api/session` | App 调用，需头 `X-App-Key`；body 里是混淆后的 cookie，返回 `{token,url}` |
| GET | `/t/<token>` | 朋友打开的页面 |
| GET | `/api/state?token=` | 拉当前待签列表（服务端用托管 cookie 现扫） |
| POST | `/api/sign` | 提交签到：`{token,activeId,enc?,code?,lat?,lon?,addr?,objectId?}` |
| POST | `/api/revoke` | App 撤销链接（删会话文件） |
| GET | `/static/jsQR.js` | 解码库 |

## 部署（本机已验证：阿里云 47.105.119.112）

```bash
# 1. 目录与代码
mkdir -p /opt/cxshare/static /opt/cxshare/data && chmod 700 /opt/cxshare/data
scp sign-share.py       root@HOST:/opt/cxshare/
scp static/jsQR.js      root@HOST:/opt/cxshare/static/

# 2. 密钥（三处必须一致：systemd Environment、App 里 CxShare.APP_KEY、这里）
KEY=$(python3 -c 'import secrets;print(secrets.token_hex(24))')

# 3. systemd
cat > /etc/systemd/system/cxshare.service <<EOF
[Unit]
Description=cxshare - 学习不通 代签分享服务
After=network.target

[Service]
Type=simple
Environment=CXSHARE_KEY=$KEY
Environment=CXSHARE_PORT=8093
WorkingDirectory=/opt/cxshare
ExecStart=/usr/bin/python3 /opt/cxshare/sign-share.py
Restart=always
RestartSec=3
StandardOutput=append:/var/log/cxshare.log
StandardError=append:/var/log/cxshare.log

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload && systemctl enable cxshare --now

# 4. nginx：把 /s/ 反代到 8093（不挂 basic auth，靠 token 保护）
cat > /etc/nginx/snippets/yg-cxshare.inc <<'EOF'
location ^~ /s/ {
    proxy_pass http://127.0.0.1:8093/;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_read_timeout 90s;
    client_max_body_size 8m;
}
EOF
# 在 server 块里 include 后重载：
#   nginx -t && nginx -s reload
# 本机 47.105.119.112 的 systemctl reload nginx 会报 226/NAMESPACE（沙箱），
# 直接给 master 发 HUP：kill -HUP $(cat /run/nginx.pid)
```

验证：

```bash
curl -s http://HOST/s/health              # {"ok": true}
curl -s -o /dev/null -w '%{http_code}\n' http://HOST/s/t/deadbeefdeadbeefdeadbeefdeadbeef  # 404
```

## 关键坑：机房 IP 直连学习通是 403

阿里云这类机房 IP 访问 `mooc1.chaoxing.com` 会直接返回 403，页面里把 uid 和**你的出口 IP** 一起印出来：

```
很抱歉，您没有权限访问这个页面！
403243469
47.105.119.112
```

所以协议请求不能从 VPS 发出。改成「VPS 只做页面与调度，真正的请求回家里发出」：

```
App ──► VPS /s/api/session            存会话，换 token
好友浏览器 ──► VPS /s/t/<token>        页面
                    │
                    │ 需要课程/活动/签到数据
                    ▼
              VPS /fetch/  ──frp(fetch.frp)──►  家里 127.0.0.1:8094 (fetch-worker.py)
                                                        │
                                                        ▼
                                              mobilelearn.chaoxing.com
```

`fetch-worker.py` 只放行 `*.chaoxing.com` / `*.aichaoxing.com` / `*.easemob.com` / `*.easecdn.com`
（白名单，不是开放代理）。

**只有被封的域名才走中继**：实测阿里云直连 `mooc1.chaoxing.com` 403、`mobilelearn.chaoxing.com`
直接回 `{"errorMsg":"当前ip [47.105.119.112] 已被封禁"}`，但 `sso.chaoxing.com` 与环信
（`a1-vip6.easemob.com` / `a1-vip6.easecdn.com`）都通。所以 `RELAY_DOMAINS` 只包含
mobilelearn / mooc1 / mooc1-api / data-xxt.aichaoxing，其余直连——这一条把 IM 扫描从
34 秒降到 4.5 秒。

## 签到数据：走班级群消息（IM）

和 App 侧同一套路（App 端是 `CxImClient.java`，见 [apk/README-1.5.0.md](../apk/README-1.5.0.md)）：

```
GET  sso.chaoxing.com/apis/login/userLogin4Uname.do   → msg.accountInfo.imAccount{username,password}
POST a1-vip6.easemob.com/cx-dev/cxstudy/token         → access_token
GET  .../users/<username>/joined_chatgroups           → 39 个班级群
POST .../users/<username>/messageroaming              → 群消息里的 preSign 三元组
```

`api_state` 先跑 `scan_via_im()`，拿不到凭据才回退 `fetch_courses()` + 逐门 `activelist`；
`api_sign` 缺 courseId/classId 时也用 `find_activity()` 先在消息里找，不再遍历 36 门课。

实测（本机 → 服务器）：

| | 逐门课程 | 消息通道 |
| --- | --- | --- |
| 请求 | 1 课程页 + 36 activelist + N 详情，全走中继 | sso+token+群列表+39 漫游（全直连）+ 0~3 详情（中继） |
| 耗时 | 34 s | **4.5 s** |


### 三条链路都得在线

| 组件 | 位置 | 启动 |
| --- | --- | --- |
| `cxshare.service` | VPS | `systemctl enable --now cxshare` |
| `frpc`（含 `cx-fetch` proxy） | 家里 | `frpc-silent.vbs` / `start-relay.bat` 配套 |
| `fetch-worker.py` | 家里 | `server/start-relay.bat`（会自己循环重启） |

家里这台不在线时，代签页会显示「拿不到课程列表，登录可能已失效」——实际是中继断了。

### 相关配置

`frpc.toml`：

```toml
[[proxies]]
name = "cx-fetch"
type = "http"
localIP = "127.0.0.1"
localPort = 8094
customDomains = ["fetch.frp"]
```

nginx（`/etc/nginx/snippets/yg-cxfetch.inc`）：

```nginx
location ^~ /fetch/ {
    proxy_pass http://127.0.0.1:8080/;      # frps 的 vhost
    proxy_set_header Host fetch.frp;
    proxy_read_timeout 120s;
}
```

`cxshare.service` 里加一条环境变量，服务端就会把 chaoxing 域名的请求转发给中继（没配就直连，只有机房以外才通）：

```
Environment=CXSHARE_FETCH=http://127.0.0.1/fetch/fetch
```

## App 侧对接

`apk/app/src/com/dsh/cxtodo/CxShare.java`：

```java
public static final String BASE = "http://<HOST>/s";     // 改这里
private static final String APP_KEY = "<同 CXSHARE_KEY>";
private static final byte[] OBF = "xuexibutong-2026-cxshare".getBytes();  // 同服务端 OBF_KEY
```

签到页右上「分享」→ 后台 POST `/api/session` → 拿到链接后系统分享（微信/QQ），同时写进剪贴板。

## 安全与边界

- 链接里只有 128 位随机 token，**不含 cookie**；会话 2 小时过期，签到完成也不延长
- 服务器上 cookie 明文存于 `/opt/cxshare/data/<token>.json`，权限 600，到期即删
- App → 服务端的 cookie 做了 XOR+Base64 **混淆**（防明文抓包，不是加密；密钥在 APK 里）
- 全链路 HTTP（80 端口），如果在意旁路，把域名挂到 HTTPS 再改 `CxShare.BASE`
- 服务端按 IP 做了 60 次/分钟限流；`/api/session` 需要 `X-App-Key`，key 泄露会被拿去复用服务器
- 只在「本人账号 + 让朋友帮忙点一下」这个场景用；把链接群发等于把账号签到权发出去

## 二维码签到是怎么走通的

1. 页面 `/t/<token>` 里 `<input type="file" accept="image/*" capture="environment">` —— 手机上直接唤起相机
2. 图片画到 canvas → `getImageData` → `jsQR(data, w, h, {inversionAttempts:'attemptBoth'})`
3. 解出的文本按 `activeId=` / `aid=` / `enc=` 解析（`SIGNIN:` 开头、整条 URL 都支持）
4. `POST /api/sign {activeId, enc}` → 服务端 `preSign → analysis → stuSignajax`
5. 返回体按语义归类（`success` / `您已签到过了` / `fail-need-qrcode` / `errorLocation_xx` / `validate_*` / `[face]` …）

HTTP 页面拿不到 `getUserMedia`（非安全上下文），所以不做实时取景扫码，改成「拍照/相册上传」——一条输入路径覆盖所有手机浏览器。

## 日志

```bash
tail -f /var/log/cxshare.log          # 启停与异常
tail -f /opt/cxshare/access.log       # 每次请求（含 IP 与路径，不含 cookie）
```