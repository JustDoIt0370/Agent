package dev.portfolio.opspilot.workflow;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.net.URI;
import java.util.Locale;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;

/**
 * Bind-local is the deployment boundary; reject browser cross-origin mutations as an additional guard. A reverse proxy
 * on the same machine may open the page to others: only the address in live.public-url is accepted besides loopback.
 */
@Component
public class LocalRequestGuard extends OncePerRequestFilter {

  private static final Set<String> LOOPBACK = Set.of("127.0.0.1", "localhost", "::1", "[::1]");

  /** Both are null when no address is configured, so they never match a request. */
  private final String publicHost;
  private final String publicOrigin;

  public LocalRequestGuard(@Value("${live.public-url:}") String publicUrl) {
    var uri = URI.create(publicUrl.strip());
    publicHost = uri.getHost();
    publicOrigin = publicHost == null ? null : origin(uri.getScheme(), publicHost, uri.getPort());
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
    throws ServletException, IOException {
    response.setHeader("X-Content-Type-Options", "nosniff");
    response.setHeader("Cache-Control", "no-store, max-age=0");
    response.setHeader("X-OpsPilot-UI", "core-20261106");
    response.setHeader("Referrer-Policy", "no-referrer");
    response.setHeader(
      "Content-Security-Policy",
      "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; " +
        "connect-src 'self'; frame-ancestors 'none'; base-uri 'self'; form-action 'self'"
    );
    // 按解码后的路径判断，/%61pi/ 与 /api/ 会到达同一个接口。/mcp 供其他 AI 工具调用，同样能读到服务数据。
    String path = UrlPathHelper.defaultInstance.getPathWithinApplication(request);
    if (path.startsWith("/api/") || path.startsWith("/mcp")) {
      response.setHeader("Cache-Control", "no-store");
      String host = request.getServerName();
      if (!LOOPBACK.contains(host) && !host.equalsIgnoreCase(publicHost)) {
        reject(response);
        return;
      }
      if (!Set.of("GET", "HEAD", "OPTIONS").contains(request.getMethod())) {
        String origin = request.getHeader("Origin");
        try {
          if (origin != null) {
            var uri = URI.create(origin);
            String sent = origin(uri.getScheme(), uri.getHost(), uri.getPort());
            if (!sent.equals(origin(request.getScheme(), host, request.getServerPort())) && !sent.equals(publicOrigin)) {
              reject(response);
              return;
            }
          }
          if ("cross-site".equals(request.getHeader("Sec-Fetch-Site"))) {
            reject(response);
            return;
          }
          String contentType = request.getContentType();
          if (contentType == null || !contentType.toLowerCase(Locale.ROOT).startsWith("application/json")) {
            reject(response);
            return;
          }
        } catch (RuntimeException e) {
          reject(response);
          return;
        }
      }
    }
    chain.doFilter(request, response);
  }

  private static String origin(String scheme, String host, int port) {
    int effective = port == -1 ? ("https".equals(scheme) ? 443 : 80) : port;
    return (scheme + "://" + host + ":" + effective).toLowerCase(Locale.ROOT);
  }

  private void reject(HttpServletResponse response) throws IOException {
    response.setStatus(403);
    response.setContentType("application/json;charset=UTF-8");
    response.getWriter().write("{\"error\":\"仅接受本地同源 JSON 请求\"}");
  }
}
