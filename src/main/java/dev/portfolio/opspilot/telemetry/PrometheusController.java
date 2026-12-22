package dev.portfolio.opspilot.telemetry;

import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/prometheus")
public class PrometheusController {

  public record CaptureRequest(
    @NotBlank @Size(max = 32) String queryId,
    @NotBlank @Size(max = 128) String job,
    int minutes
  ) {}

  private final PrometheusService service;

  public PrometheusController(PrometheusService service) {
    this.service = service;
  }

  @GetMapping("/status")
  public Object status() {
    return service.status();
  }

  @PostMapping("/snapshots")
  public Object capture(@Valid @RequestBody CaptureRequest request) {
    return service.capture(request.queryId(), request.job(), request.minutes());
  }

  @GetMapping("/snapshots")
  public Object history() {
    return service.history();
  }

  @GetMapping("/snapshots/{id}")
  public Object snapshot(@PathVariable String id) {
    return service.get(id);
  }

  @GetMapping("/snapshots/{id}/export")
  public ResponseEntity<?> export(@PathVariable String id) {
    return ResponseEntity.ok()
      .header("Content-Disposition", "attachment; filename=prometheus-snapshot.json")
      .body(service.get(id));
  }
}
