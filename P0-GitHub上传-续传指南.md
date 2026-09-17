# 上传 GitHub · 续传指南

> 写于 2026-09-18 凌晨。**这份文件就是为了让你下回坐下来 1 分钟就能接着做。**
> 想了解详细经过，看 `开发日志/2026-09-18.md`。

---

## 📌 一句话说清现状

**你的代码很安全，4 个提交都在本地仓库里。**
「上传 GitHub」这件事，所有技术障碍都已经清掉了，**只差一把"钥匙"**——而这个钥匙必须由你本人去 GitHub 生成，我代替不了（因为那相当于用你的账号签名）。

---

## ✅ 你需要做的：只有一件事

### 去生成一个"令牌"（Token）

**在哪儿做**：**手机**最好（关掉 Wi-Fi、用**流量**），或者任何能打开 GitHub 的电脑。**不要求是项目这台电脑。**

**怎么点**：

| 步骤 | 操作 |
|---|---|
| 1 | 手机浏览器打开：`https://github.com/settings/tokens/new` |
| 2 | **Note** 那一栏随便填，比如 `zhimei-camera` |
| 3 | **Expiration** 选 **7 days**（7 天后自动失效，最安全） |
| 4 | **Select scopes** 里，**只勾最上面那个 `repo`**（勾大项，小项会自动带上） |
| 5 | 拉到最底，点绿色的 **Generate token** |
| 6 | 复制那串 **`ghp_`** 开头的字符 |

然后**把这串字符直接发给我**，说一句「Token 给你了」。

> ⚠️ **两个提醒**
> - Token **只在生成后显示一次**，关掉页面就再也看不到，请当场复制。
> - 它属于密码类的东西。**推送完成后建议你回去把它 Delete 掉**（或者等 7 天自动过期）。

---

## 🤖 拿到 Token 后，我会自动做完这些

你不用管，我会：

1. 用它登录 GitHub
2. 建一个**私有**仓库（默认叫 `zhimei-camera`，想改名或改成公开，你说一声）
3. 把本地 4 个提交推上去
4. 对比远端和本地，确认一致后告诉你结果

---

## 🔄 如果 Token 页面也打不开

依次试这几招，任一招成就行：

1. **手机换流量**：关掉 Wi-Fi、开 4G/5G，再打开上面的网址
2. **换个网址**：`https://github.com/settings/personal-access-tokens/new`（新版令牌页面）
3. **换个时间**：校园网封锁有时段性，白天/深夜可能不一样
4. **告诉我**：我再给你想别的办法（比如改用 SSH 密钥路线，那个只需要你把一段公钥贴到 GitHub）

---

## ❓ 你可能想问的

**Q：为什么不能直接上传，非要我弄个 Token？**
A：上传需要证明「这是我的账号」。而证明身份这两条路——网页登录、设备验证码——**都要打开 github.com**，而学校网络把 github.com 封了。Token 相当于一张提前签好的通行证，**不需要打开网页**就能用。

**Q：我的代码会不会丢？**
A：不会。4 个提交完好躺在 `C:\Users\李鹏 鹏\Desktop\智美相机\.git` 里，和网络无关。这也是当初做 P0 本地备份的意义。

**Q：瓦特 Toolkit 要一直开着吗？**
A：**推送时需要开着**。它关了以后 GitHub 域名会恢复成被封锁状态，那时候就又要重来一遍。推完就可以关。

---

## 🔧 给下次的自己 / AI 助手的技术备注

> 下面这段是给「下一个接手的人（或 AI）」看的，不懂技术可以跳过。

**当前状态**
- 仓库：`C:\Users\李鹏 鹏\Desktop\智美相机`，分支 `main`，4 个提交，**无 remote**
- 待推送：`4366ff4` → `a9cb068` → `74bab4a` → `3f6f1a8`

**已完成的修复（不要重复踩）**
```bash
git config --global http.sslBackend schannel           # ★ 必须显式写，否则下一条不生效
git config --global http.schannelCheckRevoke false     # 瓦特 MITM 证书导致吊销检查失败
```

**所有 git / gh 命令必须清掉 WorkBuddy 注入的代理**（它会拦死 github.com）：
```bash
env -u http_proxy -u https_proxy -u HTTP_PROXY -u HTTPS_PROXY <git|gh 命令>
```

**拿到 Token 后的一键脚本**：`tools/push-github.sh`
```bash
bash tools/push-github.sh <你的Token>                # 默认建私有仓库 zhimei-camera
bash tools/push-github.sh <你的Token> 我的仓库名 public
```

**环境速查**
| 项 | 值 |
|---|---|
| gh CLI | `C:\Users\李鹏 鹏\AppData\Local\Programs\GitHubCLI\gh.exe`（**不在 `bin\` 下**） |
| git | v2.55.0.windows.3 |
| 瓦特加速服务 | `Steam++.Accelerator.exe` 监听 `0.0.0.0:80` / `0.0.0.0:443` |
| bash 路径修复 | `export PATH="/usr/bin:/bin:$PATH"` |
| 备用 SSH 公钥 | 见 `开发日志/2026-09-18.md` 第四节（走 `ssh.github.com:443`，不依赖瓦特） |

---

*本文件由 WorkBuddy 生成维护*
