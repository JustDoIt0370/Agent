package dev.portfolio.opspilot.telemetry;

import java.net.URI;
import java.net.http.HttpRequest;
import java.util.Set;

/** 部署者配置的只读数据源地址；没有填写时 base 为空。 */
record Endpoint(String name, String base, String token) {
  Endpoint {
    base = base == null ? "" : base.strip().replaceAll("/+$", "");
    token = token == null ? "" : token.strip();
    if (!base.isEmpty()) check(name, base, token);
  }

  private static void check(String name, String base, String token) {
    URI uri;
    try {
      uri = URI.create(base);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(name + " 地址无效");
    }
    if (
      !Set.of("http", "https").contains(uri.getScheme()) ||
      uri.getHost() == null ||
      uri.getUserInfo() != null ||
      uri.getQuery() != null ||
      uri.getFragment() != null ||
      uri.getPort() > 65535
    ) throw new IllegalArgumentException(name + " 地址应为无凭据和查询参数的 HTTP(S) 地址");
    if (
      !token.isEmpty() &&
      uri.getScheme().equals("http") &&
      !Set.of("localhost", "127.0.0.1", "[::1]", "::1").contains(uri.getHost())
    ) throw new IllegalArgumentException("非回环地址使用 Bearer Token 时必须配置 HTTPS");
    if (token.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException(name + " Token 格式无效");
  }

  boolean configured() {
    return !base.isEmpty();
  }

  /** 只读请求；path 以斜杠开头，参数已经编码。 */
  HttpRequest.Builder get(String path) {
    var request = HttpRequest.newBuilder(URI.create(base + path)).header("Accept", "application/json");
    if (!token.isEmpty()) request.header("Authorization", "Bearer " + token);
    return request.GET();
  }
}
