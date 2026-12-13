# deploy —— 在线更新服务

给 App 内「检查更新」提供 `version.json` 与 apk 下载。三块内容：

| 文件 | 作用 |
|---|---|
| `Dockerfile` + `nginx.conf` | 更新服务容器（alpine + nginx，只吐 `version.json`、`apk/`、官网静态页） |
| `linc-update.nginx.conf.example` | 反向代理侧配置模板（把对外域名转到容器） |
| `publish.py` | 一键发布：出包 → 传 apk → 生成并传清单 → 回读校验 |
| `site/` | 官网单页，随发布一起同步 |
| `local/` | **本机真实参数，不入库**（见下） |

## 为什么有个 local/

主机名、内网 IP、对外域名属于部署环境，写进脚本就会随仓库一起公开。所以：

- 仓库里只有模板：`local/publish.env.example`、`linc-update.nginx.conf.example`
- 真实值放 `local/publish.env` 与 `local/linc-update.nginx.conf`，`deploy/local/` 整个目录已忽略

新机器上第一次用：

```bash
cp deploy/local/publish.env.example deploy/local/publish.env
# 编辑 publish.env，填 ssh 别名、远端根目录、对外基地址
cp deploy/linc-update.nginx.conf.example deploy/local/linc-update.nginx.conf
# 把 UPDATE_DOMAIN / UPSTREAM_ADDR 换成实际值后放到反代机
```

## 发布

```bash
python deploy/publish.py                 # 出包 + 发布 + 校验
python deploy/publish.py --skip-build    # 复用现有 apk，只发布
python deploy/publish.py --notes "..."   # 临时指定更新说明
```

脚本会校验线上清单与本次产物一致（versionCode / size / sha256），再探一次 apk 首字节是不是 zip，
确认用户点「更新」拿到的不是 404 页。任何一项不符会中止并打印差异。

## 客户端侧

apk 里的清单地址由 `local.properties` 的 `linc.update.manifestUrl` 注入，
仓库里的 `gradle.properties` 留空。两处都空则更新链路休眠，App 不会请求任何地址。
