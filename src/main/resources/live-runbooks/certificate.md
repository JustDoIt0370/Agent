id: LIVE-TLS-001
cause: DOWNSTREAM_FAILURE
title: HTTPS 证书过期或不受信任
match: SSLHandshakeException, CertificateExpiredException, PKIX path

和下游建立 HTTPS 连接时失败，所有请求从某个时刻起同时报错，之前一切正常，也没有发布。最常见的是证书到期，其次是换了签发机构，本机不信任新的根证书。

## 排查
1. 执行 openssl s_client -connect 域名:443 -servername 域名 | openssl x509 -noout -dates -issuer，看有效期和签发机构。
2. 只有部分机器失败时，对比 JDK 版本和信任库，旧版 JDK 不包含新的根证书；再核对机器时间是否准确。
3. 证书更新过但仍然报错，检查对方是否漏配了中间证书。

## 处理建议
- 证书到期时联系下游更换。不要在代码里关闭证书校验来绕过。
- 缺少根证书时升级 JDK，或把证书导入信任库。
- 监控所有依赖的证书有效期，提前 30 天提醒。
