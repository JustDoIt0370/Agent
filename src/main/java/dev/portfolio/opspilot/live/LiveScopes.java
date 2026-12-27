package dev.portfolio.opspilot.live;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.module.SimpleModule;
import dev.portfolio.opspilot.agent.LocalTimestamp;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import org.springframework.stereotype.Component;

/** 为已配置的服务创建调查范围，供诊断和追问共用。 */
@Component
public class LiveScopes {

  private final LiveSettings settings;
  private final SignalReader signals;
  private final LogReader logs;
  private final LiveRunbooks runbooks;
  private final IncidentReviews reviews;
  private final ObjectMapper json;

  public LiveScopes(
    LiveSettings settings,
    SignalReader signals,
    LogReader logs,
    LiveRunbooks runbooks,
    IncidentReviews reviews,
    ObjectMapper json
  ) {
    this.settings = settings;
    this.signals = signals;
    this.logs = logs;
    this.runbooks = runbooks;
    this.reviews = reviews;
    this.json = json.copy().registerModule(new SimpleModule().addSerializer(Instant.class, new LocalTime()));
  }

  private static final class LocalTime extends JsonSerializer<Instant> {

    @Override
    public void serialize(Instant time, JsonGenerator out, SerializerProvider provider) throws IOException {
      out.writeString(LocalTimestamp.of(time));
    }
  }

  LiveScope open(String name) {
    return open(settings.find(name).orElseThrow(() -> new NoSuchElementException("服务未配置")));
  }

  LiveScope open(LiveSettings.Service service) {
    return open(service.name(), new Running(service));
  }

  LiveScope open(String name, LiveData data) {
    return new LiveScope(name, data, runbooks, json);
  }

  /** 正在运行的服务：指标来自 Prometheus，日志来自本机文件或 Loki，历史故障来自人工确认的记录。 */
  private final class Running implements LiveData {

    private final LiveSettings.Service service;

    Running(LiveSettings.Service service) {
      this.service = service;
    }

    @Override
    public void requireAvailable() {
      signals.requireAvailable();
    }

    @Override
    public SignalReader.Snapshot snapshot() {
      return signals.snapshot(service);
    }

    @Override
    public SignalReader.Trend trend(String signal, int minutes) {
      return signals.trend(service, signal, minutes);
    }

    @Override
    public LogReader.Result logs(String keyword, int limit) {
      return logs.search(service, keyword, limit, Instant.now());
    }

    @Override
    public List<IncidentReviews.PastIncident> pastIncidents(String query) {
      return reviews.search(service.name(), query);
    }
  }
}
