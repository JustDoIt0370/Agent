package dev.portfolio.opspilot;

import static org.assertj.core.api.Assertions.assertThat;

import dev.portfolio.opspilot.workflow.LocalRequestGuard;
import jakarta.servlet.ServletException;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.*;

class LocalRequestGuardTest {

  private static final String DEFAULT_URL = "http://127.0.0.1:8080";
  private static final String PROXY = "https://ops.example.com";

  @Test
  void acceptsTheLocalPageAndRejectsOtherHostsAndOrigins() throws Exception {
    assertThat(post(DEFAULT_URL, "127.0.0.1", "http://127.0.0.1:8080")).isEqualTo(200);
    assertThat(post(DEFAULT_URL, "localhost", "http://localhost:8080")).isEqualTo(200);
    assertThat(post(DEFAULT_URL, "127.0.0.1", null)).isEqualTo(200);

    assertThat(post(DEFAULT_URL, "ops.example.com", PROXY)).isEqualTo(403);
    assertThat(post(DEFAULT_URL, "127.0.0.1", PROXY)).isEqualTo(403);
    assertThat(post(DEFAULT_URL, "127.0.0.1", "http://127.0.0.1:9090")).isEqualTo(403);
    assertThat(post(DEFAULT_URL, "127.0.0.1", "null")).isEqualTo(403);
    assertThat(post("", "127.0.0.1", "null")).isEqualTo(403);
    assertThat(post("", "", null)).isEqualTo(403);
  }

  @Test
  void acceptsTheConfiguredProxyAddressOnly() throws Exception {
    assertThat(post(PROXY, "ops.example.com", PROXY)).isEqualTo(200);
    // 反向代理没有保留 Host 时，请求看起来来自本机
    assertThat(post(PROXY, "127.0.0.1", PROXY)).isEqualTo(200);
    assertThat(post(PROXY, "127.0.0.1", "http://127.0.0.1:8080")).isEqualTo(200);

    assertThat(post(PROXY, "evil.example.com", "https://evil.example.com")).isEqualTo(403);
    assertThat(post(PROXY, "ops.example.com", "https://evil.example.com")).isEqualTo(403);
    assertThat(post(PROXY, "ops.example.com", "https://ops.example.com:8443")).isEqualTo(403);
    assertThat(post(PROXY, "ops.example.com", "null")).isEqualTo(403);
  }

  /** 其他网站的页面不能借用户的浏览器调用 MCP 工具，包括把自己的域名解析到本机的情况。 */
  @Test
  void theMcpEndpointIsGuardedToo() throws Exception {
    assertThat(post("/mcp", DEFAULT_URL, "127.0.0.1", null)).isEqualTo(200);
    assertThat(post("/mcp", DEFAULT_URL, "evil.example.com", null)).isEqualTo(403);
    assertThat(post("/mcp", DEFAULT_URL, "127.0.0.1", "https://evil.example.com")).isEqualTo(403);
  }

  /** 路径里的字母可以写成编码，Spring 解码后仍会找到同一个接口。 */
  @Test
  void encodedPathsAreNotAWayAround() throws Exception {
    assertThat(post("/%61pi/live/status", DEFAULT_URL, "evil.example.com", null)).isEqualTo(403);
    assertThat(post("/m%63p", DEFAULT_URL, "evil.example.com", null)).isEqualTo(403);
    assertThat(post("/%61pi/live/status", DEFAULT_URL, "127.0.0.1", null)).isEqualTo(200);
  }

  private static int post(String publicUrl, String host, String origin) throws ServletException, IOException {
    return post("/api/live/investigations", publicUrl, host, origin);
  }

  private static int post(String path, String publicUrl, String host, String origin) throws ServletException, IOException {
    var request = new MockHttpServletRequest("POST", path);
    request.setServerName(host);
    request.setServerPort(8080);
    request.setContentType("application/json");
    if (origin != null) request.addHeader("Origin", origin);
    var response = new MockHttpServletResponse();
    new LocalRequestGuard(publicUrl).doFilter(request, response, new MockFilterChain());
    return response.getStatus();
  }
}
