package dev.portfolio.opspilot.eval;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

public final class CaseCatalog {

  public record Dataset(String sha256, List<EvalCase> cases) {}

  private CaseCatalog() {}

  public static Dataset load(ObjectMapper json) throws Exception {
    return load(json, "development");
  }

  public static Dataset load(ObjectMapper json, String dataset) throws Exception {
    String location = switch (dataset) {
      case "development" -> "classpath*:eval/cases/*.json";
      case "holdout-v1" -> "classpath*:eval/holdout-v1/*.json";
      default -> throw new IllegalArgumentException("未知场景集");
    };
    var resources = new PathMatchingResourcePatternResolver().getResources(location);
    Arrays.sort(resources, Comparator.comparing(r -> Objects.requireNonNull(r.getFilename())));
    var cases = new ArrayList<EvalCase>();
    var ids = new HashSet<String>();
    var hash = MessageDigest.getInstance("SHA-256");
    for (var resource : resources) {
      try (var stream = resource.getInputStream()) {
        byte[] bytes = stream.readNBytes(32769);
        if (bytes.length > 32768) throw new IllegalArgumentException("评测场景文件过大");
        var item = json.readValue(bytes, EvalCase.class);
        if (!ids.add(item.id())) throw new IllegalArgumentException("场景 ID 重复");
        cases.add(item);
        hash.update(resource.getFilename().getBytes(StandardCharsets.UTF_8));
        hash.update((byte) 0);
        hash.update(bytes);
      }
    }
    if (dataset.equals("development") && (cases.size() < 15 || cases.size() > 20)) {
      throw new IllegalArgumentException("开发场景集应包含 15–20 个场景");
    }
    if (dataset.equals("holdout-v1") && cases.size() != 6) throw new IllegalArgumentException("保留集应包含 6 个场景");
    return new Dataset(HexFormat.of().formatHex(hash.digest()), List.copyOf(cases));
  }
}
