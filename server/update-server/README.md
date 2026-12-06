# bzbz APK 在线更新服务端 (`47.100.78.241:8181`)

零第三方依赖的 Python 3 更新服务，内置 Web 管理后台（支持拖拽上传 `.apk`、自动解析清单、编辑更新日志、删除版本）与给 `bzbz` App 使用的版本检查 / 断点续传下载接口。

## 一键安装（推荐，只需单文件 `install.sh`）

将 [install.sh](./install.sh) 上传到 Linux 服务器任意目录（无需整个仓库，单脚本内已包含全部服务端与网页代码），然后执行：

```bash
sudo bash install.sh
```

可选参数 / 环境变量（不传也可直接运行）：

```bash
# 自定义管理员密码（不传则自动生成强随机密码并保存到 /opt/bzbz-update-server/data/admin_password.txt）
sudo BZBZ_ADMIN_PASSWORD="你的密码" bash install.sh

# 自定义端口或公网地址
sudo bash install.sh --port 8181 --public-url http://47.100.78.241:8181 --password "你的密码"

# 卸载服务（保留或手动清理 /opt/bzbz-update-server/data）
sudo bash install.sh --uninstall
```

脚本会自动完成：
1. 检测并按需安装 `python3`（兼容 Ubuntu/Debian `apt`、CentOS/RHEL/Rocky `dnf`/`yum`、openSUSE `zypper`、Alpine `apk`）
2. 释放服务端程序与 Web 页面到 `/opt/bzbz-update-server/`（升级时保留 `data/` 中已上传的 APK 与版本记录）
3. 自动放行本机 `ufw` / `firewalld` 的 `8181/tcp` 端口（如启用）
4. 注册并启动 `bzbz-update.service`（无 systemd 环境自动后台守护运行）并做健康检查

> 提示：如果使用阿里云/腾讯云等云服务器，请同时在**控制台安全组**入方向放行 **TCP 8181**。

## 常用运维命令

```bash
sudo systemctl status bzbz-update
sudo systemctl restart bzbz-update
sudo journalctl -u bzbz-update -f
```

## 其他运行方式

- **Docker Compose**：`BZBZ_ADMIN_PASSWORD="你的密码" docker compose up -d --build`
- **本地/测试直接运行**：`BZBZ_ADMIN_PASSWORD="你的密码" python3 server.py`

## 访问与接口说明

- **Web 上传与管理后台**：`http://47.100.78.241:8181/`
- **App 更新检查接口**：`GET http://47.100.78.241:8181/api/update/latest?channel=release`
- **APK 下载接口（支持 HTTP Range 断点续传）**：`GET http://47.100.78.241:8181/downloads/<filename>.apk`
- **健康检查**：`GET http://47.100.78.241:8181/health`

> 说明：上传 `.apk` 时服务端会读取 APK 内 `AndroidManifest.xml` 自动识别 `package`、`versionCode` 与 `versionName`，也可以在网页表单中手动修改；App 端默认连接 `http://47.100.78.241:8181`，下载完成后会校验 `SHA-256` 与包名（`blbl.flagz`）是否一致。
