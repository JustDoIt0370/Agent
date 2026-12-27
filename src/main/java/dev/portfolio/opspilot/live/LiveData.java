package dev.portfolio.opspilot.live;

import java.util.List;

/** 一次调查读取的数据：正在运行的服务，或录制下来的故障。全部只读。 */
interface LiveData {
  /** 数据源不可用时抛出异常，说明原因。 */
  void requireAvailable();

  SignalReader.Snapshot snapshot();

  SignalReader.Trend trend(String signal, int minutes);

  LogReader.Result logs(String keyword, int limit);

  List<IncidentReviews.PastIncident> pastIncidents(String query);
}
